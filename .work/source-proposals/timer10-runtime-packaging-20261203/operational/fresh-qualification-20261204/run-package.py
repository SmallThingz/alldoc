#!/usr/bin/env python3
"""One fresh normal APP+TEST assembly or separate sign phase; no automatic retry."""
import argparse
import copy
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import signal
import subprocess
import sys
import time
from guard_roles import HERE, approved, custody_snapshot, emit, pin, read, require, verify, verify_ui
from inspect_classes import inventory, verify_pair


def support(b):
    return runpy.run_path(verify(b['maintainedRunner'])['path'])


def source_readback(source,stage):
    rows=[]
    for row in read(source)['files']:
        actual=pin(Path(stage)/row['relativePath'])
        require(all(actual[k]==row['expected'][k] for k in ('bytes','sha256')),'Fresh staged source differs')
        rows.append(actual)
    return rows


def snapshot(b, active_arm):
    retained=[]
    for arm in b['retainedArms'].values():
        for row in read(arm['source'])['files']:
            actual=pin(Path(arm['stage'])/row['relativePath'])
            require(all(actual[k]==row['expected'][k] for k in ('bytes','sha256')),'Retained source changed')
            retained.append(actual)
        for key in ('appClassInventory','testClassInventory'):
            retained += [verify(row) for row in read(arm[key])]
        retained.append(verify(arm['appCompileJar']))
    completed=[]
    for name,arm in b['arms'].items():
        result_path=Path(b['outputRoot'])/name/'assemble-entry/RESULT.json'
        if result_path.is_file():
            prior=read(pin(result_path))
            if prior['status']=='FRESH_TIMER_ARM_APP_AND_TEST_ASSEMBLED_NOT_RUNTIME':
                completed += source_readback(prior['source'],arm['stage'])
                for key in ('appOutputs','testOutputs','javaOutputs'):
                    completed += [verify(row) for row in read(prior[key])]
                completed.append(verify(prior['appCompileJar']))
    parent=read(b['parentComponent'])
    component=[verify(row) for row in parent['bundle'].values()]
    earlier=[]
    for name,other in b['arms'].items():
        if name==active_arm:continue
        for directory in (Path(b['outputRoot'])/name,Path(other['appOutput'])/'outputs/apk'):
            if directory.exists():
                require(directory.resolve(strict=True)==directory,'Earlier output alias')
                for path in sorted(directory.rglob('*')):
                    require(not path.is_symlink(),'Earlier artifact alias')
                    if path.is_file():earlier.append(pin(path))
    return dict(custody=custody_snapshot(b),canonical=[verify(row) for row in b['canonicalGuards']],
        native4=[verify(dict(row,path=str(Path('/workspace/alldoc')/row['path']))) for row in b['native4']],
        heldNative3=[verify(row) for row in b['heldNative3']],ui=verify_ui(b),retained=retained,
        parentComponent=component,completedFreshArmInputs=completed,earlierArtifacts=earlier,
        frozenDesign=[verify(row) for row in b['frozenDesign'].values()])


def admission(b,args):
    resource_pin=pin(args.resource_admission.resolve(strict=True))
    require(resource_pin['sha256']==args.resource_admission_sha256,'Resource SHA differs')
    resource=read(resource_pin)
    selected=b['arms'][args.arm]['phase']+('/'+b['signMetadataPhaseSuffix'] if args.mode=='sign-metadata' else '')
    require(resource['executionAdmission'] is True and resource['scope']==b['scope'] and
        resource['bindingsSha256']==pin(HERE/'BINDINGS.json')['sha256'] and resource['arm']==args.arm and
        args.mode in resource['modes'] and resource['phase']==selected,'Fresh exact Main phase admission required')
    need=resource['additionalBytesRequired']
    require(set(need)=={'/workspace/alldoc','/dev/shm'},'Resource ledger must contain exactly Root and RAM')
    for path,amount in need.items():
        require(type(amount) is int and amount>=0,'Resource need must be a nonnegative integer')
        require(shutil.disk_usage(path).free>=amount,'Free bytes below accepted phase-specific need')
    return resource_pin


def tree(directory):
    directory=Path(directory)
    require(directory.is_dir() and directory.resolve(strict=True)==directory,'Private compiler output missing/aliased')
    result=[]
    for path in sorted(directory.rglob('*')):
        require(not path.is_symlink(),'Compiler output alias')
        if path.is_file():
            row=pin(path);result.append(dict(relativePath=path.relative_to(directory).as_posix(),**row))
    require(any(row['relativePath'].endswith('.kotlin_module') for row in result),'Module metadata missing')
    return result


def assemble(b,name,job,lock_fd,acceptance):
    arm=b['arms'][name]
    verify(b['materializerAdapter'])
    materialized=runpy.run_path(b['materializerAdapter']['path'])['prepare'](b,name,acceptance)
    phase=Path(arm['phase']);command=read(b['commands'][name])
    require(command['cwd']==arm['stage'] and command['requestedTasks']==arm['tasks']==
        [':app:assembleDebug',':app:assembleDebugAndroidTest'],'Wrong fresh ordinary request')
    tmp=Path(command['environment']['TMPDIR'])
    require(tmp.is_dir() and tmp.resolve(strict=True)==tmp,'Materializer JVM temp differs')
    env=dict(command['environment'],ALLDOC_TIMER_ARM=name,ALLDOC_TIMER_BINDINGS_SHA256=pin(HERE/'BINDINGS.json')['sha256'],
        ALLDOC_TIMER_SOURCE_SHA256=materialized['source']['sha256'])
    emit(phase,'START.json',dict(command=b['commands'][name],argv=command['argv'],cwd=command['cwd'],environment=env,
        materialization=materialized,qualification='FRESH_NOT_HISTORICAL'))
    telemetry=runpy.run_path(verify(b['telemetryHelper'])['path'])['ResourceTelemetry'];started=time.monotonic()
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
    helpers=support(b);require(code==0 and not helpers['active_gradle'](),'Fresh assembly failed/JVM remains; no retry')
    graph=read(pin(phase/'TASK-GRAPH.json'));require(graph['allowed'] and graph['requested']==arm['tasks'],'Fresh graph refused')
    lines=(phase/'command.log').read_text(errors='replace').splitlines()
    required=[':app:compileDebugKotlin',':app:compileDebugAndroidTestKotlin',':app:compileDebugAndroidTestJavaWithJavac',
        ':app:bundleDebugClassesToCompileJar',':app:packageDebug',':app:packageDebugAndroidTest']
    outcomes={task:[line for line in lines if line.split()[:3]==['>','Task',task]] for task in required}
    for task in required:require(outcomes[task]==['> Task '+task],'Required fresh normal task did not execute: '+task)
    ui_lines=[line for line in lines if line.split()[:3]==['>','Task',':native-ui:compileDebugKotlin']]
    require(ui_lines==['> Task :native-ui:compileDebugKotlin SKIPPED'],'Only exact retained UI Kotlin may be reused')
    require(read(pin(phase/'NATIVE-UI-REUSE.json'))['allowed'],'R6 UI producer equality refused')
    audits={role:pin(phase/(role+'-KOTLIN-INPUTS.json')) for role in ('APP','TEST')}
    for row in audits.values():require(read(row)['status']=='FRESH_CURRENT_NOT_HISTORICAL','Incorrect audit attribution')
    java=read(pin(phase/'FOCUSED-JAVA-SOURCES.json'));require(java['allowed'] and java['atCompile'],'TEST Java source audit differs')
    app_tree=emit(phase,'APP-KOTLIN-OUTPUTS.json',tree(arm['appClasses']))
    test_tree=emit(phase,'TEST-KOTLIN-OUTPUTS.json',tree(arm['testClasses']))
    java_dir=Path(arm['appOutput'])/'intermediates/javac/debugAndroidTest/compileDebugAndroidTestJavaWithJavac/classes'
    java_classes=inventory(java_dir)
    required_java={'app/smallthingz/alldoc/sharefixture/OriginalShareReceiverActivity',
        'app/smallthingz/alldoc/ui/fixturecleanup/EmptyFixtureTaskPolicy',
        'app/smallthingz/alldoc/ui/fixturecleanup/FixtureCleanupInstrumentation$Reader',
        'app/smallthingz/alldoc/ui/fixturecleanup/FixtureCleanupInstrumentation$AndroidX','app/smallthingz/alldoc/test/BuildConfig'}
    require(required_java<=set(java_classes),'Actual TEST Java/BuildConfig output incomplete')
    java_pin=emit(phase,'TEST-JAVA-OUTPUTS.json',[{k:v[k] for k in ('path','bytes','sha256','name')} for v in java_classes.values()])
    abi=verify_pair(arm['appClasses'],arm['appClasses'],arm['testClasses'],b['testMethods'])
    abi.update(scope='SINGLE_FRESH_ARM_REFERENCES_NOT_CROSS_ARM_OR_RUNTIME',arm=name)
    abi_pin=emit(phase,'CLASS-DATA-ABI.json',abi)
    jar=pin(arm['appCompileJar']);require(jar['bytes']>0,'Completed fresh APP jar empty')
    source_check=emit(phase,'SOURCE-READBACK.json',source_readback(materialized['source'],arm['stage']))
    frozen=helpers['frozen_output'](b,name,phase)
    return dict(status='FRESH_TIMER_ARM_APP_AND_TEST_ASSEMBLED_NOT_RUNTIME',arm=name,materialization=materialized,
        phase=str(phase),source=materialized['source'],sourceReadback=source_check,audits=audits,appOutputs=app_tree,testOutputs=test_tree,
        javaOutputs=java_pin,classDataAbi=abi_pin,appCompileJar=jar,taskLines=outcomes,frozen=frozen,
        qualification='FRESH_NOT_HISTORICAL',testMode='per-arm',runtime=False)


def run(args):
    b=approved(args.acceptance.resolve(strict=True),args.acceptance_sha256);arm=b['arms'][args.arm]
    job=Path(b['outputRoot'])/args.arm/(args.mode+'-entry')
    require(not os.path.lexists(job),'Preserve existing entry; no automatic retry')
    result=dict(status='FAILED_NO_AUTOMATIC_RETRY',arm=args.arm,mode=args.mode,runtime=False);before=None
    with Path(b['lock']).open('rb') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        try:
            require(not support(b)['active_gradle'](),'Gradle/compiler slot not empty')
            resource=admission(b,args)
            job.mkdir(parents=True,exist_ok=False)
            emit(job,'LOCK.json',dict(pid=os.getpid(),nonblockingAcquired=True,acceptance=pin(args.acceptance),resourceAdmission=resource))
            before=snapshot(b,args.arm);emit(job,'GUARDS-BEFORE.json',before)
            if args.mode=='assemble':result.update(assemble(b,args.arm,job,lock.fileno(),pin(args.acceptance)))
            else:
                prior_job=Path(b['outputRoot'])/args.arm/'assemble-entry'
                prior=read(pin(prior_job/'RESULT.json'));release=read(pin(prior_job/'LOCK-RELEASED.json'))
                require(prior['status']=='FRESH_TIMER_ARM_APP_AND_TEST_ASSEMBLED_NOT_RUNTIME' and release['released'] is True,
                    'Closed successful own fresh assembly required')
                phase=Path(arm['phase'])/b['signMetadataPhaseSuffix'];phase.mkdir(exist_ok=False)
                effective=copy.deepcopy(b);effective['arms'][args.arm]['source']=prior['source'];effective['classDataAbi']=prior['classDataAbi']
                result.update(runpy.run_path(verify(b['signMetadataAdapter'])['path'])['process'](effective,args.arm,prior['frozen'],phase))
        except BaseException as error:result['firstFailure']=type(error).__name__+': '+str(error)
        finally:
            try:
                if before is not None:
                    try:
                        after=snapshot(b,args.arm);result['guardsAfter']=emit(job,'GUARDS-AFTER.json',dict(after,matches=after==before))
                        if after!=before:result['status']='GUARD_CLOSURE_FAILURE'
                    except BaseException as error:
                        result['guardError']=type(error).__name__+': '+str(error);result['status']='GUARD_CLOSURE_FAILURE'
                if job.is_dir():emit(job,'RESULT.json',result)
            finally:
                fcntl.flock(lock,fcntl.LOCK_UN)
                if job.is_dir():emit(job,'LOCK-RELEASED.json',dict(pid=os.getpid(),released=True,
                    result=pin(job/'RESULT.json') if (job/'RESULT.json').is_file() else None))
    print(json.dumps(dict(job=str(job),status=result['status'])))
    return 0 if result['status'] in ('FRESH_TIMER_ARM_APP_AND_TEST_ASSEMBLED_NOT_RUNTIME','TIMER_ARM_SIGNED_STATIC_METADATA_NOT_RUNTIME') else 1

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--arm',choices=['candidate','control'],required=True)
    parser.add_argument('--mode',choices=['assemble','sign-metadata'],required=True)
    parser.add_argument('--acceptance',type=Path,required=True);parser.add_argument('--acceptance-sha256',required=True)
    parser.add_argument('--resource-admission',type=Path,required=True);parser.add_argument('--resource-admission-sha256',required=True)
    sys.exit(run(parser.parse_args()))
