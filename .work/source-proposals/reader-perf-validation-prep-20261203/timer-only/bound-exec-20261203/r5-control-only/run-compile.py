#!/usr/bin/env python3
"""One Turing-owned control-only warm continuation; candidate is retained, never compiled. No APK or runtime task."""
import argparse
import fcntl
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
from guard_roles import HERE, approved, custody_snapshot, emit, pin, read, require, verify, verify_ui
from inspect_classes import inventory, verify_pair


def active_gradle():
    found = []
    for proc in Path('/proc').iterdir():
        if not proc.name.isdigit(): continue
        try: args = (proc / 'cmdline').read_bytes().decode(errors='replace').split('\0')
        except (FileNotFoundError, PermissionError, ProcessLookupError): continue
        if args and Path(args[0]).name == 'java' and any(s in a for a in args for s in
                ('org.gradle.', 'GradleDaemon', 'KotlinCompileDaemon', 'kotlin.daemon')):
            found.append(dict(pid=int(proc.name), argv=args))
    return found


def tree(directory):
    directory = Path(directory)
    require(directory.is_dir() and directory.resolve() == directory, 'Immutable class tree differs')
    rows = []
    for path in sorted(directory.rglob('*')):
        require(not path.is_symlink(), 'Unexpected immutable tree alias')
        if path.is_file():
            info = path.stat()
            rows.append(dict(relative=str(path.relative_to(directory)), **pin(path), inode=info.st_ino,
                             device=info.st_dev, mode=stat.S_IMODE(info.st_mode), mtimeNs=info.st_mtime_ns))
    return rows


def snapshot(b):
    base = read(b['baseSource'])
    stage = Path(b['baseStage'])
    source = []
    for row in base['files']:
        actual = pin(stage / row['relativePath'])
        require(all(actual[k] == row['expected'][k] for k in ('bytes', 'sha256')), 'Immutable f8 source differs')
        info = Path(actual['path']).stat()
        source.append(dict(actual, inode=info.st_ino, device=info.st_dev,
                           mode=stat.S_IMODE(info.st_mode), mtimeNs=info.st_mtime_ns))
    native = [verify(dict(row, path=str(Path('/workspace/alldoc') / row['path']))) for row in b['native4']]
    return dict(custody=custody_snapshot(b), canonical=[verify(r) for r in b['canonicalGuards']],
                heldNative=[verify(r) for r in b['heldNative3']], native4=native, oldSource=source,
                oldAppClasses=tree(b['oldAppClassDirectory']), oldAppJar=verify(b['oldAppCompileJar']),
                oldAppRJar=verify(b['oldAppRJar']), ui=verify_ui(b),
                focused=[verify(r) for r in b['focusedSources']], retained=retained_candidate(b))


def retained_candidate(b):
    state = read(b['continuation'])
    passed = read(state['candidatePass'])
    require(passed['status'] == 'TIMER_ARM_KOTLIN_COMPILED' and passed['exitCode'] == 0,
            'Retained candidate was not compiled successfully')
    require(read(passed['terminal'])['exitCode'] == 0, 'Candidate terminal differs')
    rows = [verify(row) for key in ('appClasses','testClasses') for row in read(passed[key])]
    return dict(result=verify(state['candidatePass']), classes=rows,
                phaseHistory=[verify(r) for r in state['controlPhaseHistory']],
                parentResult=verify(state['parentRunResult']), parentRelease=verify(state['parentRelease']))


def prepare(b, name, acceptance):
    require(name == b['continuationOnly'] == 'control', 'Only control may continue')
    state = read(b['continuation'])
    for row in read(state['parentSource'])['bundle'].values(): verify(row)
    verify(state['parentBindings']); retained_candidate(b)
    source = read(state['controlSource']); verify(state['controlMaterialization'])
    arm = b['arms']['control']
    require(source['stagingRoot'] == arm['stage'] and source['run'] == state['previousPhase'] and
            source['bindings']['sha256'] == state['parentBindings']['sha256'], 'Warm source authority differs')
    for row in source['files']:
        actual = pin(Path(arm['stage']) / row['relativePath'])
        require(all(actual[k] == row['expected'][k] for k in ('bytes','sha256')), 'Warm source bytes differ')
    current = tree(arm['appClasses'])
    expected = read(state['controlAppClasses'])
    require([{k:r[k] for k in ('path','bytes','sha256','relative')} for r in current] == expected,
            'Retained control APP outputs differ')
    verify(state['controlAppAudit']); verify(state['failedPartialJar'])
    require(not any(Path(arm['testClasses']).rglob('*.class')), 'Prior control TEST output unexpectedly exists')
    phase = Path(arm['phase']); phase.mkdir(parents=True, exist_ok=False)
    (phase/'jvm-tmp').mkdir()
    return dict(source=state['controlSource'], materialization=state['controlMaterialization'],
                continuation=b['continuation'], arm=name, acceptance=acceptance)


def run_arm(b, name, acceptance, lock_fd):
    prepared = prepare(b, name, acceptance)
    arm = b['arms'][name]
    phase, stage = Path(arm['phase']), Path(arm['stage'])
    command = read(b['commands'][name])
    require(command['cwd'] == str(stage) and command['requestedTasks'] == arm['tasks'], 'Arm command differs')
    before = snapshot(b)
    emit(phase, 'GUARDS-BEFORE.json', before)
    result = dict(status='PRECOMPILER_FAILURE', arm=name, testJava='ANALYSIS_INPUTS_ONLY_NOT_COMPILED',
                  apkAssembled=False, testsExecuted=False, materialization=prepared)
    failure = None
    try:
        require(not active_gradle(), 'Another compiler/Gradle JVM is active')
        start = time.monotonic()
        env = dict(command['environment'], ALLDOC_TIMER_ARM=name,
                   ALLDOC_TIMER_BINDINGS_SHA256=pin(HERE/'BINDINGS.json')['sha256'])
        emit(phase, 'START.json', dict(argv=command['argv'], environment=env, cwd=command['cwd'],
             command=b['commands'][name], acceptance=acceptance,
             capacity=dict(rootFree=shutil.disk_usage('/workspace/alldoc').free,
                           ramFree=shutil.disk_usage(stage).free,
                           memoryCurrent=Path('/sys/fs/cgroup/memory.current').read_text().strip())))
        telemetry = runpy.run_path(verify(b['telemetryHelper'])['path'])['ResourceTelemetry']
        with (phase / 'command.log').open('xb') as log, telemetry(stage, phase) as resources:
            with subprocess.Popen(command['argv'], cwd=stage, env=env, stdout=log, stderr=subprocess.STDOUT,
                                  start_new_session=True, pass_fds=(lock_fd,)) as child:
                def forward(signum, _frame):
                    if child.poll() is None:
                        try: os.killpg(child.pid, signum)
                        except ProcessLookupError: pass
                handlers = {s: signal.signal(s, forward) for s in (signal.SIGINT, signal.SIGTERM)}
                try:
                    process = dict(pid=child.pid, session=os.getsid(child.pid), parentPid=os.getpid())
                    emit(phase, 'PROCESS.json', process)
                    code = resources.wait(child)
                    result.update(status='GRADLE_FAILURE' if code else 'POSTCOMPILER_PROOF_FAILURE', exitCode=code)
                    result['terminal'] = emit(phase, 'ACTUAL-TERMINAL.json', dict(process, exitCode=code,
                                                   seconds=time.monotonic()-start))
                    resources.finish(child.pid, code)
                finally:
                    for s, previous in handlers.items(): signal.signal(s, previous)
        require(code == 0 and not active_gradle(), 'Compiler failed or JVM remains active; first failure retained')
        graph = read(pin(phase / 'TASK-GRAPH.json'))
        require(graph['allowed'] and graph['requested'] == arm['tasks'], 'Compiler graph differs')
        log = (phase / 'command.log').read_text(errors='replace').splitlines()
        outcomes = {task: [line for line in log if line.split()[:3] == ['>', 'Task', task]]
                    for task in arm['tasks'] + [':native-ui:compileDebugKotlin',
                        ':app:compileDebugAndroidTestJavaWithJavac', ':app:compileDebugJavaWithJavac',
                        ':app:bundleDebugClassesToCompileJar']}
        app_task, test_task = arm['tasks']
        app_reused = outcomes[app_task] == ['> Task '+app_task+' UP-TO-DATE']
        require(app_reused or outcomes[app_task] == ['> Task '+app_task], 'Control APP must execute or be UP-TO-DATE')
        require(outcomes[test_task] == ['> Task '+test_task], 'Actual control TEST Kotlin execution required')
        require(outcomes[':app:bundleDebugClassesToCompileJar'] == ['> Task :app:bundleDebugClassesToCompileJar'],
                'Failed partial APP jar requires actual normal bundle execution')
        state = read(b['continuation'])
        if app_reused:
            current = tree(arm['appClasses'])
            require([{k:r[k] for k in ('path','bytes','sha256','relative')} for r in current] == read(state['controlAppClasses']),
                    'UP-TO-DATE APP bytes differ from retained compiler output')
        require(outcomes[':native-ui:compileDebugKotlin'] == ['> Task :native-ui:compileDebugKotlin SKIPPED'],
                'UI must be verified SKIPPED, not recompiled')
        require(not outcomes[':app:compileDebugAndroidTestJavaWithJavac'], 'TEST javac executed outside scope')
        reuse = read(pin(phase / 'NATIVE-UI-REUSE.json'))
        require(reuse['allowed'] and reuse['producer'] == b['uiProducer'], 'UI reuse differs')
        app_audit = state['controlAppAudit'] if app_reused else pin(phase / 'APP-KOTLIN-INPUTS.json')
        app = read(app_audit)
        test = read(pin(phase / 'TEST-KOTLIN-INPUTS.json'))
        focused = read(pin(phase / 'FOCUSED-KOTLIN-SOURCES.json'))
        require(app['destination'] == arm['appClasses'] and test['destination'] == arm['testClasses'],
                'Compiler output inventory belongs to a different arm')
        require(app['arm'] == test['arm'] == name and test['bindingsSha256'] == pin(HERE/'BINDINGS.json')['sha256'] and
                app['bindingsSha256'] == (state['parentBindings']['sha256'] if app_reused else pin(HERE/'BINDINGS.json')['sha256']),
                'Compiler audit arm differs')
        require(focused['appCompileJar'] and focused['appCompileJar']['path'] == test['expectedAppCompileJar'],
                'TEST was not compiled against this arm APP jar')
        verify(focused['appCompileJar'])
        require(focused['appCompileJar']['sha256'] != state['failedPartialJar']['sha256'],
                'Failed partial jar was not replaced by a completed producer')
        require(all(Path(r['path']).is_file() for r in test['sources']), 'TEST input disappeared')
        java_output = Path(arm['appOutput']) / 'intermediates/javac/debugAndroidTest/compileDebugAndroidTestJavaWithJavac/classes'
        require(not any(java_output.rglob('*.class')), 'TEST Java classes exist in fresh Kotlin-only arm')
        app_classes, test_classes = inventory(app['destination']), inventory(test['destination'])
        result.update(status='TIMER_CONTROL_TEST_KOTLIN_COMPILED_APP_RUN_OR_REUSED', taskLines=outcomes,
                      appAudit=app_audit, appAuditReuse=app_reused, testAudit=pin(phase/'TEST-KOTLIN-INPUTS.json'),
                      focusedAudit=pin(phase/'FOCUSED-KOTLIN-SOURCES.json'), graph=pin(phase/'TASK-GRAPH.json'),
                      uiReuse=pin(phase/'NATIVE-UI-REUSE.json'),
                      appClasses=emit(phase,'APP-CLASS-INVENTORY.json',[
                          {k:r[k] for k in ('path','bytes','sha256','name')} for r in app_classes.values()]),
                      testClasses=emit(phase,'TEST-CLASS-INVENTORY.json',[
                          {k:r[k] for k in ('path','bytes','sha256','name')} for r in test_classes.values()]))
    except BaseException as error:
        result['error'] = type(error).__name__ + ': ' + str(error)
        failure = error
    finally:
        try:
            after = snapshot(b)
            result['guardsAfter'] = emit(phase,'GUARDS-AFTER.json',dict(after, matches=after == before))
            if after != before: result['status'] = 'IMMUTABLE_GUARD_CLOSURE_FAILURE'
        except BaseException as guard_error:
            result.update(status='IMMUTABLE_GUARD_CLOSURE_FAILURE',
                          guardError=type(guard_error).__name__+': '+str(guard_error))
            if failure is None: failure = guard_error
        emit(phase,'RESULT.json',result)
    if failure is not None: raise failure
    require(result['status'] == 'TIMER_CONTROL_TEST_KOTLIN_COMPILED_APP_RUN_OR_REUSED', 'Arm closure failed')
    return result


def main(args):
    b = approved(args.acceptance.resolve(strict=True), args.acceptance_sha256)
    with Path(b['lock']).open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        require(not active_gradle(), 'Compiler slot is not empty')
        require(not (HERE/'RUN-RESULT.json').exists() and not (HERE/'RUN-LOCK.json').exists(), 'Invocation already attempted')
        acceptance = pin(args.acceptance.resolve(strict=True))
        emit(HERE,'RUN-LOCK.json',dict(pid=os.getpid(), acquired=True, acceptance=acceptance))
        result = dict(status='FAILED_NO_AUTOMATIC_RETRY', arms={}, runtime=False, apk=False, testJavaCompiled=False)
        whole_before = None
        try:
            whole_before = snapshot(b)
            result['guardsBefore'] = emit(HERE,'RUN-GUARDS-BEFORE.json',whole_before)
            result['arms']['control'] = run_arm(b,'control',acceptance,lock.fileno())
            prior_candidate = read(read(b['continuation'])['candidatePass'])
            result['arms']['candidate'] = dict(prior_candidate, continuationRole='RETAINED_R4_PASS_NOT_REEXECUTED')
            audits = {name: read(value['appAudit']) for name,value in result['arms'].items()}
            tests = {name: read(value['testAudit']) for name,value in result['arms'].items()}
            reports = {name: verify_pair(audits['candidate']['destination'], audits['control']['destination'],
                        tests[name]['destination'], b['testMethods']) for name in ['candidate','control']}
            result['abi'] = emit(HERE,'CLASS-DATA-ABI.json',reports)
            result['status'] = 'TIMER_CONTROL_CONTINUATION_KOTLIN_AND_CLASS_DATA_VERIFIED_NOT_RUNTIME'
        except BaseException as error:
            result['firstFailure'] = type(error).__name__ + ': ' + str(error)
        finally:
            try:
                if whole_before is not None:
                    try:
                        whole_after = snapshot(b)
                        result['guardsAfter'] = emit(HERE,'RUN-GUARDS-AFTER.json',
                            dict(whole_after,matches=whole_after == whole_before))
                        if whole_after != whole_before: result['status'] = 'IMMUTABLE_JOB_GUARD_FAILURE'
                    except BaseException as guard_error:
                        result.update(status='IMMUTABLE_JOB_GUARD_FAILURE',
                            guardError=type(guard_error).__name__+': '+str(guard_error))
                receipt = emit(HERE,'RUN-RESULT.json',result)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                emit(HERE,'RUN-LOCK-RELEASED.json',dict(pid=os.getpid(),released=True,
                    result=pin(HERE/'RUN-RESULT.json') if (HERE/'RUN-RESULT.json').is_file() else None))
        return 0 if result['status'] == 'TIMER_CONTROL_CONTINUATION_KOTLIN_AND_CLASS_DATA_VERIFIED_NOT_RUNTIME' else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--acceptance',type=Path,required=True)
    parser.add_argument('--acceptance-sha256',required=True)
    sys.exit(main(parser.parse_args()))
