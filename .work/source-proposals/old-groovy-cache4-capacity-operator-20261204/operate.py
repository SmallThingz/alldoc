import argparse, fcntl, hashlib, json, os, runpy, stat, sys, time, traceback
from pathlib import Path
sys.dont_write_bytecode=True
B=Path('/dev/shm/alldoc-control8a-build-c64cc5a')
OUT=Path(__file__).resolve().parent
SRC=B/'resource-root-recovery-20261204/old-groovy-cache4-current-20261204'
ROOT=Path('/workspace/alldoc')
KEEP=ROOT/'.work/qualification/old-groovy-cache4-retirement-20261204-01'
CACHE=ROOT/'.work/gradle-home/caches/jars-9'
helper=runpy.run_path(str(B/'signed03-ram2-operator-20261204-01/operate.py'))
pin,verify,emit,need,load,now,sig,directory=[helper[k] for k in ['pin','verify','emit','need','load','now','sig','directory']]
EXPECTED={'EXACT-CANDIDATES.json':'3e930984414e21c45e25110bbb9aae6adcaf9f7b4420210ea80f99a4f9a9217b',
 'CURRENT-CONSUMER-RECOVERY-REVIEW.json':'31e34d9e4963ab8237540f61191dc6299e8d5ab129dd15e97832eb8948d414f0',
 'PROTOCOL.json':'b4ff036222d0a630f4283aa875e21a03cb0397d80a4afb037f26fa29c210ce45',
 'PINS.json':'ce9738d35c1198aef33357b044ea1d6078e8639bd8b252bda2ddaca3f98d4575'}
REMOVED=[]
def free():return {str(p):os.statvfs(p).f_bavail*os.statvfs(p).f_frsize for p in [ROOT,Path('/dev/shm')]}
def visible(roots):
    found=[];jvms=[];unknown=0
    for proc in Path('/proc').iterdir():
        if not proc.name.isdigit() or int(proc.name)==os.getpid():continue
        try:
            argv=(proc/'cmdline').read_bytes().decode(errors='replace').split('\0')
            if argv and Path(argv[0]).name=='java' and any(x in a for a in argv for x in ['org.gradle.','GradleDaemon','KotlinCompileDaemon','kotlin.daemon']):jvms.append(int(proc.name))
            for entry in (proc/'fd').iterdir():
                try:target=os.readlink(entry).removesuffix(' (deleted)')
                except OSError:continue
                if any(target==r or target.startswith(r+'/') for r in roots):found.append(dict(pid=int(proc.name),kind='fd',path=target))
            for line in (proc/'maps').read_text().splitlines():
                if any(r in line for r in roots):found.append(dict(pid=int(proc.name),kind='map',line=line))
        except OSError:unknown+=1
    return dict(observed=found,visibleGradleKotlinPids=jvms,unreadableProcesses=unknown,universalWriterExclusionClaimed=False)
def neighbor_state(roots):
    rows=[]
    for folder,dirs,files in os.walk(CACHE,followlinks=False):
        p=Path(folder)
        if any(p==r or p.is_relative_to(r) for r in roots):dirs[:]=[];continue
        rows.append(directory(p))
        for name in files:
            q=p/name;s=q.lstat();need(stat.S_ISREG(s.st_mode),'Unexpected cache neighbor type')
            rows.append(dict(path=str(q),signature=sig(s)))
    raw=json.dumps(rows,sort_keys=True,separators=(',',':')).encode()
    return dict(entries=len(rows),sha256=hashlib.sha256(raw).hexdigest())
def validate(entry):
    root=Path(entry['root']);directory(root)
    expected={r['path']:r for r in entry['files']}
    actual={str(p) for p in root.rglob('*') if p.is_file()}
    need(actual==set(expected),'Cache membership changed: '+str(root))
    for d in entry['directories']:need(directory(d['path'])==d,'Cache directory changed')
    for row in expected.values():
        p=Path(row['path']);s=p.lstat()
        state=(row['device'],row['inode'],row['bytes'],row['mtimeNs'],row['ctimeNs'],row['mode'],row['uid'],row['gid'],row['links'],row['allocatedBytes'])
        need(stat.S_ISREG(s.st_mode) and s.st_uid==1000 and s.st_nlink==1 and sig(s)==state,'Cache physical identity changed')
        verify(row)
    return expected
def copy_record(path,name=None):
    p=Path(path);before=pin(p);dest=KEEP/(name or p.name)
    fd=os.open(dest,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
    with p.open('rb') as a,os.fdopen(fd,'wb') as f:
        while block:=a.read(1048576):f.write(block)
        f.flush();os.fsync(f.fileno())
    row=pin(dest);need((row['bytes'],row['sha256'])==(before['bytes'],before['sha256']),'Root receipt readback differs')
    fd=os.open(KEEP,os.O_RDONLY|os.O_DIRECTORY);os.fsync(fd);os.close(fd)
    return dict(source=before,retained=row)
def run(args):
    need(not (OUT/'START.json').exists() and not KEEP.exists(),'Original operation may never replay')
    for name,h in EXPECTED.items():need(pin(SRC/name)['sha256']==h,'Reviewed source packet changed')
    council=pin(args.council);need(council['sha256']==args.council_sha256,'Council hash differs')
    cn=load(args.council);need(cn['decision']=='ACCEPT_EXACT_CACHE4_METADATA_PROTOCOL' and cn.get('findings')==[] and cn['scope']=='Only refreshed4oldderivedGroovyinitcache268literal leaves; no widercache/log/index/class/APK operation','Exact metadata ACCEPT required')
    def allpins(value):
        if isinstance(value,dict):
            if {'path','bytes','sha256'}<=set(value):yield value
            for v in value.values():yield from allpins(v)
        elif isinstance(value,list):
            for v in value:yield from allpins(v)
    need(any(r==pin(SRC/'PROTOCOL.json') for r in allpins(cn)),'Council must bind exact protocol')
    manifest=load(SRC/'EXACT-CANDIDATES.json');review=load(SRC/'CURRENT-CONSUMER-RECOVERY-REVIEW.json');entries=manifest['entries'];roots=[Path(e['root']) for e in entries]
    need([p.name for p in roots]==['e00f988b6f3d7a17c44dd1c726ec7de8','c460c9266c04507f44d72be251ad3074','92adb477d32dd1a3a1962faa706dc014','404276e0fee1feffac4765622a9b80f7'] and all(p.parent==CACHE for p in roots),'Only four exact cache roots allowed')
    need(sum(len(e['files']) for e in entries)==268 and sum(e['allocatedBytes'] for e in entries)==1998848,'Exact 268 file allocation required')
    protected=[]
    for r in review['currentProvidedMetadata']:protected.append(r['record'])
    for r in review['currentActualInitScripts']:protected.append(r)
    for r in review['exactRetainedSourceAssociations']:protected.extend([r['source'],r['frozenSourceBinding']])
    for x in review['closedOriginalAttempts']:
        for k in ['RESULT.json','ACTUAL-TERMINAL.json','LOCK-RELEASED.json']:protected.append(x[k]['pin'])
    protected.extend(review['originalGradleGroovyKgpDependencies'])
    late=load(OUT/'LATEST-69-CONSUMER-CHECK.json')
    need(late['selectedCacheReferences']==[] and late['oldSourcePathOrContentMatches']==[],'New69 recipe conflicts with old cache selection')
    protected.extend(late['records']);protected.extend(late['initScripts'])
    phase=B/'app-only-primary-0fe-current-20261204-01/.work/qualification/pdf-r4-app-test-compile-20261204-01'
    closure=load(B/'pdf-r4-matching68-operator-20261204-01/CLOSURE.json');protected.extend(closure['phaseFiles'])
    state=load(phase/'GUARDS-AFTER.json')['state'];protected.extend(state['protectedPins'])
    post=load(B/'pdf-r4-matching68-operator-20261204-01/APP-PRODUCER-POST-CLOSURE-PROOF.json');protected.extend(post['actualNewAppArtifacts'])
    for n in ['CLOSURE.json','FINAL-HANDOFF.json','FAILURE-ATTRIBUTION.json','APP-PRODUCER-POST-CLOSURE-PROOF.json']:protected.append(pin(B/'pdf-r4-matching68-operator-20261204-01'/n))
    for n in ['HEAD','index']:protected.append(pin(ROOT/'.git'/n))
    protected=list({r['path']:r for r in protected}.values())
    def bookends():return dict(pins=[verify(r) for r in protected],warmUnselectedJars9Metadata=neighbor_state(roots))
    result=dict(status='CACHE4_PREFLIGHT_REFUSED',exitCode=1,errors=[],actualFileAllocatedBytesRetired=0)
    before=None;rp=None;start=time.monotonic();lfd=os.open('/dev/shm/alldoc-prod-combined-debug-build.lock',os.O_RDONLY|os.O_NOFOLLOW)
    try:
        s=os.fstat(lfd);need(stat.S_ISREG(s.st_mode) and (s.st_dev,s.st_ino)==(26,952175),'Shared lock identity changed');fcntl.flock(lfd,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BaseException:os.close(lfd);raise
    try:
        vis=visible([str(p) for p in roots]);need(not vis['observed'] and not vis['visibleGradleKotlinPids'],'Known selected cache user or Gradle/Kotlin JVM')
        for e in entries:validate(e)
        initial=free();need(initial['/dev/shm']>=2097152,'SHM intent/receipt space does not fit')
        started=emit(OUT,'START.json',dict(pid=os.getpid(),parentPid=os.getppid(),utc=now(),manifest=pin(SRC/'EXACT-CANDIDATES.json'),protocol=pin(SRC/'PROTOCOL.json'),council=council,free=initial,visibility=vis))
        print(json.dumps(dict(START=started,pid=os.getpid())),flush=True)
        before=bookends();gb=emit(OUT,'GUARDS-BEFORE.json',before)
        vis=visible([str(p) for p in roots]);need(not vis['observed'] and not vis['visibleGradleKotlinPids'],'New cache reader/JVM')
        intent=emit(OUT,'INTENT.json',dict(status='FSYNCED_EXACT_268_GENERATED_CACHE_LEAF_INTENT',start=started,manifest=pin(SRC/'EXACT-CANDIDATES.json'),protocol=pin(SRC/'PROTOCOL.json'),guardsBefore=gb,allDirectoriesKeep=True,allOtherCachesAndDaemonLogsKeep=True,ordinaryOfflineScriptRegenerationRequiredIfOldRecipesResume=True))
        pre=free()
        for e in entries:
            for r in e['files']:
                p=Path(r['path']);directory(p.parent);parent=os.open(p.parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
                try:
                    expected=(r['device'],r['inode'],r['bytes'],r['mtimeNs'],r['ctimeNs'],r['mode'],r['uid'],r['gid'],r['links'],r['allocatedBytes'])
                    fd=os.open(p.name,os.O_RDONLY|os.O_NOFOLLOW,dir_fd=parent)
                    with os.fdopen(fd,'rb') as f:
                        need(sig(os.fstat(f.fileno()))==expected,'Immediate cache FD changed')
                        need(hashlib.file_digest(f,'sha256').hexdigest()==r['sha256'],'Immediate cache SHA changed')
                        need(sig(os.fstat(f.fileno()))==sig(os.stat(p.name,dir_fd=parent,follow_symlinks=False))==expected,'Immediate name/FD identity changed')
                    os.unlink(p.name,dir_fd=parent);REMOVED.append(r);os.fsync(parent)
                finally:os.close(parent)
        post_free=free()
        need(len(REMOVED)==268 and all(not os.path.lexists(r['path']) for r in REMOVED),'Exact cache leaves not absent')
        for e in entries:
            for d in e['directories']:need(directory(d['path'])==d,'Directory not kept')
        after=bookends();need(before==after,'Protected state or warm unselected cache metadata changed')
        ga=emit(OUT,'GUARDS-AFTER.json',dict(matches=True,state=after))
        custody=emit(OUT,'CUSTODY.json',dict(status='EXACT_268_OLD_INIT_CACHE_LEAVES_ABSENT_ALL_DIRS_KEEP',manifest=pin(SRC/'EXACT-CANDIDATES.json'),protocol=pin(SRC/'PROTOCOL.json'),council=council,guardsAfter=ga,sourceAndOriginalDependenciesKept=True,recovery='Ordinary offline Gradle/Groovy regeneration from retained exact sources/dependencies if oldrecipes legitimately resume; no rawcachebyteidentity or UP-TO-DATE promise; future growth charged.',warmCurrentCacheAndAllDaemonLogsKept=True,failedPhase32Kept=True,old0feAppRaw2009AndUiAndOtherArtifactsKept=True))
        need(free()[str(ROOT)]>=524288,'Compact Root custody retention does not fit actual freed availability')
        KEEP.mkdir(mode=0o700);kept=[]
        for p in [SRC/'EXACT-CANDIDATES.json',SRC/'CURRENT-CONSUMER-RECOVERY-REVIEW.json',SRC/'PROTOCOL.json',Path(args.council),OUT/'INTENT.json',OUT/'CUSTODY.json']:
            kept.append(copy_record(p))
        retention=emit(KEEP,'RETENTION.json',dict(records=kept,noRawCacheArchive=True,currentScriptCachesStay=True))
        result.update(status='EXACT_CACHE4_RETIREMENT_CLOSED0',exitCode=0,actualFileAllocatedBytesRetired=1998848,selectedLeafCount=268,allDirectoriesKept=True,guardsMatch=True,custody=custody,intent=intent,rootRetention=retention,freeBeforeUnlinks=pre,freeAfterUnlinks=post_free,observedRootNetBeforeRetention=post_free[str(ROOT)]-pre[str(ROOT)],actualFreedSHMBytes=0)
    except BaseException as error:
        result['errors'].append(type(error).__name__+': '+str(error));result['traceback']=traceback.format_exc();result['actualRemovedLeaves']=REMOVED
        result['actualFileAllocatedBytesRetired']=sum(r['allocatedBytes'] for r in REMOVED)
        if before is not None:
            try:result['guardsMatch']=bookends()==before
            except BaseException as err:result['guardError']=repr(err)
    finally:
        result.update(pid=os.getpid(),utc=now(),elapsedSeconds=time.monotonic()-start,actualRemovedCount=len(REMOVED),freeAfter=free())
        try:
            rp=emit(OUT,'RESULT.json',result)
            if KEEP.exists():copy_record(OUT/'RESULT.json')
        finally:
            fcntl.flock(lfd,fcntl.LOCK_UN);os.close(lfd);release=emit(OUT,'LOCK-RELEASED.json',dict(released=True,pid=os.getpid(),utc=now(),result=rp,errors=result['errors']))
        if KEEP.exists():copy_record(OUT/'LOCK-RELEASED.json')
        print(json.dumps(dict(RESULT=rp,RELEASE=release,status=result['status'],errors=result['errors'])),flush=True)
    return result['exitCode']
if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('--council',type=Path,required=True);parser.add_argument('--council-sha256',required=True);sys.exit(run(parser.parse_args()))
