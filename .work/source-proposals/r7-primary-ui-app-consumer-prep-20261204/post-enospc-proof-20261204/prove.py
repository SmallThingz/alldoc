#!/usr/bin/env python3
"""One admitted read-only data proof; never starts Gradle/JVM/SDK or rewrites its phase."""
import sys
sys.dont_write_bytecode = True
import argparse
import fcntl
import hashlib
import importlib
import json
import os
from pathlib import Path
import runpy
import shutil
import stat
import time

HERE = Path(__file__).resolve().parent
SCOPE = 'primary-r7-post-enospc-data-proof'


def require(value, message):
    if not value:
        raise RuntimeError(message)


def pin(path):
    path = Path(path)
    require(path.resolve(strict=True) == path and path.is_file(), 'Physical regular input required: '+str(path))
    with path.open('rb') as stream:
        first = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        last = os.fstat(stream.fileno())
    named = path.stat()
    fields = ('st_dev', 'st_ino', 'st_size', 'st_mode', 'st_mtime_ns', 'st_ctime_ns')
    require(stat.S_ISREG(first.st_mode) and all(getattr(first,k) == getattr(last,k) == getattr(named,k) for k in fields),
            'Input changed while hashing: '+str(path))
    return dict(path=str(path), bytes=first.st_size, sha256=digest)


def verify(row):
    require(pin(row['path']) == {k:row[k] for k in ('path','bytes','sha256')}, 'Pin differs: '+row['path'])
    return row


def read(row):
    verify(row)
    return json.loads(Path(row['path']).read_text())


def emit(directory, name, value):
    path = directory/name
    with path.open('x') as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write('\n'); stream.flush(); os.fsync(stream.fileno())
    descriptor = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
    try: os.fsync(descriptor)
    finally: os.close(descriptor)
    return pin(path)


def summary(value):
    return dict(items=len(value), canonicalSha256=hashlib.sha256(
        json.dumps(value, sort_keys=True, separators=(',', ':')).encode()).hexdigest())


def approved(args):
    acceptance = pin(args.acceptance.resolve(strict=True))
    require(acceptance['sha256'] == args.acceptance_sha256, 'Child council SHA differs')
    council = read(acceptance)
    source = json.loads((HERE/'SOURCE-PINS.json').read_text())
    expected = {name:verify(row)['sha256'] for name,row in source['bundle'].items()}
    expected['SOURCE-PINS.json'] = pin(HERE/'SOURCE-PINS.json')['sha256']
    require(council['decision'] == 'ACCEPT' and council['scope'] == SCOPE and council['sha256'] == expected,
            'Exact child source council required')
    return json.loads((HERE/'BINDINGS.json').read_text()), acceptance, expected


def phase_files(c):
    phase = Path(c['phase'])
    require(phase.resolve(strict=True) == phase, 'Original phase alias refused')
    paths = [p for p in sorted(phase.rglob('*')) if p.is_file()]
    require(not any(p.is_symlink() for p in phase.rglob('*')) and
            {str(p) for p in paths} == {r['path'] for r in c['phaseFiles']}, 'Original21 membership differs')
    return [verify(r) for r in c['phaseFiles']]


def resource(args, c):
    row = pin(args.resource_admission.resolve(strict=True))
    require(row['sha256'] == args.resource_admission_sha256, 'Data resource SHA differs')
    data = read(row)
    require(data['executionAdmission'] is True and data['scope'] == SCOPE and
            data['mode'] == 'read-only-output-proof' and data['phase'] == c['resultDirectory'] and
            data['bindingsSha256'] == pin(HERE/'BINDINGS.json')['sha256'], 'Wrong fresh data-only admission')
    require(set(data['additionalBytesRequired']) == {'/workspace/alldoc','/dev/shm'} and
            type(data['additionalBytesRequired']['/dev/shm']) is int and
            data['additionalBytesRequired']['/dev/shm'] == 0, 'No SHM allocation is permitted')
    for directory, amount in data['additionalBytesRequired'].items():
        require(type(amount) is int and amount >= 0 and shutil.disk_usage(directory).free >= amount,
                'Fresh accepted data write budget unavailable: '+directory)
    return row


def parent_helpers(c):
    parent = Path(c['parentRoot'])
    source = read(c['parentSource']); council = read(c['parentCouncil'])
    expected = {name:verify(row)['sha256'] for name,row in source['bundle'].items()}
    expected['SOURCE-PINS.json'] = c['parentSource']['sha256']
    require(council['decision'] == 'ACCEPT' and council['scope'] == 'primary-r7-ui-one-app-source' and
            council['sha256'] == expected and source['bundle']['BINDINGS.json'] == c['parentBindings'],
            'Frozen parent200632/e59d source association differs')
    # Import the already accepted sources only after their exact hashes qualify.
    sys.path.insert(0, str(parent))
    guard = importlib.import_module('input_guard')
    require(Path(guard.__file__).resolve(strict=True) == parent/'input_guard.py', 'Wrong input guard module')
    output = runpy.run_path(str(parent/'output-proof.py'))
    runner = runpy.run_path(str(parent/'run-compile.py'))
    return guard, output, runner


def actual_execution(c, b):
    phase = Path(c['phase']); terminal = read(c['terminal']); tool = read(c['toolReceipt'])
    require(terminal['exitCode'] == 1 and tool['actualChildTerminal'] == terminal and
            tool['actualTerminal'] == c['terminal'] and tool['sourceManifest'] == c['parentSource'] and
            tool['sourceCouncil'] == c['parentCouncil'], 'Actual failed execution attribution differs')
    start = json.loads((phase/'START.json').read_text())
    require(start['bindings'] == c['parentBindings'] and start['council'] == c['parentCouncil'] and
            start['argv'] == b['command']['argv'] and start['environment'] == b['command']['environment'],
            'Actual child ran another source/command')
    retained = b['compileContinuation']
    materialized = read(retained['originalMaterializationResult'])
    require(start['materialization'] == retained['originalMaterializationResult'] and
            materialized['status'] == 'PRIMARY_R7_APP_STAGE_MATERIALIZED' and materialized['inputCount'] == 1492 and
            materialized['scopedInputs'] == retained['scopedInputs'] == pin(Path(b['stage'])/'SCOPED-INPUTS.json') and
            materialized['bindings'] == retained['originalBindingsReported'] and
            materialized['native4'] == b['native4'] and materialized['actualUiSourceReceipt'] == b['actualUiSourceReceipt'] and
            all(materialized[key] == b[key] for key in ('stage','appOutput','uiOutput','uiSource')),
            'Actual Mat03/scoped/native/source association differs')
    graph = json.loads((phase/'TASK-GRAPH.json').read_text())
    require(graph['requested'] == b['requestedTasks'] and graph['matches'] and
            all(v is True for v in graph['matches'].values()) and
            all(not graph[k] for k in ('unexpected','forbidden','badExecs','missingRequired')), 'Original graph differs')
    lines = (phase/'command.log').read_text(errors='replace').splitlines()
    required = b['requestedTasks'] + [':native-ui:compileDebugKotlin', ':native-ui:generateDebugRFile',
                                     ':native-ui:bundleLibCompileToJarDebug']
    outcomes = {task:[line for line in lines if line.split()[:3] == ['>','Task',task]] for task in required}
    require(all(outcomes[task] == ['> Task '+task] for task in required), 'Six actual producers not completed')
    task_lines = [line for line in lines if line.startswith('> Task ')]
    task_ids = [line.split()[2] for line in task_lines]
    bare = [line.split()[2] for line in task_lines if len(line.split()) == 3]
    require(task_lines == c['expectedTaskLines'] and
            len(task_ids) == len(set(task_ids)) == len(graph['tasks']) and
            set(task_ids) == {r['path'] for r in graph['tasks']} and
            len(bare) == len(set(bare)) == c['expectedBareTaskCount'] and
            c['expectedActionableSummary'] in lines and
            any('No space left on device' in line for line in lines) and
            any('problems-report3822085068731452302.html' in line for line in lines) and
            not any('BUILD SUCCESSFUL' in line for line in lines), 'Post-report ENOSPC facts differ')
    for row in c['observedJars']: verify(row)
    return dict(actualTerminal=c['terminal'], gradleExitCode=1, gradlePassed=False,
                bareTaskLines=len(bare), allTaskLines=len(task_lines), actionableSummary=c['expectedActionableSummary'],
                requiredTaskLines=outcomes,
                originalClosure=c['originalClosure'], originalPartials=c['originalPartialRecords'])


def state(c, b, guard, output, runner):
    return dict(parentGuards=guard.snapshot(b), stagedInputs=guard.staged_inputs(b),
                priorPhaseFiles=runner['retained_phase_files'](b['compileContinuation']),
                originalPhaseFiles=phase_files(c), rootReport=verify(c['rootReport']),
                outputTrees={key:summary(output['tree'](Path(b[key]))) for key in ('appOutput','uiOutput')},
                observedJars=[verify(row) for row in c['observedJars']],
                attribution=[verify(c['toolReceipt']), verify(c['jarReadback'])],
                childSource=pin(HERE/'SOURCE-PINS.json'),
                childBundle={name:verify(row) for name,row in json.loads((HERE/'SOURCE-PINS.json').read_text())['bundle'].items()})


def main(args):
    c, council, own_hashes = approved(args)
    directory = Path(c['resultDirectory'])
    require(directory.parent.parent == HERE and directory.resolve(strict=False) == directory and
            not os.path.lexists(directory), 'Fresh owned Root result path required')
    result = dict(status='READ_ONLY_DATA_PROOF_FAILED', gradleExitCode=1, gradlePassed=False,
                  originalClosure=c['originalClosure'], sourceBuildPassed=False, sdkQualified=False,
                  apkQualified=False, nativeRebuilt=False, runtimeVerified=False)
    owned = False; before = None; proof = None; after_ok = False
    with Path(c['lock']).open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            admission = resource(args, c)
            guard, output, runner = parent_helpers(c)
            processes = runner['compiler_processes']()
            require(not processes['observed'], 'Observed compiler JVM remains; no takeover or wait')
            directory.parent.mkdir(mode=0o700, exist_ok=True)
            require(directory.parent.resolve(strict=True) == directory.parent, 'Result-parent alias refused')
            directory.mkdir(mode=0o700); owned = True
            emit(directory, 'LOCK.json', dict(pid=os.getpid(), acquired=True, freshDataWindow=True,
                originalReleaseStillUnknown=True, council=council, resourceAdmission=admission, processObservation=processes))
            b = read(c['parentBindings'])
            original = read(c['before'])
            before = state(c, b, guard, output, runner)
            equal_original = (before['parentGuards'] == original['guards'] and
                before['stagedInputs'] == original['stagedInputs'] and
                before['priorPhaseFiles'] == original['priorPhaseFiles'])
            emit(directory, 'FRESH-BEFORE-SUMMARY.json', dict(originalBefore=c['before'],
                matchesOriginalCompleteBefore=equal_original, staged=summary(before['stagedInputs']),
                allCurrentData=summary(before), originalPartialRecordsRemainUnknown=c['originalPartialRecords']))
            require(equal_original and len(before['stagedInputs']) == 1492, 'Fresh source/stage/prior state differs from original complete BEFORE')
            result['executionFacts'] = actual_execution(c, b)
            # The only adaptation: redirect this ONE known final data emission.
            qualify = output['qualify']; old_emit = qualify.__globals__['emit']; emitted = []
            def root_emit(phase, name, value):
                require(Path(phase) == Path(c['phase']) and name == 'OUTPUT-BYTE-PROOF.json' and not emitted,
                        'Unexpected maintained-proof emission')
                row = guard.emit(directory, name, value); emitted.append(row); return row
            qualify.__globals__['emit'] = root_emit
            try: proof = qualify(b, Path(c['phase']))
            finally: qualify.__globals__['emit'] = old_emit
            require(len(emitted) == 1 and proof['receipt'] == emitted[0], 'One full Root proof required')
            result['outputByteProof'] = proof['receipt']
            # No second copy of the large maps: provenance contains only their pins.
            result['classProvenance'] = emit(directory, 'CLASS-PROVENANCE.json', dict(
                outputByteProof=proof['receipt'], parentSource=c['parentSource'], parentCouncil=c['parentCouncil'],
                parentBindings=c['parentBindings'], originalPhase=c['phase'], actualTerminal=c['terminal'],
                actualUiCompileJar=proof['actualUiCompileJar'], actualUiModuleMetadata=proof['actualUiModuleMetadata'],
                actualAppCompileJar=proof['actualAppCompileJar'], gradleExitCode=1, gradlePassed=False,
                sdkQualified=False, apkQualified=False, nativeRebuilt=False, runtimeVerified=False,
                meaning='Existing class/JAR byte data only; maintained proof scope does not change the failed Gradle result'))
        except BaseException as error:
            result['firstFailure'] = type(error).__name__+': '+str(error)
        finally:
            try:
                if owned and before is not None:
                    try:
                        after = state(c, b, guard, output, runner)
                        after_processes = runner['compiler_processes']()
                        after_ok = after == before and not after_processes['observed']
                        result['freshGuardClosure'] = emit(directory, 'FRESH-AFTER.json', dict(
                            state=after, matchesFreshBefore=after_ok, processes=after_processes,
                            originalCompileClosureStillUnknown=True, noParentPhaseWrites=True))
                        require(after_ok, 'Read-only data window source/output/partial bookend differs')
                    except BaseException as error:
                        result['guardError'] = type(error).__name__+': '+str(error)
                if proof is not None and after_ok and 'firstFailure' not in result and 'guardError' not in result:
                    result['status'] = 'EXISTING_CLASS_DATA_VERIFIED_AFTER_GRADLE_EXIT_1_POST_REPORT_ENOSPC'
                if owned:
                    emit(directory, 'RESULT.json', result)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                if owned:
                    emit(directory, 'LOCK-RELEASED.json', dict(pid=os.getpid(), released=True,
                        scope='NEW_READ_ONLY_DATA_WINDOW_NOT_ORIGINAL_GRADLE_RELEASE', result=pin(directory/'RESULT.json')))
    print(json.dumps(dict(status=result['status'], resultDirectory=str(directory), gradleExitCode=1, gradlePassed=False)))
    return 0 if result['status'] == 'EXISTING_CLASS_DATA_VERIFIED_AFTER_GRADLE_EXIT_1_POST_REPORT_ENOSPC' else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--resource-admission', type=Path, required=True)
    parser.add_argument('--resource-admission-sha256', required=True)
    raise SystemExit(main(parser.parse_args()))
