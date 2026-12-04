#!/usr/bin/env python3
"""SOURCE_PREP_NOT_EXECUTED. Sole operator unsigned APP packaging from actual fresh0fe compiled data."""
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


def fresh_view(bindings):
    result = read(bindings['compileResult'])
    release = read(bindings['compileRelease'])
    terminal = read(bindings['compileTerminal'])
    guards = read(bindings['compileGuards'])
    closure = read(bindings['compileClosure'])
    require(result['status'] == 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK' and
            result['exitCode'] == result['gradleExitCode'] == terminal['exitCode'] == 0 and
            result['terminal'] == bindings['compileTerminal'] and result['guardsAfter'] == bindings['compileGuards'] and
            release['released'] is True and release['result'] == bindings['compileResult'] and guards['matches'] is True,
            'Actual successful fresh compiler closure required')
    # The closed producer's captured repo watches are historical evidence. They
    # are not replayed against today's HEAD/index or canonical checkout.
    require(closure['status'] == 'ACTUAL_FRESH_0FE_UI420_APP_COMPILE_ONLY_CLOSED_PASS' and
            closure['result'] == bindings['compileResult'] and closure['release'] == bindings['compileRelease'] and
            closure['terminal'] == bindings['compileTerminal'] and closure['guardsAfter'] == bindings['compileGuards'] and
            closure['limits']['noFurtherPhaseWrites'] is True and len(closure['phaseFiles']) == 26,
            'Authoritative frozen compile catalogue differs')
    output = read(bindings['outputProof'])
    byteproof = read(bindings['outputByteProof'])
    payload = dict(output); receipt = payload.pop('receipt')
    require(result['outputProof'] == bindings['outputProof'] and receipt == bindings['outputByteProof'] and
            payload == byteproof and closure['outputProof'] == bindings['outputProof'] and
            closure['outputByteProof'] == bindings['outputByteProof'], 'Actual proof/byte-proof relation differs')
    provenance = read(bindings['primaryProvenance'])
    continuation = read(bindings['continuationProvenance'])
    require(result['actualProvenance'] == bindings['primaryProvenance'] and
            provenance['state'] == 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK' and
            provenance['qualifiedOutputProof'] == result['outputProof'] and
            result['continuationProvenance'] == bindings['continuationProvenance'] and
            continuation['baseActualProvenance'] == result['actualProvenance'] and
            continuation['continuation'] == result['continuation'] and
            continuation['originalMaterialization'] == bindings['materialization'] == provenance['actualMaterialization'],
            'Fresh provenance/continuation source chain differs')
    require(all(data['sourceIdentity'] == bindings['sourceIdentity'] for data in
                (result, closure, byteproof, provenance, continuation)), 'Fresh source identity differs')
    cohort = bindings['compiledCohort']
    require(provenance['projectCommit'] == cohort['appCommit'] and provenance['projectTree'] == cohort['appTree'] and
            provenance['uiTree'] == cohort['uiTree'] and provenance['uiSource'] == bindings['uiSource'],
            'Actual APP/UI compiled cohort differs')
    for key, row in bindings['qualifiedOutputRoles'].items():
        require(byteproof[key] == closure['newOutputRoles'][key] == row, 'Fresh role differs: '+key)
    require(byteproof['appDestination'] == closure['newOutputRoles']['appDestination'] and
            byteproof['uiDestination'] == closure['newOutputRoles']['uiDestination'], 'Output destinations differ')
    config = byteproof['diagnosticBuildConfig']
    require(config == provenance['diagnosticBuildConfig'] == bindings['diagnosticBuildConfig'] and
            config['debug'] is True and config['readerTiming'] is True and config['variant'] == 'debug' and
            config['property'] == 'alldocReaderTiming' and config['propertyValue'] ==
            bindings['projectProperties']['alldocReaderTiming'] == 'true' and
            byteproof['qaProfile'] == provenance['qaProfile'] == bindings['qaProfile'],
            'Actual DEBUG && READER_TIMING profile required; runtime arguments cannot enable compiled-out hooks')
    for label, input_key, output_key in [('APP','actualAppCompilerInputs','actualAppCompilerOutputs'),
                                       ('UI','actualUiCompilerInputs','actualUiCompilerOutputs')]:
        require(result['compilerAudits'][label]['inputs'] == provenance[input_key] and
                result['compilerAudits'][label]['outputs'] == provenance[output_key], 'Compiler audit/provenance differs')
        audit = read(result['compilerAudits'][label]['inputs'])
        require(audit['moment'] == 'AT_COMPILE_AFTER_DEPENDENCY_PRODUCERS' and
                audit['compilerExecutionStrategy'] == 'in-process', 'Current compiler entry audit required')
        if label == 'UI':
            require(len(audit['kotlinSources']) == 420 and not audit['javaSources'] and
                    audit['incremental'] is False, 'Actual fresh UI420 profile differs')
        else:
            require(audit['diagnosticBuildConfig'] == config, 'APP compiler BuildConfig witness differs')
    java_inputs = read(result['javaAudit']['inputs'])
    generated = config['file']
    require(sum(row['physicalPath'] == generated['physicalPath'] and
                all(row[k] == generated[k] for k in ('bytes','sha256')) for row in java_inputs['sources']) == 1 and
            provenance['actualAppJava'] == result['javaAudit'], 'Normal Java generated BuildConfig consumption differs')
    for task in bindings['reuseTasks']:
        require(result['taskLines'][task] == ['> Task '+task], 'Fresh compiler producer did not execute: '+task)
    require(byteproof['appRuntimeRProvenance']['graph'] == result['graph'] and
            byteproof['appRuntimeRProvenance']['actualProducerTaskLines'] == ['> Task :app:processDebugResources'] and
            byteproof['appRuntimeRProvenance']['producer'] == ':app:processDebugResources' and
            byteproof['appRuntimeRProvenance']['consumer'] == ':app:bundleDebugClassesToCompileJar',
            'Actual distinct runtime R producer/consumer provenance differs')
    require(byteproof['native4'] == bindings['native4'] and provenance['nativeRebuilt'] is False and
            result['apkProduced'] is False and result['testsExecuted'] is False and result['signingExecuted'] is False,
            'Fresh compile-only/native4 scope differs')
    return dict(result=result, outputs=byteproof, provenance=provenance, closure=closure)


def qualify(bindings):
    view = fresh_view(bindings)
    result, output = view['result'], view['outputs']
    rows = [verify(row) for row in bindings['qualifiedOutputRoles'].values()]
    rows += [verify(row) for row in view['closure']['phaseFiles']]
    rows += [verify(row) for row in bindings['native4'] + bindings['protectedProductPins'] +
             bindings['stageNativeInputPins'] + bindings['stageNativeLibraries'] + bindings['historicalPreservationPins']]
    scoped = read(bindings['scopedInputs'])
    stage_rows = [verify(row) for row in scoped['files']]
    require(scoped['sourceIdentity'] == bindings['sourceIdentity'] and
            scoped['projectCommit'] == bindings['compiledCohort']['appCommit'] and
            scoped['projectTree'] == bindings['compiledCohort']['appTree'], 'Immutable staged source differs')
    materialized = read(bindings['materialization']); released = read(bindings['materializationRelease'])
    require(materialized['scopedInputs'] == bindings['scopedInputs'] and materialized['sourceIdentity'] == bindings['sourceIdentity'] and
            materialized['inputCount'] == len(stage_rows) and materialized['native4'] == bindings['native4'] and released['released'] is True and
            released['result'] == bindings['materialization'], 'Original stage/native association closure differs')
    anchors = {Path(row['path']).name:row for row in bindings['native4']}
    require(len(bindings['stageNativeLibraries']) == len(anchors) == 4 and all(
            Path(row['path']).name in anchors and all(row[k] == anchors[Path(row['path']).name][k] for k in ('bytes','sha256'))
            for row in bindings['stageNativeLibraries']), 'Inherited stage/anchor native4 bytes differ')
    for label in ('APP','UI'):
        sources = read(result['compilerAudits'][label]['inputs'])
        for row in sources['kotlinSources'] + sources['javaSources']:
            require(Path(row['path']).resolve(strict=True) == Path(row['physicalPath']), 'Compiler source identity differs')
            rows.append(verify(dict(path=row['physicalPath'], bytes=row['bytes'], sha256=row['sha256'])))
    java_inputs = read(result['javaAudit']['inputs'])
    for row in java_inputs['sources']:
        rows.append(verify(dict(path=row['physicalPath'], bytes=row['bytes'], sha256=row['sha256'])))
    canonical = read(bindings['canonicalCurrentAuthority'])
    rows += [verify(row) for row in canonical['sourceCanonicalNow']]  # Canonical guards only, never binary provenance.
    owned = [tree(output['appDestination'], output['appFiles']), tree(output['uiDestination'], output['uiFiles'])]
    java = read(result['javaAudit']['outputs'])
    require({row['relativePath']:{k:row[k] for k in ('bytes','sha256')} for row in java['files']} == output['appJavaFiles'],
            'Actual normal Java class map differs')
    owned.append(tree(java['physicalPath'], output['appJavaFiles']))
    for row in bindings['execution']['guardRecipes']:
        rows.append(verify(row))
    return dict(protectedPins=rows, ownedMainClassSubtrees=owned,
                scopedSources=dict(record=bindings['scopedInputs'], files=len(stage_rows),
                    canonicalSha256=hashlib.sha256(json.dumps(stage_rows, sort_keys=True).encode()).hexdigest()),
                watch=[pin(path) for path in bindings['watchPaths']], classDataVariant='ACTUAL_FRESH_COMPILE',
                sourceIdentity=bindings['sourceIdentity'], compileResult=bindings['compileResult'],
                compileClosure=bindings['compileClosure'], primaryProvenance=bindings['primaryProvenance'],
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
    require(acceptance['decision'] == 'ACCEPT' and acceptance['scope'] == 'primary-0fe-app-unsigned-only' and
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
    before = child = None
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
            require(not (app/'outputs/apk/debug/output-metadata.json').exists() and
                    not any((app/'outputs/apk/debug').glob('*.apk')), 'Fresh APP-only package output already exists; no relabel/retry')
            before = qualify(bindings)
            before_pin = emit(phase, 'GUARDS-BEFORE.json', before)
            emit(phase, 'CLASSDATA-REUSE-BEFORE.json', dict(kind='ACTUAL_FRESH_COMPILE',
                bindingSha256=bindings_pin['sha256'], freshCompileResult=bindings['compileResult'],
                qualifiedCurrentProtectedBytes=True, guards=before_pin,
                taskPolicy='EXPLICIT_DISABLED_INTERSECTION_NOT_KGP_CACHE_HIT'))
            temporary = phase / 'jvm-tmp'
            temporary.mkdir(mode=0o700)
            require(command['environment']['TMPDIR'] == str(temporary) and
                    command['environment']['ALLDOC_APP_BINDINGS_SHA256'] == bindings_pin['sha256'], 'Phase/temp/environment differs')
            emit(phase, 'START.json', dict(argv=command['argv'], cwd=str(checkout), environment=command['environment'],
                 command=command_pin, acceptance=acceptance_pin, resourceAdmission=resource,
                 optionalTestCohort=None, copiedApks=False, alignSignCopy=False))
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
            view = fresh_view(bindings)
            compiled = view['provenance']
            producer = view['result']
            evidence = dict(appInputs=producer['compilerAudits']['APP']['inputs'],
                appOutputs=producer['compilerAudits']['APP']['outputs'], uiInputs=producer['compilerAudits']['UI']['inputs'],
                uiOutputs=producer['compilerAudits']['UI']['outputs'], outputByteProof=bindings['outputByteProof'],
                primaryProvenance=bindings['primaryProvenance'], classDataVariant='ACTUAL_FRESH_COMPILE')
            result.update(app=app_pin, appMetadata=metadata_pin, compilerEvidence=evidence,
                appSourceCheckpoint=compiled['projectCommit'], appSourceTree=compiled['projectTree'],
                sourceIdentity=bindings['sourceIdentity'], compileResult=bindings['compileResult'],
                diagnosticBuildConfig=compiled['diagnosticBuildConfig'], qaProfile=compiled['qaProfile'],
                taskLines=outcomes, producerDisposition={name: ('EXPLICIT_DISABLED' if name in present else 'NOT_IN_GRAPH')
                    for name in bindings['reuseTasks']}, graph=pin(phase/'TASK-GRAPH.json'),
                focusedSourceClosure=None, sourceAudits=None, observedConsumerBindings=None)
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
                    result.update(status='APP_UNSIGNED_ONLY_TEST_UNBOUND', exitCode=0)
            except BaseException as error:
                result.update(status='GUARD_CLOSURE_FAILURE', exitCode=1, guardError=type(error).__name__ + ': ' + str(error))
            try:
                require(phase_created, 'No owned phase; refuse receipt writes')
                result_pin = emit(phase, 'RESULT.json', result)
                if result['exitCode'] == 0:
                    complete_pin = emit(phase, 'COMPLETE.json', result)
            except BaseException as error:
                closure_error = type(error).__name__ + ': ' + str(error)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                if phase_created:
                    release_pin = emit(phase, 'LOCK-RELEASED.json', dict(released=True, result=result_pin,
                        frozenPair=frozen_pin, complete=complete_pin, terminal=result['terminal'], closureError=closure_error))
    return 0 if result['exitCode'] == 0 and complete_pin and release_pin and not closure_error else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bindings-sha256', required=True)
    parser.add_argument('--command-sha256', required=True)
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--budget', type=Path, required=True)
    parser.add_argument('--budget-sha256', required=True)
    raise SystemExit(run(parser.parse_args()))


