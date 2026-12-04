#!/usr/bin/env python3
"""SOURCE_PREP_NOT_EXECUTED. Sole operator unsigned APP packaging from qualified recovered class data."""
import argparse
import fcntl
import hashlib
import json
import os
import re
from pathlib import Path
import runpy
import shutil
import signal
import subprocess
import sys
import time

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')

def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def pin(path):
    path = Path(path)
    require(path.is_file() and path.resolve(strict=True) == path, 'Expected physical file: ' + str(path))
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    after = path.stat()
    require((before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns) ==
            (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns), 'File changed while read')
    return dict(path=str(path), bytes=before.st_size, sha256=digest)


def verify(row):
    actual = pin(row['path'])
    require(actual == {key: row[key] for key in ('path', 'bytes', 'sha256')}, 'Exact pin differs: ' + row['path'])
    return actual


def read(row):
    path = Path(row['path'])
    require(path.is_file() and path.resolve(strict=True) == path, 'Expected physical JSON receipt')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read(4194305)
        after_fd = os.fstat(stream.fileno())
    after_name = path.stat()
    keys = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    require(all(getattr(before, key) == getattr(after_fd, key) == getattr(after_name, key) for key in keys),
            'JSON receipt changed while read')
    require(len(raw) <= 4194304 and len(raw) == row['bytes'] and
            hashlib.sha256(raw).hexdigest() == row['sha256'], 'Exact JSON byte buffer differs')
    return json.loads(raw)


def emit(phase, name, value):
    path = phase / name
    require(not path.exists(), 'Receipt already exists: ' + name)
    temporary = phase / ('.' + name + '.partial')
    with temporary.open('xb') as stream:
        stream.write((json.dumps(value, indent=2) + '\n').encode())
        stream.flush()
        os.fsync(stream.fileno())
    os.rename(temporary, path)
    return pin(path)


def tree(directory, expected=None):
    directory = Path(directory)
    require(directory.is_dir() and directory.resolve(strict=True) == directory, 'Expected physical owned subtree')
    actual = {}
    for child in sorted(directory.rglob('*')):
        require(not child.is_symlink(), 'Owned subtree alias refused')
        if child.is_file():
            row = pin(child)
            actual[child.relative_to(directory).as_posix()] = {k: row[k] for k in ('bytes', 'sha256')}
    if expected is not None:
        require(actual == expected, 'Qualified owned subtree bytes/membership differ: ' + str(directory))
    raw = json.dumps(actual, sort_keys=True, separators=(',', ':')).encode()
    return dict(path=str(directory), files=len(actual), canonicalSha256=hashlib.sha256(raw).hexdigest())


def active_jvms():
    found = []
    for process in Path('/proc').iterdir():
        if not process.name.isdigit():
            continue
        try:
            argv = (process / 'cmdline').read_bytes().decode(errors='replace').split('\0')
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        if argv and Path(argv[0]).name == 'java' and any(token in item for item in argv for token in
                ('org.gradle.', 'GradleDaemon', 'KotlinCompileDaemon', 'kotlin.daemon')):
            found.append(dict(pid=int(process.name), argv=argv))
    return found


def qualify(bindings):
    descriptor = read(bindings['recoveredClassData'])
    verify(bindings['recoveredHelper'])
    view = runpy.run_path(bindings['recoveredHelper']['path'])['recovered_view'](descriptor, read, require)
    output = view['outputs']
    rows = [verify(output[key]) for key in descriptor['outputRoleFields'][:6]]
    for row in bindings['native4'] + bindings['protectedProductPins'] + bindings['stageNativeInputPins']:
        rows.append(verify(row))
    scoped = read(bindings['scopedInputs'])
    stage_rows = [verify(row) for row in scoped['files']]
    for key in ('appInputs', 'uiInputs'):
        sources = read(descriptor['compilerEvidence'][key])
        for row in sources['kotlinSources'] + sources['javaSources']:
            require(Path(row['path']).resolve(strict=True) == Path(row['physicalPath']),
                    'Qualified logical/physical source identity differs')
            rows.append(verify(dict(path=row['physicalPath'], bytes=row['bytes'], sha256=row['sha256'])))
    canonical = read(bindings['canonicalCurrentAuthority'])
    for row in canonical['sourceCanonicalNow']:
        rows.append(verify(row))  # Separate current canonical0c guard, never an APP9aac producer claim.
    owned = [tree(output['appDestination'], output['appFiles']), tree(output['uiDestination'], output['uiFiles'])]
    java = read(descriptor['compilerEvidence']['appJavaOutputs'])
    owned.append(tree(java['physicalPath'], {row['relativePath']: {k: row[k] for k in ('bytes', 'sha256')}
                                           for row in java['files']}))
    for row in bindings['execution']['guardRecipes']:
        rows.append(verify(row))
    custody, final = read(bindings['cacheCustody']), read(bindings['cacheFinal'])
    require(custody['rootProofResultHistorical'] == descriptor['rootResult'] and
            final['historicalRootProofNotRewritten'] == descriptor['rootResult'], 'Historical cache transition differs')
    return dict(protectedPins=rows, ownedMainClassSubtrees=owned,
                scopedSources=dict(record=bindings['scopedInputs'], files=len(stage_rows),
                    canonicalSha256=hashlib.sha256(json.dumps(stage_rows, sort_keys=True).encode()).hexdigest()),
                watch=[pin(path) for path in bindings['watchPaths']],
                classDataVariant='RECOVERED_CLASSDATA', rootHistory=bindings['rootClassDataHistory'],
                canonicalGuard=bindings['canonicalCurrentAuthority'])


def argument_pin(path, digest):
    require(path is not None and digest is not None, 'Both actual path and SHA are required')
    return dict(path=str(path), bytes=path.stat().st_size, sha256=digest)


def ordinary_role(metadata_pin, package, variant):
    metadata = read(metadata_pin)
    require(metadata['applicationId'] == package and metadata['variantName'] == variant and
            len(metadata['elements']) == 1 and metadata['elements'][0]['filters'] == [],
            'One ordinary unfiltered AGP role required')
    filename = metadata['elements'][0]['outputFile']
    require(filename and Path(filename).name == filename and filename.endswith('.apk'), 'Single adjacent APK basename required')
    return pin(Path(metadata_pin['path']).parent / filename)


def test_cohort(args, bindings):
    values = (args.test_result, args.test_result_sha256, args.test_release, args.test_release_sha256,
              args.test_observed, args.test_observed_sha256)
    if not any(value is not None for value in values):
        return None
    require(all(value is not None for value in values), 'TEST cohort inputs are optional all-or-none actual pins')
    result_pin = argument_pin(args.test_result, args.test_result_sha256)
    release_pin = argument_pin(args.test_release, args.test_release_sha256)
    observed_pin = argument_pin(args.test_observed, args.test_observed_sha256)
    result, release, observed = read(result_pin), read(release_pin), read(observed_pin)
    require(result['status'] == 'TEST39_UNSIGNED_ASSEMBLED_APP_APK_UNBOUND' and result['exitCode'] == 0 and
            read(result['terminal'])['exitCode'] == 0 and release['released'] is True and release['result'] == result_pin and
            read(result['guardsAfter'])['matches'] is True, 'Actual successful closed TEST assembly required')
    require(result['observedConsumerBindings'] == observed_pin and observed['targetApp']['normalFriends'] and
            observed['targetApp']['normalFriendsObserved'] is True and
            observed['targetApp']['compileJar'] == bindings['targetApp']['compileJar'] and
            observed['recoveredClassData'] == bindings['recoveredClassData'], 'Observed same-cohort TEST binding differs')
    require(result['appCompileJar'] == bindings['targetApp']['compileJar'] and
            result['recoveredClassData'] == bindings['recoveredClassData'], 'TEST class-data cohort differs')
    source_pin = observed['sourcePins']
    selector_pin = observed['selectors']
    source, selectors = read(source_pin), read(selector_pin)
    require(source['selectors'] == selector_pin and selectors['selectors'] == bindings['stableSelectors'] and
            selectors['ownerCounts'] == bindings['stableOwnerCounts'] and
            source['expectedOwnedTestAnnotations'] == 39 and
            source['expectedOwnedTestAnnotationsByClass'] == bindings['stableOwnerCounts'],
            'Actual TEST manifest/selector relation or stable39 owners differ')
    for key in ('sourcePins', 'newSourceManifest', 'focusedSourceClosure'):
        if key in result:
            require(result[key] == source_pin, 'TEST result source pin differs: ' + key)
    if 'newSourceManifest' in observed:
        require(observed['newSourceManifest'] == source_pin, 'Observed TEST manifest alias differs')
    source_rows = source['kotlinSources'] + source['javaSources']
    require(source['sourceFileCount'] == len(source_rows) and
            source['sourceBytes'] == sum(row['bytes'] for row in source_rows) and
            len({row['path'] for row in source_rows}) == len(source_rows),
            'Actual TEST source count/bytes or membership differs')
    for row in source_rows + [source['manifest'], source['serviceRegistration']]:
        verify(row)
    checkpoint, source_tree = source['publication']['commit'], source['publication']['tree']
    require(all(isinstance(value, str) and re.fullmatch(r'[0-9a-f]{40}', value)
                for value in (checkpoint, source_tree)), 'Actual TEST source anchor missing')
    audits = result['sourceAudits']
    require(set(audits) == {'graph', 'kotlin', 'java', 'argumentsAfter'}, 'Exact four original TEST audit pins required')
    for key, row in audits.items():
        audit = read(row)
        if key != 'argumentsAfter':
            require(audit['sourcePins'] == source_pin and audit['expectedOwnedTestAnnotations'] == 39 and
                    audit['generatedTestBuildConfig'] == observed['execution']['generatedTestBuildConfig'],
                    'Actual TEST source/BuildConfig audit differs')
    verify(result['test'])
    # This MUST remain the original AGP directory, never frozen/test-output-metadata.json.
    metadata_pin = result['ordinaryTestMetadata']
    adjacent = ordinary_role(metadata_pin, 'app.smallthingz.alldoc.test', 'debugAndroidTest')
    require(all(adjacent[key] == result['test'][key] for key in ('bytes', 'sha256')), 'Original TEST AGP APK and frozen role differ')
    return dict(result=result_pin, release=release_pin, observed=observed_pin,
                test=result['test'], testMetadata=metadata_pin, sourceAudits=audits,
                sourceManifest=source_pin, selectorManifest=selector_pin,
                testSourceCheckpoint=checkpoint, testSourceTree=source_tree,
                sourceClosure=dict(files=len(source_rows), bytes=source['sourceBytes'],
                                   kotlinFiles=len(source['kotlinSources']), javaFiles=len(source['javaSources'])))


def admit_budget(args, bindings, phase):
    row = argument_pin(args.budget, args.budget_sha256)
    budget = read(row)
    require(budget['scope'] == 'APP_UNSIGNED_MERGE_D8_ONLY' and budget['phase'] == str(phase) and
            budget['alignSignCopyAuthorized'] is False and budget['cleanupAuthorized'] is False and
            0 < budget['validForSeconds'] <= 300 and 0 <= time.time() - budget['observedAtUnix'] <= budget['validForSeconds'],
            'Fresh operator-owned phase budget required')
    required = budget['requiredFreeBytes']
    require(all(type(required[key]) is int and required[key] > 0 for key in ('root', 'shm')),
            'Operator must supply positive capacity floors; no source adequacy guess')
    actual = dict(root=shutil.disk_usage('/workspace/alldoc').free, shm=shutil.disk_usage(phase).free)
    require(all(actual[key] >= required[key] for key in required), 'Fresh free capacity is below operator floor')
    require(Path('/sys/fs/cgroup/memory.max').read_text().strip() == str(budget['memoryMaxBytes']), 'Budget/cgroup identity differs')
    return dict(input=row, freshFreeBytes=actual, requiredFreeBytes=required,
                meaning='Observed floors only; no align/sign/copy or cleanup/native-retirement authority')


def run(args):
    bindings_pin = argument_pin(HERE / 'BINDINGS.json', args.bindings_sha256)
    command_pin = argument_pin(HERE / 'ORDINARY-COMMAND.json', args.command_sha256)
    bindings, command = read(bindings_pin), read(command_pin)
    acceptance_pin = argument_pin(args.acceptance, args.acceptance_sha256)
    acceptance = read(acceptance_pin)
    require(acceptance['decision'] == 'ACCEPT' and acceptance['scope'] == 'app9aac-unsigned-only' and
            acceptance['bindings'] == bindings_pin and acceptance['command'] == command_pin,
            'Exact APP packaging source council required')
    expected_code = {str(HERE / name) for name in ('run-app.py', 'app-unsigned.init.gradle', 'assemble-graph.init.gradle', 'GRAPH-CONTRACT.json')}
    require({row['path'] for row in acceptance['code']} == expected_code, 'Exact APP code set required')
    for row in acceptance['code']:
        verify(row)
    phase, checkout, app = Path(bindings['execution']['phase']), Path(bindings['execution']['checkout']), Path(bindings['appOutput'])
    require(command['bindings'] == bindings_pin and command['cwd'] == str(checkout) and
            command['argv'][-1:] == [':app:assembleDebug'], 'Ordinary APP command/binding differs')
    require(checkout.is_dir() and checkout.resolve(strict=True) == checkout and not phase.exists(), 'Existing real checkout/fresh phase required')
    result = dict(status='GUARD_REFUSAL', exitCode=1, gradleExitCode=None, app=None, test=None,
                  appMetadata=None, testMetadata=None, terminal=None,
                  testSourceCheckpoint=None, testSourceTree=None,
                  apkQualified=False, sdkQualified=False, runtimeVerified=False)
    result_pin = complete_pin = frozen_pin = release_pin = None
    before = cohort = child = None
    candidate = False
    phase_created = False
    closure_error = None
    with LOCK.open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            phase.mkdir(mode=0o700)
            phase_created = True
            emit(phase, 'LOCK.json', dict(pid=os.getpid(), mode='LOCK_EX|LOCK_NB', acquired=True,
                                        device=os.fstat(lock.fileno()).st_dev, inode=os.fstat(lock.fileno()).st_ino))
            require(not active_jvms(), 'Another Gradle/Kotlin JVM is active')
            resource = admit_budget(args, bindings, phase)
            before = qualify(bindings)
            before_pin = emit(phase, 'GUARDS-BEFORE.json', before)
            cohort = test_cohort(args, bindings)
            emit(phase, 'CLASSDATA-REUSE-BEFORE.json', dict(kind='RECOVERED_CLASSDATA',
                bindingSha256=bindings_pin['sha256'], recoveredClassData=bindings['recoveredClassData'],
                qualifiedCurrentProtectedBytes=True, guards=before_pin,
                taskPolicy='EXPLICIT_DISABLED_INTERSECTION_NOT_KGP_CACHE_HIT'))
            temporary = phase / 'jvm-tmp'
            temporary.mkdir(mode=0o700)
            require(command['environment']['TMPDIR'] == str(temporary) and
                    command['environment']['ALLDOC_APP_BINDINGS_SHA256'] == bindings_pin['sha256'], 'Phase/temp/environment differs')
            emit(phase, 'START.json', dict(argv=command['argv'], cwd=str(checkout), environment=command['environment'],
                 command=command_pin, acceptance=acceptance_pin, resourceAdmission=resource,
                 optionalTestCohort=cohort, copiedApks=False, alignSignCopy=False))
            verify(bindings['telemetry'])
            telemetry = runpy.run_path(bindings['telemetry']['path'])['ResourceTelemetry']
            started = time.monotonic()
            with (phase / 'command.log').open('xb') as log, telemetry(checkout, phase) as resources:
                with subprocess.Popen(command['argv'], cwd=checkout, env=command['environment'], stdout=log,
                        stderr=subprocess.STDOUT, start_new_session=True, pass_fds=(lock.fileno(),)) as child:
                    process = dict(pid=child.pid, session=os.getsid(child.pid), parentPid=os.getpid())
                    emit(phase, 'PROCESS.json', process)
                    def forward(signum, _frame):
                        if child.poll() is None:
                            os.killpg(child.pid, signum)
                    handlers = {sig: signal.signal(sig, forward) for sig in (signal.SIGINT, signal.SIGTERM)}
                    try:
                        code = resources.wait(child)
                        result['terminal'] = emit(phase, 'ACTUAL-TERMINAL.json', dict(process, exitCode=code, seconds=time.monotonic() - started))
                        result['gradleExitCode'] = code
                        resources.finish(child.pid, code)
                    finally:
                        for sig, handler in handlers.items():
                            signal.signal(sig, handler)
            require(code == 0, 'Ordinary APP Gradle command failed')
            graph = read(pin(phase / 'TASK-GRAPH.json'))
            require(graph['allowed'] is True and graph['requested'] == [':app:assembleDebug'], 'APP graph refused')
            lines = (phase / 'command.log').read_text(errors='replace').splitlines()
            present = {row['path'] for row in graph['tasks']}
            required = read(bindings['execution']['graphContract'])['requiredTasks']
            outcomes = {name: [line for line in lines if line.split()[:3] == ['>', 'Task', name]]
                        for name in required + bindings['reuseTasks']}
            require(all(outcomes[name] == ['> Task ' + name + ' SKIPPED'] for name in bindings['reuseTasks'] if name in present),
                    'Present qualified class producer must be explicitly disabled')
            require(all(not outcomes[name] for name in bindings['reuseTasks'] if name not in present), 'Absent producer has unexpected task line')
            ui_java = ':native-ui:compileDebugJavaWithJavac'
            if ui_java in present:
                require([line for line in lines if line.split()[:3] == ['>', 'Task', ui_java]] ==
                        ['> Task ' + ui_java + ' NO-SOURCE'], 'Unqualified UI Java compilation is forbidden')
            require(all(outcomes[name] and not any('SKIPPED' in line or 'FROM-CACHE' in line for line in outcomes[name])
                        for name in required), 'Required ordinary APP packaging action missing or bypassed')
            metadata_pin = pin(app / 'outputs/apk/debug/output-metadata.json')
            app_pin = ordinary_role(metadata_pin, 'app.smallthingz.alldoc', 'debug')
            descriptor = read(bindings['recoveredClassData'])
            evidence = {key: descriptor['compilerEvidence'][key] for key in ('appInputs', 'appOutputs', 'uiInputs', 'uiOutputs')}
            evidence.update(outputByteProof=descriptor['outputByteProof'], primaryProvenance=bindings['recoveredClassData'],
                            classDataVariant='RECOVERED_CLASSDATA')
            compiled = descriptor['compiledCohort']
            result.update(app=app_pin, appMetadata=metadata_pin, compilerEvidence=evidence,
                appSourceCheckpoint=compiled['appCommit'], appSourceTree=compiled['appTree'],
                focusedSourceClosure=cohort['sourceManifest'] if cohort else None,
                taskLines=outcomes, producerDisposition={name: ('EXPLICIT_DISABLED' if name in present else 'NOT_IN_GRAPH')
                                                       for name in bindings['reuseTasks']}, graph=pin(phase / 'TASK-GRAPH.json'),
                sourceAudits=cohort['sourceAudits'] if cohort else None,
                observedConsumerBindings=cohort['observed'] if cohort else None)
            if cohort:
                require(test_cohort(args, bindings) == cohort, 'Actual TEST closure changed during APP packaging')
                result.update(test=cohort['test'], testMetadata=cohort['testMetadata'], testAssembly=cohort['result'],
                              testRelease=cohort['release'], testSourceCheckpoint=cohort['testSourceCheckpoint'],
                              testSourceTree=cohort['testSourceTree'], actualTestSourceClosure=cohort['sourceClosure'],
                              actualTestSelectorManifest=cohort['selectorManifest'])
            candidate = True
        except BaseException as error:
            result.update(status='ASSEMBLY_OR_PROOF_FAILURE', exitCode=1, error=type(error).__name__ + ': ' + str(error))
        finally:
            try:
                if child is not None:
                    child.wait()  # Never release the build lock with our JVM outcome still unknown.
                if before is not None:
                    after = qualify(bindings)
                    matched = after == before and not active_jvms()
                    result['guardsAfter'] = emit(phase, 'GUARDS-AFTER.json', dict(state=after, matches=matched))
                    require(matched, 'Protected Root/source/current-canonical bytes or JVM closure differ')
                require(not candidate or before is not None, 'No protected before state')
                if candidate:
                    result.update(status='COMPLETE' if cohort else 'APP_UNSIGNED_ONLY_TEST_COHORT_UNBOUND', exitCode=0)
            except BaseException as error:
                result.update(status='GUARD_CLOSURE_FAILURE', exitCode=1, guardError=type(error).__name__ + ': ' + str(error))
            try:
                require(phase_created, 'No owned phase; refuse receipt writes')
                result_pin = emit(phase, 'RESULT.json', result)
                if result['exitCode'] == 0:
                    complete_pin = emit(phase, 'COMPLETE.json', result)
                    if cohort:
                        keys = ('app', 'test', 'appMetadata', 'testMetadata', 'appSourceCheckpoint', 'appSourceTree',
                                'testSourceCheckpoint', 'testSourceTree', 'focusedSourceClosure', 'sourceAudits', 'compilerEvidence')
                        frozen_pin = emit(phase, 'FROZEN-PAIR.json', dict(
                            **{key: result[key] for key in keys}, assemblyResult=result_pin,
                            assemblyComplete=complete_pin, terminal=result['terminal']))
            except BaseException as error:
                closure_error = type(error).__name__ + ': ' + str(error)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                if phase_created:
                    release_pin = emit(phase, 'LOCK-RELEASED.json', dict(released=True, result=result_pin,
                        frozenPair=frozen_pin, complete=complete_pin, terminal=result['terminal'], closureError=closure_error))
    return 0 if result['exitCode'] == 0 and complete_pin and release_pin and not closure_error and (not cohort or frozen_pin) else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bindings-sha256', required=True)
    parser.add_argument('--command-sha256', required=True)
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--budget', type=Path, required=True)
    parser.add_argument('--budget-sha256', required=True)
    parser.add_argument('--test-result', type=Path)
    parser.add_argument('--test-result-sha256')
    parser.add_argument('--test-release', type=Path)
    parser.add_argument('--test-release-sha256')
    parser.add_argument('--test-observed', type=Path)
    parser.add_argument('--test-observed-sha256')
    raise SystemExit(run(parser.parse_args()))


