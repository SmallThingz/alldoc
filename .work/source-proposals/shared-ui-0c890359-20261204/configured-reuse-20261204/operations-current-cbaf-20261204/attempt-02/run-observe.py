#!/usr/bin/env python3
"""One separately admitted UI observation plus unqualified comparison under EXNB."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import runpy
import signal
import subprocess
import sys
import time

sys.dont_write_bytecode=True
from guard import HERE, ROOT, approval, emit, pin, read, require, resource, snapshot, verify

def active_jvms():
    found=[];unreadable=[]
    for p in Path('/proc').iterdir():
        if not p.name.isdigit():continue
        try:args=(p/'cmdline').read_bytes().decode(errors='replace').split('\0')
        except (FileNotFoundError,ProcessLookupError):continue
        except PermissionError:unreadable.append(int(p.name));continue
        if args and Path(args[0]).name=='java' and any(token in arg for arg in args for token in
                ('org.gradle.','GradleDaemon','KotlinCompileDaemon','kotlin.daemon')):
            found.append(dict(pid=int(p.name),argv=args))
    return dict(observed=found,unreadablePids=unreadable,scope='VISIBLE_PROCESS_READBACK_NOT_GLOBAL_PEER_ABSENCE')

def child_once(b,phase,argv,cwd,environment,lock_fd,task_markers,job):
    verify(b['telemetry'])
    telemetry=runpy.run_path(b['telemetry']['path'])['ResourceTelemetry']
    started=time.monotonic()
    with (phase/'command.log').open('xb') as log,telemetry(ROOT,phase,task_markers=task_markers) as resources:
        with subprocess.Popen(argv,cwd=cwd,env=environment,stdout=log,stderr=subprocess.STDOUT,
                              start_new_session=True,pass_fds=(lock_fd,)) as child:
            identity=dict(pid=child.pid,session=os.getsid(child.pid),parentPid=os.getpid())
            memory=dict(phase=str(phase),**identity);job.setdefault('children',[]).append(memory)
            def forward(signum,_frame):
                if child.poll() is None:
                    try:os.killpg(child.pid,signum)
                    except ProcessLookupError:pass
            handlers={sig:signal.signal(sig,forward) for sig in (signal.SIGINT,signal.SIGTERM)}
            first=None;code=None;terminal=None
            try:
                emit(phase,'PROCESS.json',identity)
                code=resources.wait(child)
            except BaseException as error:
                first=error
            finally:
                # Collect this same child even if a receipt write failed after launch.
                if code is None:code=resources.wait(child)
                memory['exitCode']=code
                try:
                    terminal=emit(phase,'ACTUAL-TERMINAL.json',dict(identity,exitCode=code,seconds=time.monotonic()-started))
                    resources.finish(child.pid,code)
                except BaseException as error:
                    memory['terminalWriteFailure']=type(error).__name__+': '+str(error)
                    if first is None:first=error
                for sig,handler in handlers.items():signal.signal(sig,handler)
            if first is not None:raise first
    return code,terminal

def observation(b,phase,lock_fd,job):
    command=read(b['command'])
    emit(phase,'START.json',dict(command=b['command'],argv=command['argv'],cwd=command['cwd'],environment=command['environment'],
        component=b['componentSource'],sourceContext='OBSERVE_CURRENT_CBAF_CONTEXT',selectedProductionCompilerBodyAllowed=False,
        normalForegroundAuxiliaryCompilerMayRun=True,gradleSuccessExpected=False))
    code,terminal=child_once(b,phase,command['argv'],command['cwd'],command['environment'],lock_fd,True,job)
    require(code==1,'Expected actual intentional observer stop exit1, not Gradle PASS')
    after=active_jvms();emit(phase,'JVM-READBACK-AFTER.json',after)
    require(not after['observed'],'Observed compiler JVM remains; preserve failure/no retry')
    records=Path(b['observerInputs']['receiptDirectory'])
    require({p.name for p in records.iterdir()}=={'GRAPH-READY.json','CONFIGURED-CONTEXT.json'},'Missing/extra observer records: UNOBSERVED is not success')
    graph_pin=pin(records/'GRAPH-READY.json');context_pin=pin(records/'CONFIGURED-CONTEXT.json')
    graph=read(graph_pin);context=read(context_pin);actual=read(pin(phase/'UI-GRAPH-ACTUAL.json'))
    require(all(value is True for value in actual['matches'].values()) and actual['tasks']==b['graph']['tasks'] and
            graph['tasks']==[x['path'] for x in b['graph']['tasks']] and graph['fullInputs']=='DEFERRED' and
            graph['task']==context['task']==b['logicalCompilerTask'] and context['sourceContext']=='OBSERVE_CURRENT_CBAF_CONTEXT' and
            graph['executionTask']==context['executionTask']==b['scheduledTask'] and
            graph['productionCompilerTaskScheduled'] is False and context['compilerTaskScheduled'] is False and
            context['moment']=='AT_DEPENDENCY_COMPLETE_BEFORE_COMPILER_BODY' and
            context['observationKind']=='CONFIGURED_CONTEXT_NOT_COMPILATION_NOT_REUSE', 'Graph/lifecycle/current record mismatch')
    require(len(context['kotlinSources'])==420 and not context['javaSources'] and
            context['incremental'] is False and context['compilerExecutionStrategy']=='in-process','Actual UI source/profile differs')
    lines=(phase/'command.log').read_text(errors='replace').splitlines()
    require(any('DEDICATED_CBAF_CONTEXT_RECORDED_NO_PRODUCTION_COMPILER_SCHEDULED' in line for line in lines),'Actual dedicated stop marker missing')
    task_lines=[line for line in lines if line.startswith('> Task ')]
    paths=[line.split()[2] for line in task_lines]
    require(len(paths)==len(set(paths)) and set(paths)==set(graph['tasks']),'Exact11 task outcome rows required')
    require([line for line in task_lines if line.split()[2]==b['scheduledTask']]==['> Task '+b['scheduledTask']+' FAILED'],
            'Selected observer action did not end in its expected failure; refuse unobserved/skip')
    allowed={'','UP-TO-DATE','NO-SOURCE','SKIPPED'}
    for line in task_lines:
        if line.split()[2]!=b['scheduledTask']:
            require(' '.join(line.split()[3:]) in allowed,'Unexpected dependency task outcome')
    aux=phase/'FOREGROUND-AUX-INPUTS.json'
    foreground=[line for line in task_lines if line.split()[2]==':native-ui:generateNativeForegroundResources'][0]
    if foreground=='> Task :native-ui:generateNativeForegroundResources':
        require(aux.is_file(),'Executed auxiliary resource producer lacks its input receipt')
    attr=emit(phase,'OBSERVATION-ATTRIBUTION.json',dict(scope='DEPENDENCY_COMPLETE_OBSERVER_STOP_BEFORE_COMPILER',
        exitCode=1,actualTerminal=terminal,observerSource=b['observerInputs']['observerSource'],liveInputs=b['liveObserverInputs'],
        graph=graph_pin,context=context_pin,compilerTaskSucceeded=False,selectedProductionCompilerBodyEntered=False,
        productionCompilerTaskScheduled=False,actualObservationTask=b['scheduledTask'],getterSourceOrigin=b['getterSourceOrigin'],
        normalForegroundAuxiliaryInputReceipt=pin(aux) if aux.exists() else None,actualTaskLines=task_lines,command=b['command']))
    return dict(graph=graph_pin,context=context_pin,executionAttribution=attr,liveInputs=b['liveObserverInputs']),terminal

def run(args):
    b,council=approval(args);phase=Path(b['phase'])
    require(phase.parent==ROOT/'.work/qualification' and phase.parent.resolve(strict=True)==phase.parent and
            not os.path.lexists(phase),'Fresh physical Root qualification phase required')
    result=dict(status='FAILED_NO_AUTOMATIC_RETRY',observation=None,comparison=None,
        currentCanonicalAuthority=b['currentCanonicalAuthority'],currentTargetProjection=b['currentTargetProjection'],
        compiledCohort='UNCHANGED_RETAINED_CBAF_072C_E23_PRIVATE2CAF_DC86',targetSourceEquivalenceQualified=False,
        selectedProductionKotlinCompiled=False,reuseAdmitted=False,skipAdmitted=False,apkProduced=False,
        sdk=False,native=False,oldGradleExitCode=1,oldOriginalClosure='UNKNOWN_ZERO_RESULT_ZERO_RELEASE_PARTIAL_GUARDS_AFTER')
    before=None;owned=False;gradle_terminal=None;comparison_terminal=None
    with Path(b['lock']).open('rb') as lock:
        try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        except BlockingIOError:
            print('BUSY shared EXNB lock; no takeover/wait/kill');return 75
        try:
            phase.mkdir(mode=0o700);owned=True
            emit(phase,'LOCK.json',dict(pid=os.getpid(),mode='LOCK_EX|LOCK_NB',acquired=True,council=council))
            capacity=resource(args,b);emit(phase,'RESOURCE-INTAKE.json',capacity)
            processes=active_jvms();emit(phase,'JVM-READBACK-BEFORE.json',processes)
            require(not processes['observed'],'Observed Gradle/Kotlin JVM active; current39 has priority')
            before=snapshot(b);emit(phase,'GUARDS-BEFORE.json',before)
            (phase/'jvm-tmp').mkdir(mode=0o700)
            Path(b['observerInputs']['receiptDirectory']).mkdir(mode=0o700)
            current,gradle_terminal=observation(b,phase,lock.fileno(),result);result['observation']=current
            component=read(b['componentSource'])
            live=dict(schema=1,mode='COMPARE_CAPTURED_CONTEXT_NOT_ADMIT_REUSE',policy=b['comparisonPolicy'],
                sourceContext='OBSERVE_CURRENT_CBAF_CONTEXT',newRoots=b['roots'],newFullSourceReceipt=None,
                observations=dict(UI=current,APP=None),runtimeArtifactBinding=None)
            inputs=emit(phase,'COMPARISON-INPUTS.json',live)
            compare_phase=phase/'comparison';compare_phase.mkdir(mode=0o700)
            argv=[b['python'],'-B',component['comparer']['path'],'--policy',b['comparisonPolicy']['path'],
                '--live-inputs',inputs['path'],'--result',str(phase/'COMPARISON-RESULT.json')]
            command=read(b['command'])
            emit(compare_phase,'START.json',dict(argv=argv,cwd=b['stage'],environment=command['environment'],inputs=inputs))
            code,comparison_terminal=child_once(b,compare_phase,argv,b['stage'],command['environment'],lock.fileno(),False,result)
            require(code==2,'Comparison must produce the declared data-only NOT_QUALIFIED exit2')
            output=pin(phase/'COMPARISON-RESULT.json');data=read(output)
            require(data['status']=='CONFIGURED_REUSE_NOT_QUALIFIED' and data['observedSourceContext']=='OBSERVE_CURRENT_CBAF_CONTEXT' and
                data['observedUiCommit']=='cbafb22be7ea37ac2d81f6ab1d181abdd85a8b51' and set(data['comparisons'])=={'UI'} and
                not any(data[key] for key in ('reuseAdmitted','skipAdmitted','executionAdmitted','producerRelabeled','runtimeDexInputQualified')),
                'Data report cannot become a reuse/new0c/APP/runtime grant')
            result.update(status='CURRENT_CBAF_UI_CONTEXT_OBSERVED_REUSE_NOT_QUALIFIED',comparison=output,
                capturedUiFieldsMatch=data['comparisons']['UI']['capturedFieldsMatch'],actualGradleExit=1,actualComparisonExit=2,
                appObservation='UNOBSERVED',normalForegroundAuxiliaryCompilerMayHaveRun=True)
        except BaseException as error:
            result['firstFailure']=type(error).__name__+': '+str(error)
        finally:
            try:
                if before is not None:
                    try:
                        after=snapshot(b);approval(args);matches=after==before
                        result['guardsAfter']=emit(phase,'GUARDS-AFTER.json',dict(state=after,matches=matches))
                        require(matches,'Protected byte/source/native/role bookend mismatch')
                    except BaseException as error:
                        result['closureFailure']=type(error).__name__+': '+str(error);result['status']='GUARD_CLOSURE_FAILURE'
                else:result['guardClosure']='UNQUALIFIED_NO_COMPLETE_BEFORE'
                if owned:
                    # Retain child terminal even when a later postcondition raised.
                    for path,key in [(phase/'ACTUAL-TERMINAL.json','actualGradleTerminal'),
                                     (phase/'comparison/ACTUAL-TERMINAL.json','actualComparisonTerminal')]:
                        if path.is_file():result[key]=pin(path)
                    result['exitCode']=0 if result['status']=='CURRENT_CBAF_UI_CONTEXT_OBSERVED_REUSE_NOT_QUALIFIED' else 1
                    try:emit(phase,'RESULT.json',result)
                    except BaseException as error:
                        result.update(status='RESULT_RECEIPT_WRITE_FAILURE',exitCode=1,
                            resultWriteFailure=type(error).__name__+': '+str(error))
            finally:
                fcntl.flock(lock,fcntl.LOCK_UN)
                if owned:
                    try:
                        emit(phase,'LOCK-RELEASED.json',dict(released=True,pid=os.getpid(),
                            result=pin(phase/'RESULT.json') if (phase/'RESULT.json').is_file() else None))
                    except BaseException as error:
                        result.update(status='RELEASE_RECEIPT_WRITE_FAILURE',exitCode=1,
                            releaseWriteFailure=type(error).__name__+': '+str(error))
    print(json.dumps(result))
    return result['exitCode']

if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source-sha256',required=True)
    parser.add_argument('--acceptance',type=Path,required=True);parser.add_argument('--acceptance-sha256',required=True)
    parser.add_argument('--resource-admission',type=Path,required=True);parser.add_argument('--resource-sha256',required=True)
    raise SystemExit(run(parser.parse_args()))
