#!/usr/bin/env python3
"""One admitted fresh primary R7 UI+APP compile job; never materialize, package or sign."""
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
from input_guard import HERE, approved, common_args, emit, pin, read, require, resource_admission, snapshot, staged_inputs, ui_receipt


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
    command = b['command']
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
    require(provenance['projectCommit'] == b['projectCommit'] and provenance['projectTree'] == b['projectTree'],
            'Frozen APP provenance names another immutable source')
    provenance.update(state='SOURCE_COMPILED_NOT_RUNTIME_NOT_APK', actualUiSourceReceipt=ui,
        actualMaterialization=materialized, actualUiCompilerInputs=result['compilerAudits']['UI']['inputs'],
        actualUiCompilerOutputs=result['compilerAudits']['UI']['outputs'],
        actualAppCompilerInputs=result['compilerAudits']['APP']['inputs'],
        actualAppCompilerOutputs=result['compilerAudits']['APP']['outputs'], actualAppJava=result['javaAudit'],
        actualUiCompileJar=proof['actualUiCompileJar'], actualUiModuleMetadata=proof['actualUiModuleMetadata'],
        actualAppCompileJar=proof['actualAppCompileJar'], qualifiedOutputProof=result['outputProof'],
        actualAppUnsignedApk=None, actualSignedApp=None, actualResult=None,
        actualResultPath=str(phase / 'RESULT.json'), runtimeVerified=False, nativeRebuilt=False,
        resultPinDirection='RESULT pins this provenance; no circular backhash',
        actualCompileGraph=result['graph'], sourceQualification='FRESH_CURRENT_NOT_HISTORICAL')
    return emit(phase, 'APP-PROVENANCE-ACTUAL.json', provenance)


def prior_phase_files(c):
    directory = Path(c['priorPhase'])
    require(directory.is_dir() and directory.resolve(strict=True) == directory, 'Prior phase must remain physical')
    expected = c['priorPhaseFiles']
    require(len({row['path'] for row in expected}) == len(expected) and
            all(Path(row['path']).is_relative_to(directory) for row in expected), 'Prior phase file catalog differs')
    actual = {str(path) for path in directory.rglob('*') if path.is_file()}
    require(actual == {row['path'] for row in expected}, 'Prior failed phase regular-file membership changed')
    return [pin(Path(verify_helper(row))) for row in expected]


def closed_failed_attempt(c, b):
    failed, terminal = read(c['priorCompileResult']), read(c['priorCompileTerminal'])
    release, graph = read(c['priorCompileRelease']), read(c['priorCompileGraph'])
    for key, leaf in [('priorCompileResult', 'RESULT.json'), ('priorCompileTerminal', 'ACTUAL-TERMINAL.json'),
                      ('priorCompileRelease', 'LOCK-RELEASED.json'), ('priorCompileGraph', 'TASK-GRAPH.json'),
                      ('priorCompileGuardsAfter', 'GUARDS-AFTER.json'), ('priorCompileLog', 'command.log')]:
        require(c[key]['path'] == str(Path(c['priorPhase']) / leaf), 'Prior attempt path association differs')
    require(failed['status'] == 'FAILED_NO_AUTOMATIC_RETRY' and failed['exitCode'] == terminal['exitCode'] == 1 and
            failed['terminal'] == c['priorCompileTerminal'] and release['released'] is True and
            release['result'] == c['priorCompileResult'] and failed['guardsAfter'] == c['priorCompileGuardsAfter'] and
            read(c['priorCompileGuardsAfter'])['matches'] is True and graph['requested'] == b['requestedTasks'] and
            graph['matches'] and all(value is True for value in graph['matches'].values()) and
            all(not graph[key] for key in ('unexpected', 'forbidden', 'badExecs', 'missingRequired')),
            'The original failed compile must be closed with matching guards and an accepted graph')
    log = Path(verify_helper(c['priorCompileLog'])).read_text(errors='replace')
    require(not any(line.startswith('> Task ') for line in log.splitlines()), 'Prior task bodies were reached')


def retained_phase_files(c):
    return dict(original=prior_phase_files(c),
                latest=prior_phase_files(c['latestAttempt']) if c.get('latestAttempt') else None)


def continuation_materialization(b, ui, phase):
    c = b['compileContinuation']
    require(c['state'] == 'VERIFIED_STAGE_AFTER_PRETASK_AUDIT_FAILURE', 'Unqualified continuation state')
    old = read(c['originalBindings'])
    normalized = copy.deepcopy(b)
    normalized.pop('compileContinuation')
    normalized['buildPhase'] = old['buildPhase']
    for key in ('ALLDOC_NATIVE_UI_TRACE_DIR', 'TMPDIR', 'JAVA_TOOL_OPTIONS'):
        normalized['command']['environment'][key] = old['command']['environment'][key]
    require(normalized == old, 'Source/config/output bindings differ beyond the admitted phase-only bridge')
    require(c['priorPhase'] == old['buildPhase'] and phase != Path(c['priorPhase']) and
            phase.parent == Path(c['priorPhase']).parent and phase.parent.resolve(strict=True) == phase.parent and
            not os.path.lexists(phase), 'Only an absent new sibling compile phase may be created')
    original = read(c['originalMaterializationResult'])
    released = read(c['originalMaterializationRelease'])
    require(c['originalMaterializationResult']['path'] == str(Path(b['materializePhase']) / 'RESULT.json') and
            c['originalMaterializationRelease']['path'] == str(Path(b['materializePhase']) / 'LOCK-RELEASED.json') and
            original['status'] == 'PRIMARY_R7_APP_STAGE_MATERIALIZED' and original['inputCount'] == 1492 and
            original['oldSourcePreserved'] is True and released['released'] is True and
            original['bindings'] == c['originalBindingsReported'] and
            c['originalBindingsReported']['path'] == str(HERE / 'BINDINGS.json') and
            all(c['originalBindingsReported'][key] == c['originalBindings'][key] for key in ('bytes', 'sha256')),
            'Materialization must bind the archived original BINDINGS, not the changed live path')
    source = read(c['originalSourceManifest'])
    council = read(c['originalSourceCouncil'])
    require(source['bundle']['BINDINGS.json'] == c['originalBindingsReported'] and
            council['decision'] == 'ACCEPT' and council['scope'] == old['scope'] and
            council['sourceManifest']['path'] == str(HERE / 'SOURCE-PINS.json') and
            all(council['sourceManifest'][key] == c['originalSourceManifest'][key] for key in ('bytes', 'sha256')) and
            council['sha256']['SOURCE-PINS.json'] == c['originalSourceManifest']['sha256'] and
            council['sha256']['BINDINGS.json'] == c['originalBindings']['sha256'] and
            all(original['council'][key] == c['originalSourceCouncil'][key] for key in ('bytes', 'sha256')),
            'Original source/council/materialization associations differ')
    scoped = read(c['scopedInputs'])
    require(original['scopedInputs'] == c['scopedInputs'] == pin(Path(b['stage']) / 'SCOPED-INPUTS.json') and
            len(scoped['files']) == 1492 and scoped['projectCommit'] == b['projectCommit'] and
            scoped['projectTree'] == b['projectTree'] and original['actualUiSourceReceipt'] == ui and
            original['native4'] == b['native4'] and
            all(original[key] == b[key] for key in ('stage', 'appOutput', 'uiOutput', 'uiSource')) and
            original['guardsAfter'] == c['originalMaterializationGuardsAfter'] and
            read(c['originalMaterializationGuardsAfter'])['matches'] is True, 'Retained stage authority/closure differs')
    closed_failed_attempt(c, b)
    latest = c.get('latestAttempt')
    if latest:
        require(set(latest) == {'priorPhase', 'priorCompileResult', 'priorCompileTerminal', 'priorCompileRelease',
                               'priorCompileGraph', 'priorCompileGuardsAfter', 'priorCompileLog', 'priorPhaseFiles'},
                'Latest closed-attempt catalog differs')
        require(Path(latest['priorPhase']).parent == phase.parent and latest['priorPhase'] != c['priorPhase'] and
                Path(latest['priorPhase']) != phase, 'Latest failed attempt must remain a distinct sibling phase')
        closed_failed_attempt(latest, b)
    roots = c['expectedOutputTrees']
    require(len(roots) == 2 and {row['path'] for row in roots} == {b['appOutput'], b['uiOutput']}, 'Output-root bridge differs')
    for row in roots:
        directory = Path(row['path'])
        require(row['type'] == 'directory' and row['entries'] == 0 and directory.is_dir() and
                directory.resolve(strict=True) == directory and not list(directory.iterdir()) and
                directory.stat().st_dev == row['device'] and directory.stat().st_ino == row['inode'],
                'Retained empty output root identity differs; no clearing or replacement is allowed')
    return c['originalMaterializationResult'], retained_phase_files(c)


def main(args):
    b, council = approved(args)
    phase = Path(b['buildPhase'])
    result = dict(status='FAILED_NO_AUTOMATIC_RETRY', scope='COMPILE_ONLY_UI_APP_KOTLIN_JAVA_JAR',
                  apkProduced=False, testsExecuted=False, signingExecuted=False, runtimeVerified=False)
    before = before_stage = proof = ui = materialized = before_prior = None
    owned = False
    with Path(b['lock']).open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            resource = resource_admission(args, b, 'compile-ui-app', phase)
            ui = ui_receipt(args, b)
            continuation = b.get('compileContinuation')
            if continuation:
                materialized, before_prior = continuation_materialization(b, ui, phase)
                before = snapshot(b); before_stage = staged_inputs(b)
                require(len(before_stage) == 1492, 'The retained full 1492-input stage must verify before phase creation')
            else:
                require(phase.is_dir() and phase.resolve(strict=True) == phase and
                        {path.name for path in phase.iterdir()} == {'jvm-tmp'}, 'Compile phase already attempted or differs')
                require((phase / 'jvm-tmp').is_dir() and (phase / 'jvm-tmp').resolve(strict=True) == phase / 'jvm-tmp',
                        'Compile temporary directory is not owned/physical')
                for key in ('appOutput', 'uiOutput'):
                    directory = Path(b[key])
                    require(directory.is_dir() and directory.resolve(strict=True) == directory and not list(directory.iterdir()),
                            'Fresh independent compile output must be empty: ' + key)
                materialized = pin(Path(b['materializePhase']) / 'RESULT.json')
                prior = read(materialized)
                released = read(pin(Path(b['materializePhase']) / 'LOCK-RELEASED.json'))
                require(prior['status'] == 'PRIMARY_R7_APP_STAGE_MATERIALIZED' and released['released'] is True and
                        prior['bindings'] == pin(HERE / 'BINDINGS.json') and prior['actualUiSourceReceipt'] == ui and
                        prior['native4'] == b['native4'] and prior['scopedInputs'] == pin(Path(b['stage']) / 'SCOPED-INPUTS.json'),
                        'Closed matching own materialization is required; driver never creates a stage')
            processes = compiler_processes()
            require(not processes['observed'], 'An observed Gradle/compiler JVM is already active')
            if continuation:
                phase.mkdir()
            owned = True
            if continuation:
                (phase / 'jvm-tmp').mkdir()
            emit(phase, 'LOCK.json', dict(pid=os.getpid(), acquired=True, mode='LOCK_EX|LOCK_NB', council=council,
                resourceAdmission=resource, actualUiSourceReceipt=ui, processObservation=processes,
                retainedMaterializationBridge=continuation))
            if before is None:
                before = snapshot(b); before_stage = staged_inputs(b)
            emit(phase, 'GUARDS-BEFORE.json', dict(guards=before, stagedInputs=before_stage, priorPhaseFiles=before_prior))
            compiled, proof = compile_once(b, phase, council, resource, ui, materialized, lock.fileno())
            result.update(compiled)
        except BaseException as error:
            result['firstFailure'] = type(error).__name__ + ': ' + str(error)
        finally:
            try:
                if before is not None and owned:
                    try:
                        after = snapshot(b); after_stage = staged_inputs(b)
                        after_prior = retained_phase_files(continuation) if continuation else None
                        matches = after == before and after_stage == before_stage and after_prior == before_prior
                        result['guardsAfter'] = emit(phase, 'GUARDS-AFTER.json',
                            dict(guards=after, stagedInputs=after_stage, priorPhaseFiles=after_prior, matches=matches))
                        if not matches:
                            result['status'] = 'GUARD_CLOSURE_FAILURE'
                            result['guardError'] = 'Protected or staged inputs changed'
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
                            terminal = pin(terminal_path)
                            result['terminal'] = terminal
                            result['exitCode'] = read(terminal)['exitCode']
                        except BaseException as error:
                            result.update(status='TERMINAL_READBACK_FAILURE',
                                terminalReadbackError=type(error).__name__ + ': ' + str(error))
                    try:
                        emit(phase, 'RESULT.json', result)
                    except BaseException as error:
                        result.update(status='RESULT_WRITE_FAILURE', resultWriteError=type(error).__name__ + ': ' + str(error))
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                if owned:
                    try:
                        emit(phase, 'LOCK-RELEASED.json', dict(pid=os.getpid(), released=True,
                            result=pin(phase / 'RESULT.json') if (phase / 'RESULT.json').is_file() else None))
                    except BaseException as error:
                        result.update(status='RELEASE_RECEIPT_WRITE_FAILURE', releaseReceiptError=type(error).__name__ + ': ' + str(error))
    print(json.dumps(dict(phase=str(phase), **result)))
    return 0 if result['status'] == 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK' else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    common_args(parser)
    raise SystemExit(main(parser.parse_args()))
