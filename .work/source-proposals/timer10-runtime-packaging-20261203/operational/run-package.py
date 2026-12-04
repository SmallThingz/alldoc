#!/usr/bin/env python3
"""One reviewed arm, ordinary unsigned assembly or sign/metadata; never compile retained Kotlin."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import signal
import stat
import subprocess
import sys
import time
import zipfile
from guard_roles import HERE, approved, custody_snapshot, emit, pin, read, require, verify, verify_ui
from inspect_classes import inventory


def active_gradle():
    found = []
    for process in Path('/proc').iterdir():
        if not process.name.isdigit(): continue
        try: args = (process/'cmdline').read_bytes().decode(errors='replace').split('\0')
        except (FileNotFoundError,PermissionError,ProcessLookupError): continue
        if args and Path(args[0]).name == 'java' and any(x in a for a in args for x in
                ('org.gradle.','GradleDaemon','KotlinCompileDaemon','kotlin.daemon')):
            found.append(dict(pid=int(process.name),argv=args))
    return found


def class_guards(row):
    return [verify(item) for item in read(row)]


def snapshot(b, active_arm):
    source = read(b['baseSource'])
    staged = []
    for arm in b['arms'].values():
        materialized = read(arm['source'])
        for row in materialized['files']:
            actual = pin(Path(arm['stage'])/row['relativePath'])
            require(all(actual[k] == row['expected'][k] for k in ('bytes','sha256')), 'Warm source input differs')
            staged.append(actual)
    classes = {name:dict(app=class_guards(arm['appClassInventory']),test=class_guards(arm['testClassInventory']),
                        appJar=verify(arm['appCompileJar'])) for name,arm in b['arms'].items()}
    earlier_artifacts=[]
    for name,other in b['arms'].items():
        if name == active_arm: continue
        for directory in (Path(b['outputRoot'])/name,Path(other['appOutput'])/'outputs/apk'):
            if not directory.exists(): continue
            require(directory.resolve(strict=True)==directory,'Earlier artifact directory alias')
            for path in sorted(directory.rglob('*')):
                require(not path.is_symlink(),'Earlier artifact alias')
                if path.is_file():earlier_artifacts.append(pin(path))
    qualified=read(b['reuseQualification'])
    retained_outputs=[]
    for name,arm in b['arms'].items():
        for task,directory in [(':app:compileDebugKotlin',arm['appClasses']),(':app:compileDebugAndroidTestKotlin',arm['testClasses'])]:
            for row in qualified['arms'][name]['tasks'][task]['outputFiles']:
                retained_outputs.append(verify(dict(row,path=str(Path(directory)/row['relativePath']))))
    return dict(custody=custody_snapshot(b),canonical=[verify(r) for r in b['canonicalGuards']],
        native4=[verify(dict(row,path=str(Path('/workspace/alldoc')/row['path']))) for row in b['native4']],
        native3Held=[verify(r) for r in b['heldNative3']],ui=verify_ui(b),staged=staged,classes=classes,
        earlierPrivateArtifacts=earlier_artifacts,qualifiedFullOutputs=retained_outputs,frozenDesign=[verify(r) for r in b['frozenDesign'].values()],qualifiedRun=verify(b['qualifiedRun']),
        qualifiedRelease=verify(b['qualifiedRelease']))


def admission(b, args):
    arm_name, mode = args.arm, args.mode
    missing = [key for key in ('reuseQualification','signingProfile') if b.get(key) is None]
    require(not missing,'UNBOUND source packet; no execution: '+','.join(missing))
    actual_resource = pin(args.resource_admission.resolve(strict=True))
    require(actual_resource['sha256'] == args.resource_admission_sha256, 'Fresh resource receipt SHA differs')
    resource = read(actual_resource)
    require(resource['executionAdmission'] is True and resource['scope'] == 'timer10-runtime-packaging' and
            resource['arm'] == arm_name and mode in resource['modes'] and
            resource['phase'] == (b['arms'][arm_name]['phase'] if mode == 'assemble' else
                b['arms'][arm_name]['phase']+'/'+b['signMetadataPhaseSuffix']), 'Fresh exact Main/resource admission required')
    require(resource['bindingsSha256'] == pin(HERE/'BINDINGS.json')['sha256'], 'Resource admission binds another source packet')
    qualification = read(b['reuseQualification'])
    require(qualification['bound'] is True and qualification['sourceDerivedOptionsReviewed'] is True,
            'Full effective config/module/output provenance is unqualified')
    for name,arm in b['arms'].items():
        for task in (':app:compileDebugKotlin',':app:compileDebugAndroidTestKotlin'):
            proof=qualification['arms'][name]['tasks'][task]
            require(proof['effectiveOptions'] is not None and proof['sourceFiles'] and
                    any(row['relativePath'].endswith('.kotlin_module') for row in proof['outputFiles']),
                    'Full options/source/module metadata proof is incomplete')
    require(b['defaultTestMode'] == 'per-arm' and b['sharedTestArtifactQualified'] is False,
            'One shared TEST requires a separate actual dual-context qualification')
    # The operator's accepted peak ledger supplies filesystem-specific additional need, not a universal floor.
    for path,needed in resource['additionalBytesRequired'].items():
        require(path in ('/workspace/alldoc','/dev/shm') and type(needed) is int and needed >= 0,'Resource ledger path/value differs')
        require(shutil.disk_usage(path).free >= needed,'Actual free space below this accepted phase ledger')
    return resource


def frozen_output(b, arm_name, phase):
    arm = b['arms'][arm_name]
    out = Path(arm['appOutput'])
    result = {}
    for role,folder,package,variant in [('app','outputs/apk/debug','app.smallthingz.alldoc','debug'),
            ('test','outputs/apk/androidTest/debug','app.smallthingz.alldoc.test','debugAndroidTest')]:
        directory = out/folder
        meta_path = directory/'output-metadata.json'
        meta = json.loads(meta_path.read_text())
        require(meta['applicationId'] == package and meta['variantName'] == variant and len(meta['elements']) == 1,
                'Ordinary APK metadata identity differs')
        entry = meta['elements'][0]
        require(entry['filters'] == ([dict(filterType='ABI',value='arm64-v8a')] if role == 'app' else []),'APK ABI filters differ')
        leaf = entry['outputFile']
        require(Path(leaf).name == leaf and leaf.endswith('.apk'),'APK output leaf differs')
        apk = directory/leaf
        with zipfile.ZipFile(apk) as archive:
            names = archive.namelist(); require(len(names)==len(set(names)),'Duplicate APK entries')
            native = {name for name in names if name.endswith('.so')}
            expected = {r['archivePath'] for r in b['jniArchiveMap']} if role == 'app' else set()
            require(native == expected,'Native archive membership differs')
            if role == 'app':
                for row in b['jniArchiveMap']:
                    with archive.open(row['archivePath']) as member:
                        digest = hashlib.file_digest(member,'sha256').hexdigest()
                    require(digest == row['sha256'] and archive.getinfo(row['archivePath']).file_size == row['bytes'],
                            'APP_SOURCE jni row -> APK lib/ mapping differs')
        # Explicit independent copies: their peak is accounted by the external resource admission.
        destination = Path(arm['frozenDirectory'])/role
        destination.mkdir(parents=True,exist_ok=False)
        for original,name in [(apk,'unsigned.apk'),(meta_path,'output-metadata.json')]:
            with original.open('rb') as src,(destination/name).open('xb') as dst: shutil.copyfileobj(src,dst)
            require(pin(original)['sha256']==pin(destination/name)['sha256'],'Frozen APK/metadata copy differs')
        result[role] = dict(apk=pin(destination/'unsigned.apk'),metadata=pin(destination/'output-metadata.json'))
    return result


def assemble(b, arm_name, phase, lock_fd):
    arm = b['arms'][arm_name]
    command = read(b['commands'][arm_name])
    require(command['cwd'] == arm['stage'] and command['requestedTasks'] == arm['tasks'] ==
            [':app:assembleDebug',':app:assembleDebugAndroidTest'],'Wrong ordinary arm command')
    Path(command['environment']['TMPDIR']).mkdir(mode=0o700)
    env = dict(command['environment'],ALLDOC_TIMER_ARM=arm_name,
               ALLDOC_TIMER_BINDINGS_SHA256=pin(HERE/'BINDINGS.json')['sha256'])
    emit(phase,'START.json',dict(argv=command['argv'],cwd=command['cwd'],environment=env,command=b['commands'][arm_name]))
    telemetry = runpy.run_path(verify(b['telemetryHelper'])['path'])['ResourceTelemetry']
    started = time.monotonic()
    with (phase/'command.log').open('xb') as log,telemetry(Path(arm['stage']),phase) as resources:
        with subprocess.Popen(command['argv'],cwd=arm['stage'],env=env,stdout=log,stderr=subprocess.STDOUT,
                              start_new_session=True,pass_fds=(lock_fd,)) as child:
            def forward(sig,_):
                if child.poll() is None:
                    try:os.killpg(child.pid,sig)
                    except ProcessLookupError:pass
            handlers={sig:signal.signal(sig,forward) for sig in (signal.SIGTERM,signal.SIGINT)}
            try:
                emit(phase,'PROCESS.json',dict(pid=child.pid,session=os.getsid(child.pid),parentPid=os.getpid()))
                code=resources.wait(child)
                emit(phase,'ACTUAL-TERMINAL.json',dict(pid=child.pid,exitCode=code,seconds=time.monotonic()-started))
                resources.finish(child.pid,code)
            finally:
                for sig,old in handlers.items():signal.signal(sig,old)
    require(code == 0 and not active_gradle(),'Ordinary assembly failed or JVM remains active; no retry')
    graph=read(pin(phase/'TASK-GRAPH.json'));require(graph['allowed'] and graph['requested']==arm['tasks'],'Assembly graph differs')
    lines=(phase/'command.log').read_text(errors='replace').splitlines()
    tasks=[':app:compileDebugKotlin',':app:compileDebugAndroidTestKotlin',':native-ui:compileDebugKotlin',
           ':app:compileDebugAndroidTestJavaWithJavac',':app:packageDebug',':app:packageDebugAndroidTest']
    outcomes={task:[line for line in lines if line.split()[:3]==['>','Task',task]] for task in tasks}
    for line in lines:
        parts=line.split()
        if len(parts)>=3 and parts[:2]==['>','Task'] and parts[2].endswith('Kotlin'):
            require(len(parts)>3 and parts[3] in ('SKIPPED','NO-SOURCE','UP-TO-DATE'),'Unexpected actual auxiliary Kotlin compile')
    for task in tasks[:3]:require(outcomes[task]==['> Task '+task+' SKIPPED'],'Retained Kotlin must be qualified SKIPPED')
    for task in tasks[3:]:require(outcomes[task]==['> Task '+task],'Normal TEST javac and both package tasks must execute')
    for name in ['APP-KOTLIN-REUSE.json','TEST-KOTLIN-REUSE.json','NATIVE-UI-REUSE.json']:
        audit=read(pin(phase/name));require(audit['allowed'],'Post-dependency Kotlin/UI reuse refused')
    java=read(pin(phase/'FOCUSED-JAVA-SOURCES.json'))
    require(java['allowed'] and java['atCompile'] and java['expectedOwnedTestAnnotations']==10,'Exact normal TEST Java source audit differs')
    java_dir=Path(arm['appOutput'])/'intermediates/javac/debugAndroidTest/compileDebugAndroidTestJavaWithJavac/classes'
    java_classes=inventory(java_dir)
    required={'app/smallthingz/alldoc/sharefixture/OriginalShareReceiverActivity',
        'app/smallthingz/alldoc/ui/fixturecleanup/EmptyFixtureTaskPolicy',
        'app/smallthingz/alldoc/ui/fixturecleanup/FixtureCleanupInstrumentation$Reader',
        'app/smallthingz/alldoc/ui/fixturecleanup/FixtureCleanupInstrumentation$AndroidX',
        'app/smallthingz/alldoc/test/BuildConfig'}
    require(required <= set(java_classes),'Normal TEST Java/helper/BuildConfig outputs incomplete')
    frozen=frozen_output(b,arm_name,phase)
    return dict(status='TIMER_ARM_UNSIGNED_APP_AND_TEST_ASSEMBLED_RETAINED_KOTLIN',arm=arm_name,
        graph=pin(phase/'TASK-GRAPH.json'),taskLines=outcomes,javaAudit=pin(phase/'FOCUSED-JAVA-SOURCES.json'),
        javaClassInventory=emit(phase,'TEST-JAVA-CLASSES.json',[{k:r[k] for k in ('path','bytes','sha256','name')} for r in java_classes.values()]),
        frozen=frozen,testMode='per-arm',runtime=False)


def run(args):
    b=approved(args.acceptance.resolve(strict=True),args.acceptance_sha256)
    arm=b['arms'][args.arm]
    phase=Path(arm['phase']) if args.mode=='assemble' else Path(arm['phase'])/b['signMetadataPhaseSuffix']
    require(not os.path.lexists(phase), 'This operation phase already exists; preserve prior attempt')
    with Path(b['lock']).open('rb') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        result=dict(status='FAILED_NO_AUTOMATIC_RETRY',arm=args.arm,mode=args.mode,runtime=False)
        before=None
        try:
            require(not active_gradle(),'Compiler/Gradle slot not empty')
            resource = admission(b,args)
            phase.mkdir(parents=False,exist_ok=False)
            emit(phase,'LOCK.json',dict(pid=os.getpid(),nonblockingAcquired=True,acceptance=pin(args.acceptance),
                resourceAdmission=pin(args.resource_admission.resolve(strict=True))))
            before=snapshot(b,args.arm);emit(phase,'GUARDS-BEFORE.json',before)
            if args.mode=='assemble':result.update(assemble(b,args.arm,phase,lock.fileno()))
            else:
                previous=read(pin(Path(arm['phase'])/'RESULT.json'))
                released=read(pin(Path(arm['phase'])/'LOCK-RELEASED.json'))
                require(previous['status']=='TIMER_ARM_UNSIGNED_APP_AND_TEST_ASSEMBLED_RETAINED_KOTLIN' and
                        released['released'] is True,'Closed successful own assembly required')
                verify(b['signMetadataAdapter'])
                result.update(runpy.run_path(b['signMetadataAdapter']['path'])['process'](b,args.arm,previous['frozen'],phase))
        except BaseException as error:result['firstFailure']=type(error).__name__+': '+str(error)
        finally:
            try:
                if before is not None:
                    try:
                        after=snapshot(b,args.arm);result['guardsAfter']=emit(phase,'GUARDS-AFTER.json',dict(after,matches=after==before))
                        if after!=before:result['status']='GUARD_CLOSURE_FAILURE'
                    except BaseException as error:
                        result['guardError']=type(error).__name__+': '+str(error);result['status']='GUARD_CLOSURE_FAILURE'
                if phase.is_dir():emit(phase,'RESULT.json',result)
            finally:
                fcntl.flock(lock,fcntl.LOCK_UN)
                if phase.is_dir():emit(phase,'LOCK-RELEASED.json',dict(pid=os.getpid(),released=True,
                    result=pin(phase/'RESULT.json') if (phase/'RESULT.json').is_file() else None))
        print(json.dumps(dict(phase=str(phase),status=result['status'])))
        return 0 if result['status'] in ('TIMER_ARM_UNSIGNED_APP_AND_TEST_ASSEMBLED_RETAINED_KOTLIN',
                                       'TIMER_ARM_SIGNED_STATIC_METADATA_NOT_RUNTIME') else 1

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--arm',choices=['candidate','control'],required=True)
    parser.add_argument('--mode',choices=['assemble','sign-metadata'],required=True)
    parser.add_argument('--acceptance',type=Path,required=True)
    parser.add_argument('--acceptance-sha256',required=True)
    parser.add_argument('--resource-admission',type=Path,required=True)
    parser.add_argument('--resource-admission-sha256',required=True)
    sys.exit(run(parser.parse_args()))
