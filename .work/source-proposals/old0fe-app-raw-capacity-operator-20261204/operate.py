import ast, fcntl, hashlib, json, os, runpy, stat, sys, time, traceback
from pathlib import Path
sys.dont_write_bytecode=True
B=Path('/dev/shm/alldoc-control8a-build-c64cc5a')
OUT=Path(__file__).resolve().parent
ROOT=Path('/workspace/alldoc')
SRC=B/'resource-root-recovery-20261204/old0fe-app-class-jar-source-20261204'
KEEP=ROOT/'.work/qualification/old0fe-app-raw-custody-20261204-01'
RAW=B/'primary-0fe-current-app-output-20261204-01/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes'
NEWTON=B/'source-reviews/newton-post69-capacity-consumers-20261204/OLD0FE-CONSUMER-TRANSITION-REVIEW.json'
PHASE=B/'app-only-primary-0fe-current-20261204-01/.work/qualification/pdf-r4-app-test-compile-20261204-02'
PKG=B/'app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204'
h=runpy.run_path(str(B/'signed03-ram2-operator-20261204-01/operate.py'))
pin,verify,emit,need,load,now,sig,directory=[h[k] for k in ['pin','verify','emit','need','load','now','sig','directory']]
EXPECTED={'PROPOSAL.json':'a8820479b4e5b0151284ff3f7678ad92eeec8c00e702c622ace2a54aab22e178','PLANNED-EXACT-RESTORE-CONTRACT.json':'7a40fe9521d8efeb723cb266c5dce18862200756ec6df05f13894f0f81457a51','EXACT-RAW-JAR-RECOVERY.json':'cebb285f77789971c4c9183effaf1e3e0ed779838b09dcc6b34925a0a1ce1de3','CURRENT-AND-FROZEN-CONSUMERS.json':'78a573d266ea29a1c7718348bf843e0c3cd4a757e7f2d6b70f1677f1dfc7f21e','review-dirac/COUNCIL.json':'c9f1b1ec052709d6e14f27892299127e9e544dbfb3b1da08fe23bd506a5bcdd9'}

def free():return {str(p):os.statvfs(p).f_bavail*os.statvfs(p).f_frsize for p in [ROOT,Path('/dev/shm')]}

def consumers():
    review=load(NEWTON);need(review['firstMatchingClassSuccessConditionObserved'] is True,'Current success transition required')
    code=PKG/'matching_classdata.py';r=pin(code);text=code.read_text()
    calls=[ast.unparse(x) for x in ast.walk(ast.parse(text)) if isinstance(x,ast.Call) and isinstance(x.func,ast.Name) and x.func.id=='tree']
    allowed={"tree(app['appDestination'], app['appFiles'])","tree(app['appJavaDestination'], app['appJavaFiles'])","tree(ui['uiDestination'], ui['uiFiles'])","tree(output['path'], expected)"}
    need(calls and set(calls)<=allowed and str(RAW) not in text,'Current packaging qualifier has an unexplained raw-tree consumer')
    records=[r,pin(PKG/'run-package.py')];operative={}
    for name in ['BINDINGS.json','ORDINARY-COMMAND.json','COUNCIL-ACCEPT.json']:
        p=PKG/name;operative[name]=pin(p) if p.exists() else None
        if p.exists():
            t=p.read_text();need(str(RAW) not in t,'New operative metadata explicitly binds old raw tree; reconcile exact role first')
    return dict(newtonReview=pin(NEWTON),currentPackagingSource=records,treeCalls=calls,operativeAPK=operative,
        qualification='Only provided current consumer roles, not universal future absence. WIP missing final cells is not a global hold. Closed historical old59/old02/failed68/closed69 readers need whole exact restoration before future payload guards.')

def copy_record(path,name=None):
    p=Path(path);before=pin(p);dest=KEEP/(name or p.name)
    fd=os.open(dest,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
    with p.open('rb') as src,os.fdopen(fd,'wb') as dst:
        while block:=src.read(1048576):dst.write(block)
        dst.flush();os.fsync(dst.fileno())
    after=pin(dest);need((before['bytes'],before['sha256'])==(after['bytes'],after['sha256']),'Root keeper hash/size readback differs')
    with p.open('rb') as a,dest.open('rb') as z:
        while block:=a.read(1048576):need(z.read(len(block))==block,'Independent Root keeper byte comparison differs')
        need(z.read(1)==b'','Extra Root keeper bytes')
    fd=os.open(KEEP,os.O_RDONLY|os.O_DIRECTORY);os.fsync(fd);os.close(fd)
    return dict(original=before,retained=after,fullRawCmp=True)

def run():
    need(not (OUT/'START.json').exists() and not KEEP.exists(),'Never replay an existing original operation')
    for n,sha in EXPECTED.items():need(pin(SRC/n)['sha256']==sha,'Frozen protocol/source differs: '+n)
    need(pin(NEWTON)['sha256']=='ab626e47937c0a555b519115b68cbc5d9a8435542d8c19b38043e38414cda6c5','Additive consumer council differs')
    cn=load(SRC/'review-dirac/COUNCIL.json');need(cn['decision']=='ACCEPT_CONDITIONAL_SOURCE_METADATA_ONLY' and cn['findings']==[],'Original conditional council required')
    nr=load(NEWTON);need(nr['decision']=='ACCEPT_ADDITIVE_SOURCE_CONSUMER_TRANSITION_NOT_UNLINK_ADMISSION','Actual69 transition required')
    for key in ['originalContract','originalDiracCouncil','actualMatchingResult','actualMatchingTerminal','actualMatchingGuards','actualMatchingRelease','matchingCodeCouncil','outside37Catalogue','matchingClassContext']:verify(nr[key])
    result69=load(PHASE/'RESULT.json');release69=load(PHASE/'LOCK-RELEASED.json')
    need(result69['status']=='MATCHING_APP_TEST_CLASSES_COMPILED_NOT_APK_NOT_RUNTIME' and result69['gradleExitCode']==result69['driverExitCode']==0 and release69['released'] and release69['result']==pin(PHASE/'RESULT.json') and load(PHASE/'GUARDS-AFTER.json')['matches'],'Actual matched class success/guards/release differs')
    proof=load(SRC/'EXACT-RAW-JAR-RECOVERY.json');contract=load(SRC/'PLANNED-EXACT-RESTORE-CONTRACT.json');rows=proof['rawFiles'];selected={r['path'] for r in rows}
    need(proof['rawRoot']==str(RAW) and len(rows)==len(selected)==2009 and sum(r['allocatedBytes'] for r in rows)==18538496 and len(proof['directories'])==17,'Exact old0fe APP cohort required')
    need(proof['retainedCompileJar']==contract['retainedCompileJar'] and proof['retainedCompileJar']['sha256']=='2fdffa9332a4830dbaa27347adcc4bee44e06d6d08cf205044c621f8bd84f342','Exact existing immutable JAR2fd required')
    oldop=B/'old-class-jar-operator-20261204-01/operate.py'
    need(pin(oldop)['sha256']=='6a61d0307312a9370cb66fe9d321ae7b7b4496171380eb89b392e9c1570053a9','Existing raw/JAR primitives differ')
    primitive=runpy.run_path(str(oldop))
    cohort=dict(name='OLD0FE_APP_PRE_R4',storage='SHM',rawRoot=str(RAW),files=2009,allocatedBytes=18538496,sourceProof=pin(SRC/'EXACT-RAW-JAR-RECOVERY.json'),savedClassMap=proof['savedClassMap'],retainedCompileJar=proof['retainedCompileJar'])
    protected=load(PHASE/'GUARDS-AFTER.json')['state']['protectedPins']
    protected=[r for r in protected if r['path'] not in selected]
    protected+=load(B/'pdf-r4-test69-operator-20261204-02/CLOSURE.json')['phaseFiles']
    protected+=load(B/'pdf-r4-matching68-operator-20261204-01/CLOSURE.json')['phaseFiles']
    protected+=load(B/'pdf-r4-matching68-operator-20261204-01/APP-PRODUCER-POST-CLOSURE-PROOF.json')['actualNewAppArtifacts']
    protected += [pin(SRC/n) for n in EXPECTED]+[pin(NEWTON),proof['savedClassMap'],proof['retainedCompileJar']]
    protected += [pin(ROOT/'.git/HEAD'),pin(ROOT/'.git/index')]
    protected=list({r['path']:r for r in protected}.values())
    newapp=load(B/'app-only-primary-0fe-current-20261204-01/.work/qualification/pdf-r4-app-test-compile-20261204-01/IN-GRAPH-APP-CLASSDATA.json')
    ui=load(B/'app-only-primary-0fe-current-20261204-01/.work/qualification/primary-0fe-ui-app-02/OUTPUT-BYTE-PROOF.json')
    old=load(ROOT/'.work/source-proposals/r7-primary-ui-app-consumer-prep-20261204/post-enospc-proof-20261204/execution/proof-01/OUTPUT-BYTE-PROOF.json')
    tree_specs=[(newapp['appDestination'],newapp['appFiles']),(newapp['appJavaDestination'],newapp['appJavaFiles']),(ui['uiDestination'],ui['uiFiles']),(old['appDestination'],old['appFiles']),(old['uiDestination'],old['uiFiles'])]
    inv=load(PHASE/'TEST-CLASS-FILES.json')
    for out in inv['outputs']:tree_specs.append((out['path'],{r['relativePath']:{k:r[k] for k in ['bytes','sha256']} for r in out['files']}))
    old_java=str(Path(RAW).parents[3]/'javac/debug/compileDebugJavaWithJavac/classes');tree_specs.append((old_java,ui['appJavaFiles']))
    def bookends():return dict(pins=[verify(r) for r in protected],keptProductTrees=[h['snapshot_tree'](root,expected) for root,expected in tree_specs])
    required_files=[SRC/'EXACT-RAW-JAR-RECOVERY.json',Path(proof['savedClassMap']['path']),SRC/'PLANNED-EXACT-RESTORE-CONTRACT.json',SRC/'review-dirac/COUNCIL.json',NEWTON,SRC/'PROPOSAL.json',SRC/'CURRENT-AND-FROZEN-CONSUMERS.json',SRC/'PINS.json',Path(__file__).resolve()]
    required_blocks=sum(((p.stat().st_size+4095)//4096)*4096 for p in required_files)
    root_required=required_blocks+131072+262144+4096
    current=consumers();before=None;rp=None;records=[];t=time.monotonic()
    outcome=dict(status='OLD0FE_RAW_PREFLIGHT_REFUSED',exitCode=1,errors=[],actualRawFilesRemoved=0,actualSHMAllocatedRetired=0)
    lfd=os.open('/dev/shm/alldoc-prod-combined-debug-build.lock',os.O_RDONLY|os.O_NOFOLLOW)
    try:
        st=os.fstat(lfd);need(stat.S_ISREG(st.st_mode) and (st.st_dev,st.st_ino)==(26,952175),'Existing shared lock identity differs');fcntl.flock(lfd,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BaseException:os.close(lfd);raise
    try:
        available=h['availability']();need(available['freeBytes'][str(ROOT)]>=root_required,'Exact Root keeper/custody/reserve shortfall: required '+str(root_required)+' available '+str(available['freeBytes'][str(ROOT)]))
        need(available['freeBytes']['/dev/shm']>=2097152,'SHM metadata does not fit')
        need(int(available['memory.max'])-int(available['memory.current'])>=268435456,'Streaming ZIP/member proof RSS allowance does not fit')
        v=primitive['visible_users']([str(RAW)]);need(not v['observed'] and not v['activeJvms'],'Current raw consumer or Gradle/Kotlin JVM')
        current=consumers()
        for row in rows:
            s=Path(row['path']).lstat();need(sig(s)==(row['device'],row['inode'],row['bytes'],row['mtimeNs'],row['ctimeNs'],row['mode'],row['uid'],row['gid'],row['links'],row['allocatedBytes']),'Recorded raw identity/mode changed: '+row['path'])
        validated=primitive['validate_tree'](cohort)
        actual_dirs={str(Path(folder)) for folder,_children,_files in os.walk(RAW,followlinks=False)}
        need(actual_dirs=={d['path'] for d in proof['directories']},'Exact 17 directory membership differs')
        for d in proof['directories']:need(directory(d['path'])==d,'Original directory identity changed')
        start=emit(OUT,'START.json',dict(pid=os.getpid(),parentPid=os.getppid(),utc=now(),sourceCouncil=pin(SRC/'review-dirac/COUNCIL.json'),transitionReview=pin(NEWTON),matchingSuccess=pin(PHASE/'RESULT.json'),currentConsumers=current,resources=available,RootFilesRoundedBytes=required_blocks,RootOtherRecordsAllowance=131072,RootReserveBytes=262144,RootDirectoryAllowance=4096,RootAdditionalRequired=root_required,RSSAllowance=268435456,visibility=v,fullCurrentRawJarCmp=True))
        print(json.dumps(dict(START=start,pid=os.getpid())),flush=True)
        before=bookends();gb=emit(OUT,'GUARDS-BEFORE.json',before)
        KEEP.mkdir(mode=0o700)
        remaining=required_blocks
        for path in required_files:
            need(free()[str(ROOT)]>=remaining+131072+262144,'Fresh Root availability dropped below remaining exact custody/reserve')
            records.append(copy_record(path));remaining-=((path.stat().st_size+4095)//4096)*4096
        retention=emit(KEEP,'RETENTION.json',dict(status='EXACT_MODE_MEMBER_MAP_AND_ORIGINAL_BYTE_MAP_DURABLE_RAW_READBACK_PASS',records=records,immutableCompileJar=proof['retainedCompileJar'],futureRestoreContract=pin(SRC/'PLANNED-EXACT-RESTORE-CONTRACT.json'),memberFiles=2009,all17DirectoriesKeep=True,oldSchemaAndHistoryUntouched=True))
        current=consumers();v=primitive['visible_users']([str(RAW)]);need(not v['observed'] and not v['activeJvms'],'Reader/JVM appeared before unlink')
        verify(proof['retainedCompileJar'])
        intent=emit(OUT,'INTENT.json',dict(status='FSYNCED_EXACT_2009_OLD_APP_CLASS_MODULE_UNLINK_INTENT',start=start,cohort=cohort,retention=retention,guardsBefore=gb,currentConsumers=current,all17DirectoriesKeep=True,wholeExactByteModeRestoreBeforeOldRecipeEntry=True))
        copy_record(OUT/'INTENT.json')
        pre=free();step=primitive['unlink_exact'](cohort,validated);post=free()
        need(step['files']==2009 and step['allocatedBytes']==18538496,'Actual exact retirement counts differ')
        after=bookends();need(before==after,'Protected product/JAR/source/history bookends differ')
        ga=emit(OUT,'GUARDS-AFTER.json',dict(matches=True,state=after))
        custody=emit(OUT,'CUSTODY.json',dict(status='OLD_0FE_APP_RAW_2009_ABSENT_EXACT_KEPT_JAR_RESTORATION_REQUIRED',step=step,modeAndMemberRetention=retention,restoreContract=pin(SRC/'PLANNED-EXACT-RESTORE-CONTRACT.json'),originalConditionalCouncil=pin(SRC/'review-dirac/COUNCIL.json'),actualMatchingSuccess=pin(PHASE/'RESULT.json'),consumerTransition=pin(NEWTON),guardsAfter=ga,allOtherProductRootsAndJarsKept=True,physicalInodeTimeContinuityPromised=False,oldFrozenRecipesNeedFullRestoreBeforeAnyRawGuard=True,existingSHMProofNotesKeep=True,wholeAPKFundingClaim=False))
        outcome.update(status='EXACT_OLD0FE_APP_RAW_RETIREMENT_CLOSED0',exitCode=0,actualRawFilesRemoved=2009,actualSHMAllocatedRetired=18538496,logicalBytesRetired=14551702,all17DirectoriesKept=True,guardsMatch=True,immutableJar=proof['retainedCompileJar'],retention=retention,custody=custody,intent=intent,freeBeforeRawUnlinks=pre,freeAfterRawUnlinks=post)
    except BaseException as error:
        outcome['errors'].append(type(error).__name__+': '+str(error));outcome['traceback']=traceback.format_exc()
        outcome['actualRawFilesRemoved']=len(primitive['MUTATED']);outcome['actualSHMAllocatedRetired']=sum(x['allocatedBytes'] for x in primitive['MUTATED'])
        if primitive['MUTATED']:outcome['partialRemovedLeaves']=primitive['MUTATED']
        if before is not None:
            try:outcome['guardsMatch']=bookends()==before
            except BaseException as err:outcome['guardError']=repr(err)
    finally:
        outcome.update(pid=os.getpid(),utc=now(),elapsedSeconds=time.monotonic()-t,freeAfter=free())
        try:
            rp=emit(OUT,'RESULT.json',outcome)
            if KEEP.exists():copy_record(OUT/'RESULT.json')
        finally:
            fcntl.flock(lfd,fcntl.LOCK_UN);os.close(lfd);rel=emit(OUT,'LOCK-RELEASED.json',dict(released=True,pid=os.getpid(),utc=now(),result=rp,errors=outcome['errors']))
        if KEEP.exists():copy_record(OUT/'LOCK-RELEASED.json')
        print(json.dumps(dict(RESULT=rp,RELEASE=rel,status=outcome['status'],errors=outcome['errors'])),flush=True)
    return outcome['exitCode']

if __name__=='__main__':sys.exit(run())
