import argparse, fcntl, hashlib, json, os, runpy, stat, sys, time, traceback
from pathlib import Path, PurePosixPath
sys.dont_write_bytecode=True
B=Path('/dev/shm/alldoc-control8a-build-c64cc5a')
OUT=Path(__file__).resolve().parent
SRC=B/'resource-root-recovery-20261204/post69-cache6-source-20261204'
ROOT=Path('/workspace/alldoc')
KEEP=ROOT/'.work/qualification/post69-cache6-retirement-20261204-01'
CACHE=ROOT/'.work/gradle-home/caches/jars-9'
DSL=ROOT/'.work/gradle-home/caches/9.8.2/groovy-dsl'
helper=runpy.run_path(str(B/'signed03-ram2-operator-20261204-01/operate.py'))
pin,verify,emit,need,load,now,sig,directory=[helper[k] for k in ['pin','verify','emit','need','load','now','sig','directory']]
EXPECTED={'PINS.json':'1709e67b791fddee0dd69d7be64bb0fd6810c3b31b18a85a3b41e9ce8a4f8629','EXACT-CANDIDATES.json':'9ee00013b297797002039c751c18a88c1326eb7eab7ba8ae729c90eb2e106fc5','SOURCE-ASSOCIATIONS-AND-RECOVERY.json':'cb6a10c0387779c580ad485bf0344d9db2f1eac95c4ac7555020ffb58015bc53','PROTOCOL.json':'0ef0721762d32dc6b8e1d2142e659b3152473a49fafc6f043a545936c372ef0b'}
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


def validate(entry):
    root=Path(entry['root']);directory(root)
    expected={r['path']:r for r in entry['files']}
    actual_dirs=[]
    for folder,children,_files in os.walk(root,followlinks=False):
        actual_dirs.append(str(Path(folder)));directory(folder)
        for child in children:directory(Path(folder)/child)
    need(set(actual_dirs)=={d['path'] for d in entry['directories']},'Cache directory membership changed')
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

def neighbor_state(roots):
    rows=[]
    for base in [CACHE,DSL]:
        for folder,dirs,files in os.walk(base,followlinks=False):
            p=Path(folder)
            if any(p==r or p.is_relative_to(r) for r in roots):dirs[:]=[];continue
            rows.append(directory(p))
            for name in files:
                q=p/name;s=q.lstat();need(stat.S_ISREG(s.st_mode),'Unexpected generated-cache neighbor type')
                rows.append(dict(path=str(q),signature=sig(s)))
    return dict(entries=len(rows),sha256=hashlib.sha256(json.dumps(rows,sort_keys=True,separators=(',',':')).encode()).hexdigest())

def normalize(manifest):
    entries=[]
    for g in manifest['groups']:
        root=Path(g['path']);rows=[];dirs=[]
        for r in g['files']:
            rel=PurePosixPath(r['relative']);need(not rel.is_absolute() and '..' not in rel.parts and str(rel)==r['relative'],'Unsafe cache leaf')
            x=r['identity'];need(x['type']=='regular','Regular cache leaf required')
            rows.append(dict(path=str(root/rel),bytes=x['bytes'],sha256=r['sha256'],device=x['dev'],inode=x['inode'],uid=x['uid'],gid=x['gid'],mode=x['mode'],links=x['nlink'],mtimeNs=x['mtimeNs'],ctimeNs=x['ctimeNs'],allocatedBytes=x['allocatedBytes']))
        for d in g['directories']:
            rel=PurePosixPath(d['relative']);need(not rel.is_absolute() and '..' not in rel.parts,'Unsafe cache directory')
            x=d['identity'];need(d['action']=='KEEP' and x['type']=='directory','Directories must stay')
            dirs.append(dict(path=str(root/rel),device=x['dev'],inode=x['inode'],uid=x['uid'],gid=x['gid'],mode=x['mode']))
        entries.append(dict(root=str(root),files=rows,directories=dirs,allocatedBytes=g['allocatedFileBytes']))
    return entries

def allpins(value):
    if isinstance(value,dict):
        if {'path','bytes','sha256'}<=set(value):yield value
        for child in value.values():yield from allpins(child)
    elif isinstance(value,list):
        for child in value:yield from allpins(child)

def fresh_consumers(roots,old_sources):
    records=[];init=[];hits=[]
    candidates=[B/'app-build/source-proposals/pdf-r4-app-test-successor-20261204-attempt-02',B/'app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204']
    for folder in candidates:
        for name in ['BINDINGS.json','ORDINARY-COMMAND.json','PINS.json','SOURCE.json']:
            p=folder/name
            if not p.exists():continue
            rec=pin(p);records.append(rec);text=p.read_text()
            hits.extend(dict(record=rec['path'],cache=str(root)) for root in roots if str(root) in text)
            if name=='ORDINARY-COMMAND.json':
                cmd=load(p)
                for i,a in enumerate(cmd['argv']):
                    if a=='-I':
                        r=pin(cmd['argv'][i+1]);init.append(r)
                        hits.extend(dict(init=r['path'],oldSource=old['path']) for old in old_sources if r['path']==old['path'] or r['sha256']==old['sha256'])
    need(not hits,'Current known operative recipe requires selected old script cache')
    return dict(records=records,initScripts=init,selectedCacheOrOldSourceHits=hits,scope='Provided69/currentoperativeAPKmetadata only. Missing final APK cells are WIP/not a global absence claim.')

def run(args):
    need(not (OUT/'START.json').exists() and not KEEP.exists(),'Never replay an original operation')
    for name,h in EXPECTED.items():need(pin(SRC/name)['sha256']==h,'Frozen exact cache6 source differs')
    council=pin(args.council);need(council['sha256']==args.council_sha256,'Council differs')
    cn=load(args.council);need(cn['decision'].startswith('ACCEPT') and cn.get('findings')==[],'Exact finite metadata acceptance required')
    need(any(p==pin(SRC/'PROTOCOL.json') for p in allpins(cn)),'Council must bind exact cache6 protocol')
    manifest=load(SRC/'EXACT-CANDIDATES.json');source=load(SRC/'SOURCE-ASSOCIATIONS-AND-RECOVERY.json');entries=normalize(manifest);roots=[Path(e['root']) for e in entries]
    exact=[CACHE/'5577ec7339fcbe5430b2614722377ab3',CACHE/'c29df171ab0d4e5e1370d373cc859722',CACHE/'2734bae76496944e980f9a388002efbe',DSL/'9b556784cab911e135bd59671bbb0321',DSL/'45349ff5b7e48033d543454dd0d8d9d0',DSL/'97f2121ad609641b161e104b447fdd0e']
    need(roots==exact and sum(len(e['files']) for e in entries)==552 and sum(e['allocatedBytes'] for e in entries)==3342336 and sum(len(e['directories']) for e in entries)==27,'Only fixed6/552/27 scope allowed')
    old_sources=[a['originalSource'] for a in source['associations']]
    context=fresh_consumers(roots,old_sources)
    protected=list(source['original68AllSixInitScriptsFreshRead'])+list(source['retainedOriginalDependencyPinsFromPriorVerifiedReceipt'])
    protected.extend(context['records']);protected.extend(context['initScripts'])
    phase=B/'app-only-primary-0fe-current-20261204-01/.work/qualification/pdf-r4-app-test-compile-20261204-02'
    closure=load(B/'pdf-r4-test69-operator-20261204-02/CLOSURE.json');protected.extend(closure['phaseFiles'])
    protected.extend(load(phase/'GUARDS-AFTER.json')['state']['protectedPins'])
    protected.extend(load(B/'pdf-r4-matching68-operator-20261204-01/CLOSURE.json')['phaseFiles'])
    protected.extend(load(B/'pdf-r4-matching68-operator-20261204-01/APP-PRODUCER-POST-CLOSURE-PROOF.json')['actualNewAppArtifacts'])
    for p in [B/'pdf-r4-test69-operator-20261204-02/CLOSURE.json',B/'pdf-r4-test69-operator-20261204-02/MATCHING-CLASS-CONTEXT.json',ROOT/'.git/HEAD',ROOT/'.git/index']:
        protected.append(pin(p))
    protected=list({r['path']:r for r in protected}.values())
    def bookends():return dict(pins=[verify(r) for r in protected],unselectedGeneratedCacheMetadata=neighbor_state(roots))
    result=dict(status='CACHE6_PREFLIGHT_REFUSED',exitCode=1,errors=[],actualRemovedCount=0,actualFileAllocatedBytesRetired=0)
    before=None;rp=None;t=time.monotonic();lfd=os.open('/dev/shm/alldoc-prod-combined-debug-build.lock',os.O_RDONLY|os.O_NOFOLLOW)
    try:
        s=os.fstat(lfd);need(stat.S_ISREG(s.st_mode) and (s.st_dev,s.st_ino)==(26,952175),'Shared lock identity differs');fcntl.flock(lfd,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BaseException:os.close(lfd);raise
    try:
        v=visible([str(p) for p in roots]);need(not v['observed'] and not v['visibleGradleKotlinPids'],'Known active selected reader or Gradle/Kotlin JVM')
        context=fresh_consumers(roots,old_sources)
        for e in entries:validate(e)
        need(free()['/dev/shm']>=2097152,'SHM intent/bookend records do not fit')
        start=emit(OUT,'START.json',dict(pid=os.getpid(),parentPid=os.getppid(),utc=now(),manifest=pin(SRC/'EXACT-CANDIDATES.json'),protocol=pin(SRC/'PROTOCOL.json'),council=council,free=free(),visibility=v,currentKnownConsumers=context))
        print(json.dumps(dict(START=start,pid=os.getpid())),flush=True)
        before=bookends();gb=emit(OUT,'GUARDS-BEFORE.json',before)
        v=visible([str(p) for p in roots]);need(not v['observed'] and not v['visibleGradleKotlinPids'],'New selected reader/JVM before intent')
        intent=emit(OUT,'INTENT.json',dict(status='FSYNCED_FIXED6_552_LEAF_INTENT',start=start,manifest=pin(SRC/'EXACT-CANDIDATES.json'),protocol=pin(SRC/'PROTOCOL.json'),guardsBefore=gb,currentKnownConsumers=context,allDirectoriesAndUnselectedCachesKeep=True,ordinaryOfflineRegenerationNotByteIdentityPromise=source['recovery']))
        pre=free()
        for e in entries:
            for r in e['files']:
                p=Path(r['path']);directory(p.parent);parent=os.open(p.parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)
                try:
                    expected=(r['device'],r['inode'],r['bytes'],r['mtimeNs'],r['ctimeNs'],r['mode'],r['uid'],r['gid'],r['links'],r['allocatedBytes'])
                    fd=os.open(p.name,os.O_RDONLY|os.O_NOFOLLOW,dir_fd=parent)
                    with os.fdopen(fd,'rb') as f:
                        need(sig(os.fstat(f.fileno()))==expected,'Immediate cache FD identity changed')
                        need(hashlib.file_digest(f,'sha256').hexdigest()==r['sha256'],'Immediate cache SHA differs')
                        need(sig(os.fstat(f.fileno()))==sig(os.stat(p.name,dir_fd=parent,follow_symlinks=False))==expected,'Immediate cache name/FD changed')
                    os.unlink(p.name,dir_fd=parent);REMOVED.append(r);os.fsync(parent)
                finally:os.close(parent)
        post=free();need(len(REMOVED)==552 and all(not os.path.lexists(r['path']) for r in REMOVED),'Exact selected leaves not absent')
        for e in entries:
            for d in e['directories']:need(directory(d['path'])==d,'Kept directory identity changed')
        after=bookends();need(after==before,'Critical proof/source/cache-neighbor state differs');ga=emit(OUT,'GUARDS-AFTER.json',dict(matches=True,state=after))
        custody=emit(OUT,'CUSTODY.json',dict(status='FIXED6_552_DERIVED_SCRIPT_CACHE_LEAVES_ABSENT_ALL_27_DIRS_KEEP',manifest=pin(SRC/'EXACT-CANDIDATES.json'),sourceRecovery=pin(SRC/'SOURCE-ASSOCIATIONS-AND-RECOVERY.json'),protocol=pin(SRC/'PROTOCOL.json'),council=council,guardsAfter=ga,current69WarmCachesAndAllOtherArtifactsKept=True,recovery=source['recovery'],noRawCacheArchiveOrExactFutureKeyClaim=True))
        required=131072
        need(free()[str(ROOT)]>=required,'Actual gained Root space cannot retain compact custody')
        KEEP.mkdir(mode=0o700);records=[]
        for p in [SRC/'PROTOCOL.json',Path(args.council),OUT/'INTENT.json',OUT/'CUSTODY.json']:
            records.append(copy_record(p))
        retention=emit(KEEP,'RETENTION.json',dict(records=records,fullManifestAndRecoveryDetailRemainSHM=[pin(SRC/'EXACT-CANDIDATES.json'),pin(SRC/'SOURCE-ASSOCIATIONS-AND-RECOVERY.json')],compiledScriptCachesNotArchived=True,originalSourcesDependenciesAndProductEvidenceKept=True))
        result.update(status='EXACT_CACHE6_RETIREMENT_CLOSED0',exitCode=0,actualRemovedCount=552,actualFileAllocatedBytesRetired=3342336,all27DirectoriesKept=True,guardsMatch=True,intent=intent,custody=custody,retention=retention,freeBeforeUnlinks=pre,freeAfterUnlinks=post,observedRootNetBeforeRetention=post[str(ROOT)]-pre[str(ROOT)],actualFreedSHMBytes=0)
    except BaseException as error:
        result['errors'].append(type(error).__name__+': '+str(error));result['traceback']=traceback.format_exc();result['actualRemovedLeaves']=REMOVED;result['actualRemovedCount']=len(REMOVED);result['actualFileAllocatedBytesRetired']=sum(r['allocatedBytes'] for r in REMOVED)
        if before is not None:
            try:result['guardsMatch']=bookends()==before
            except BaseException as e:result['guardError']=repr(e)
    finally:
        result.update(pid=os.getpid(),utc=now(),elapsedSeconds=time.monotonic()-t,freeAfter=free())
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

