#!/usr/bin/env python3
"""One admitted fresh primary0fe UI+APP compile job; never materialize, package or sign."""
import argparse
import copy
import fcntl
import json
import os
from pathlib import Path
import runpy
import signal
import subprocess
import time
from input_guard import HERE, approved, common_args, emit, pin, read, require, resource_admission, snapshot, staged_inputs, ui_receipt, verify


def compiler_processes():
    observed, unreadable = [], []
    for process in Path('/proc').iterdir():
        if not process.name.isdigit():
            continue
        try:
            argv = (process / 'cmdline').read_bytes().decode(errors='replace').split('\0')
        except (FileNotFoundError, ProcessLookupError):
            continue
        except PermissionError:
            unreadable.append(int(process.name))
            continue
        if argv and Path(argv[0]).name == 'java' and any(token in arg for arg in argv for token in
                ('org.gradle.', 'GradleDaemon', 'KotlinCompileDaemon', 'kotlin.daemon')):
            observed.append(dict(pid=int(process.name), argv=argv))
    return dict(observed=observed, unreadablePids=unreadable,
                scope='OBSERVED_PROCESS_READBACK_NOT_GLOBAL_PEER_ABSENCE')


def compile_once(b, phase, council, resource, ui, materialized, lock_fd):
    command = copy.deepcopy(b['command'])
    command['environment'].update(ALLDOC_PRIMARY_RESOLVED_BINDINGS=b['resolvedBindingPin']['path'],
        ALLDOC_PRIMARY_RESOLVED_SHA256=b['resolvedBindingPin']['sha256'])
    require(command['cwd'] == b['stage'] and command['argv'][-len(b['requestedTasks']):] == b['requestedTasks'],
            'Compile command differs from the sealed request')
    require(command['environment']['ALLDOC_NATIVE_UI_TRACE_DIR'] == str(phase) and
            command['environment']['TMPDIR'] == str(phase / 'jvm-tmp'), 'Compile phase/temp differs')
    emit(phase, 'START.json', dict(argv=command['argv'], cwd=command['cwd'], environment=command['environment'],
        council=council, resourceAdmission=resource, actualUiSourceReceipt=ui, materialization=materialized,
        bindings=pin(HERE / 'BINDINGS.json'), qualification='FRESH_CURRENT_NOT_HISTORICAL'))
    telemetry = runpy.run_path(verify_helper(b['telemetryHelper']))['ResourceTelemetry']
    started = time.monotonic()
    with (phase / 'command.log').open('xb') as log, telemetry(Path(b['stage']), phase) as resources:
        with subprocess.Popen(command['argv'], cwd=command['cwd'], env=command['environment'], stdout=log,
                stderr=subprocess.STDOUT, start_new_session=True, pass_fds=(lock_fd,)) as child:
            process = dict(pid=child.pid, session=os.getsid(child.pid), parentPid=os.getpid())
            emit(phase, 'PROCESS.json', process)
            def forward(signum, _frame):
                if child.poll() is None:
                    try:
                        os.killpg(child.pid, signum)
                    except ProcessLookupError:
                        pass
            handlers = {sig: signal.signal(sig, forward) for sig in (signal.SIGINT, signal.SIGTERM)}
            try:
                code = resources.wait(child)
                terminal = emit(phase, 'ACTUAL-TERMINAL.json', dict(process, exitCode=code,
                    seconds=time.monotonic() - started))
                resources.finish(child.pid, code)
            finally:
                for sig, previous in handlers.items():
                    signal.signal(sig, previous)
    after_processes = compiler_processes()
    emit(phase, 'PROCESS-READBACK-AFTER.json', after_processes)
    require(code == 0 and not after_processes['observed'], 'Gradle failed or an observed compiler JVM remains; no retry')
    graph = read(pin(phase / 'TASK-GRAPH.json'))
    require(graph['requested'] == b['requestedTasks'] and graph['matches'] and
            all(value is True for value in graph['matches'].values()) and
            all(not graph[key] for key in ('unexpected', 'forbidden', 'badExecs', 'missingRequired')),
            'Actual compile-only graph refused')
    lines = (phase / 'command.log').read_text(errors='replace').splitlines()
    required = b['requestedTasks'] + [':native-ui:compileDebugKotlin', ':native-ui:generateDebugRFile',
                                     ':native-ui:bundleLibCompileToJarDebug']
    outcomes = {task: [line for line in lines if line.split()[:3] == ['>', 'Task', task]] for task in required}
    require(all(outcomes[task] == ['> Task ' + task] for task in required),
            'Fresh UI Kotlin/R/JAR and APP Kotlin/Java/JAR must actually execute, not skip/cache/reuse')
    audits = {}
    for label, output in [('UI', b['uiOutput']), ('APP', b['appOutput'])]:
        inputs = pin(phase / (label + '-CURRENT-KOTLIN-INPUTS.json'))
        outputs = pin(phase / (label + '-CURRENT-KOTLIN-OUTPUTS.json'))
        audit = read(inputs)
        expected = output + '/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes'
        require(audit['moment'] == 'AT_COMPILE_AFTER_DEPENDENCY_PRODUCERS' and
                audit['destination'] == expected and audit['compilerExecutionStrategy'] == 'in-process',
                'Fresh compiler audit destination/profile differs')
        if label == 'UI':
            require(audit['incremental'] is False and len(audit['kotlinSources']) == 420 and
                    not audit['javaSources'], 'Fresh R7 requires exactly 420 Kotlin and zero Java inputs')
        audits[label] = dict(beforeDependencies=pin(phase / (label + '-BEFORE-DEPENDENCIES.json')),
                            inputs=inputs, outputs=outputs)
    java = dict(inputs=pin(phase / 'APP-CURRENT-JAVA-INPUTS.json'),
                outputs=pin(phase / 'APP-CURRENT-JAVA-OUTPUTS.json'))
    require(all(not any(Path(b[key]).rglob('*.apk')) for key in ('appOutput', 'uiOutput')),
            'APK output exists outside the compile-only scope')
    proof = runpy.run_path(str(HERE / 'output-proof.py'))['qualify'](b, phase)
    require(isinstance(proof, dict), 'Output qualifier returned no proof')
    for key in ('actualUiCompileJar', 'actualUiModuleMetadata', 'actualAppCompileJar'):
        verify_helper(proof[key])
    return dict(terminal=terminal, graph=pin(phase / 'TASK-GRAPH.json'), taskLines=outcomes,
                compilerAudits=audits, javaAudit=java, stableTrace=pin(phase / 'KOTLIN-INPUTS.json'),
                outputProof=emit(phase, 'OUTPUT-PROOF.json', proof)), proof


def verify_helper(row):
    from input_guard import verify
    return verify(row)['path']


def actual_provenance(b, phase, result, proof, ui, materialized):
    provenance = copy.deepcopy(read(pin(HERE / 'APP-PROVENANCE.json')))
    provenance.update(state='SOURCE_COMPILED_NOT_RUNTIME_NOT_APK', projectCommit=b['projectCommit'],
        projectTree=b['projectTree'], actualAppSourceCut=b['actualAppSourceCut'], actualHistoryAdoption=b['actualHistoryAdoption'],
        uiTree=b['uiTree'], sourceIdentity=b['sourceIdentity'], actualUiSourceReceipt=ui,
        actualMaterialization=materialized, actualUiCompilerInputs=result['compilerAudits']['UI']['inputs'],
        actualUiCompilerOutputs=result['compilerAudits']['UI']['outputs'],
        actualAppCompilerInputs=result['compilerAudits']['APP']['inputs'],
        actualAppCompilerOutputs=result['compilerAudits']['APP']['outputs'], actualAppJava=result['javaAudit'],
        actualUiCompileJar=proof['actualUiCompileJar'], actualUiModuleMetadata=proof['actualUiModuleMetadata'],
        actualAppCompileJar=proof['actualAppCompileJar'], qualifiedOutputProof=result['outputProof'],
        actualAppRuntimeR=proof['actualAppRuntimeR'], diagnosticBuildConfig=proof['diagnosticBuildConfig'],
        qaProfile=b['qaProfile'], actualAppUnsignedApk=None, actualSignedApp=None, actualResult=None,
        actualResultPath=str(phase / 'RESULT.json'), runtimeVerified=False, nativeRebuilt=False,
        resultPinDirection='RESULT pins this provenance; no circular backhash',
        actualCompileGraph=result['graph'], sourceQualification='FRESH_0FE_CURRENT_APP_NOT_HISTORICAL')
    return emit(phase, 'APP-PROVENANCE-ACTUAL.json', provenance)


def fresh_materialization(b, ui, phase):
    materialized, released, scoped = b['actualStageMaterialization'], b['actualStageRelease'], b['actualScopedInputs']
    require(all(isinstance(row, dict) for row in (materialized, released, scoped)), 'Compile requires actual closed stage inputs')
    require(materialized == pin(Path(b['materializePhase']) / 'RESULT.json') and
            released == pin(Path(b['materializePhase']) / 'LOCK-RELEASED.json'), 'Own new materialization paths differ')
    prior, release = read(materialized), read(released)
    require(prior['status'] == 'PRIMARY_0FE_APP_STAGE_MATERIALIZED' and prior['exitCode'] == 0 and
            release['released'] is True and release['result'] == materialized and
            prior['sourceIdentity'] == b['sourceIdentity'] and prior['bindings'] == b['sealedBindings'] and
            prior['actualUiSourceReceipt'] == ui and prior['native4'] == b['native4'] and
            prior['scopedInputs'] == scoped and read(prior['guardsAfter'])['matches'] is True and
            all(prior[key] == b[key] for key in ('stage', 'appOutput', 'uiOutput', 'uiSource')),
            'Fresh materialization identity/closure differs; no old continuation bridge')
    require(phase.is_dir() and phase.resolve(strict=True) == phase and
            {path.name for path in phase.iterdir()} == {'jvm-tmp'} and
            (phase/'jvm-tmp').resolve(strict=True) == phase/'jvm-tmp', 'Fresh owned compile phase differs')
    for key in ('appOutput', 'uiOutput'):
        directory = Path(b[key])
        require(directory.is_dir() and directory.resolve(strict=True) == directory and not list(directory.iterdir()),
                'New output must still be empty before compile: '+key)
        state = directory.stat(); expected = prior['outputRoots'][key]
        require(state.st_dev == expected['device'] and state.st_ino == expected['inode'], 'New output root replaced')
    stage_rows = staged_inputs(b)
    require(len(stage_rows) == prior['inputCount'] == len(read(scoped)['files']), 'Actual stage membership/count differs')
    return materialized


def main(args):
    b, council = approved(args)
    phase = Path(b['buildPhase'])
    result = dict(status='FAILED_NO_AUTOMATIC_RETRY', exitCode=1, gradleExitCode=None,
                  scope='COMPILE_ONLY_UI_APP_KOTLIN_JAVA_JAR', sourceIdentity=b['sourceIdentity'],
                  apkProduced=False, testsExecuted=False, signingExecuted=False, runtimeVerified=False)
    before = before_stage = proof = ui = materialized = resolved = None
    owned = False
    with Path(b['lock']).open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            ui = ui_receipt(args, b)
            materialized = fresh_materialization(b, ui, phase)
            processes = compiler_processes()
            require(not processes['observed'] and not processes['unreadablePids'], 'Observed/unreadable compiler-process admission')
            owned = True
            resolved = emit(phase, 'RESOLVED-BINDINGS.json', b)
            resource = resource_admission(args, b, 'compile-ui-app', phase, resolved)
            b['resolvedBindingPin'] = resolved
            emit(phase, 'LOCK.json', dict(pid=os.getpid(), acquired=True, mode='LOCK_EX|LOCK_NB', council=council,
                resourceAdmission=resource, actualUiSourceReceipt=ui, processObservation=processes,
                sourceIdentity=b['sourceIdentity'], resolvedBindings=resolved))
            before = snapshot(b); before_stage = staged_inputs(b)
            emit(phase, 'GUARDS-BEFORE.json', dict(guards=before, stagedInputs=before_stage))
            compiled, proof = compile_once(b, phase, council, resource, ui, materialized, lock.fileno())
            result.update(compiled)
        except BaseException as error:
            result['firstFailure'] = type(error).__name__ + ': ' + str(error)
        finally:
            try:
                if before is not None and owned:
                    try:
                        after = snapshot(b); after_stage = staged_inputs(b)
                        matches = after == before and after_stage == before_stage and verify(resolved) == resolved
                        result['guardsAfter'] = emit(phase, 'GUARDS-AFTER.json',
                            dict(guards=after, stagedInputs=after_stage, resolvedBindings=resolved, matches=matches))
                        if not matches:
                            result.update(status='GUARD_CLOSURE_FAILURE', guardError='Protected/staged/resolved inputs changed')
                    except BaseException as error:
                        result.update(status='GUARD_CLOSURE_FAILURE', guardError=type(error).__name__ + ': ' + str(error))
                if proof is not None and 'firstFailure' not in result and 'guardError' not in result:
                    try:
                        result['actualProvenance'] = actual_provenance(b, phase, result, proof, ui, materialized)
                        result['status'] = 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK'
                    except BaseException as error:
                        result['firstFailure'] = type(error).__name__ + ': ' + str(error)
                if owned:
                    terminal_path = phase / 'ACTUAL-TERMINAL.json'
                    if terminal_path.is_file():
                        try:
                            result['terminal'] = pin(terminal_path)
                            result['gradleExitCode'] = read(result['terminal'])['exitCode']
                        except BaseException as error:
                            result.update(status='TERMINAL_READBACK_FAILURE', terminalReadbackError=str(error))
                    success = (result['status'] == 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK' and
                               result['gradleExitCode'] == 0 and 'firstFailure' not in result and 'guardError' not in result)
                    result['exitCode'] = 0 if success else 1
                    if not success and result['status'] == 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK':
                        result['status'] = 'FAILED_NO_AUTOMATIC_RETRY'
                    emit(phase, 'RESULT.json', result)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                if owned:
                    emit(phase, 'LOCK-RELEASED.json', dict(pid=os.getpid(), released=True,
                        result=pin(phase/'RESULT.json') if (phase/'RESULT.json').is_file() else None))
    print(json.dumps(dict(phase=str(phase), **result)))
    return result['exitCode']


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    common_args(parser)
    raise SystemExit(main(parser.parse_args()))
