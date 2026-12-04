#!/usr/bin/env python3
"""One operator-owned ordinary ALL59 TEST-only assembly; source preparation never runs this."""
import argparse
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

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
ROTATION = ('generated/source/buildConfig/androidTest/debug', 'generated/ap_generated_sources/debugAndroidTest',
    'intermediates/built_in_kotlinc/debugAndroidTest', 'intermediates/javac/debugAndroidTest',
    'kotlin/compileDebugAndroidTestKotlin', 'tmp/compileDebugAndroidTestJavaWithJavac',
    'intermediates/dex/debugAndroidTest', 'intermediates/project_dex_archive/debugAndroidTest',
    'intermediates/incremental/packageDebugAndroidTest', 'outputs/apk/androidTest/debug')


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


def qualify(bindings, stage_prepared):
    descriptor = read(bindings['classData'])
    require(descriptor['kind'] == 'FRESH_SUCCESSFUL_CLASSDATA', 'Fresh successful class data required')
    root, provenance = read(descriptor['rootResult']), read(descriptor['classProvenance'])
    output, qualified = read(descriptor['outputByteProof']), read(descriptor['qualifiedOutputProof'])
    release, terminal = read(descriptor['release']), read(descriptor['actualTerminal'])
    require(root['exitCode'] == root['gradleExitCode'] == terminal['exitCode'] == 0 and release['released'] is True and
            release['result'] == descriptor['rootResult'] and root['actualProvenance'] == descriptor['classProvenance'] and
            root['outputProof'] == descriptor['qualifiedOutputProof'] and root['terminal'] == descriptor['actualTerminal'] and
            provenance['qualifiedOutputProof'] == descriptor['qualifiedOutputProof'] and
            qualified['receipt'] == descriptor['outputByteProof'], 'Successful compiler proof/release joins differ')
    require(provenance['uiTree'] == bindings['uiTree'] == '0fe35364d787cd7c2fff03fed11d73f0821031b7' and
            provenance['actualUiSourceReceipt'] == bindings['ui420']['sourceEvidence'] and
            root['sourceIdentity'] == provenance['sourceIdentity'] == output['sourceIdentity'], 'Fresh source cohort differs')
    require(provenance['diagnosticBuildConfig'] == output['diagnosticBuildConfig'] and
            output['diagnosticBuildConfig']['debug'] is True and output['diagnosticBuildConfig']['readerTiming'] is True,
            'DEBUG/reader timing producer differs')
    require(bindings['targetApp']['compileJar'] == output['actualAppCompileJar'] and
            provenance['actualUiCompileJar'] == output['actualUiCompileJar'] and
            provenance['actualUiModuleMetadata'] == output['actualUiModuleMetadata'], 'Fresh class/JAR/module roles differ')
    rows = []
    for key in descriptor['outputRoleFields'][:6]:
        require(qualified[key] == output[key], 'Qualified distinct role differs: ' + key)
        rows.append(verify(output[key]))
    for record in descriptor['compilerEvidence'].values():
        rows.append(verify(record))
    rows.append(verify(provenance['diagnosticBuildConfig']['file']))
    for row in bindings['native4'] + bindings['protectedProductPins']:
        rows.append(verify(row))
    selected = read(bindings['sourcePins'])
    require(selected['sourceFileCount'] == 34 and selected['sourceBytes'] == 842052 and
            len(selected['kotlinSources']) == 31 and len(selected['javaSources']) == 3 and
            selected['selectedCount'] == 59 and selected['expectedOwnedTestAnnotations'] == 100 and
            len(selected['selectors']) == len(set(selected['selectors'])) == 59,
            'Exact selected/declaration/source counts differ')
    for row in selected['kotlinSources'] + selected['javaSources'] + [selected['manifest'], selected['serviceRegistration']]:
        rows.append(verify(row))
    intake, council = read(selected['sourceIntake']), read(selected['sourceIntakeCouncil'])
    require(intake['selectedCount'] == 59 and intake['resolvedSourceBytes'] == 842052 and
            council['decision'] == 'ACCEPT' and council['scope'] == 'fresh0fe-all59-test-intake', 'Accepted intake differs')
    scoped = read(bindings['scopedInputs'])
    stage_rows = [verify(row) for row in scoped['files']]
    canonical = read(bindings['canonicalCurrentAuthority'])
    for row in canonical['sourceCanonicalNow']:
        rows.append(verify(row))
    owned = [tree(output['appDestination'], output['appFiles']), tree(output['uiDestination'], output['uiFiles'])]
    java = read(descriptor['compilerEvidence']['appJavaOutputs'])
    java_files = {row['relativePath']: {k: row[k] for k in ('bytes', 'sha256')} for row in java['files']}
    require(java_files == output['appJavaFiles'], 'Qualified APP Java inventory differs')
    owned.append(tree(java['physicalPath'], java_files))
    for row in bindings['execution']['guardRecipes']:
        rows.append(verify(row))
    return dict(protectedPins=rows, ownedMainClassSubtrees=owned,
                scopedSources=dict(record=bindings['scopedInputs'], files=len(stage_rows),
                    canonicalSha256=hashlib.sha256(json.dumps(stage_rows, sort_keys=True).encode()).hexdigest()),
                watch=[pin(path) for path in bindings['watchPaths']],
                successfulClassData=bindings['classData'], sourceIdentity=provenance['sourceIdentity'])


def resource_admission(args, bindings, command, phase):
    row = pin(args.resource_admission)
    require(row['sha256'] == args.resource_admission_sha256, 'Resource admission hash differs')
    resource = read(row)
    require(resource['decision'] == 'ACCEPT' and resource['scope'] == 'fresh0fe-all59-test-unsigned-only' and
            resource['bindingsSha256'] == pin(HERE / 'BINDINGS.json')['sha256'] and
            resource['commandSha256'] == pin(HERE / 'ORDINARY-COMMAND.json')['sha256'] and
            resource['phase'] == str(phase), 'Fresh exact source/command/phase resource admission required')
    required = resource['additionalBytesRequired']
    require(set(required) == {'/workspace/alldoc', '/dev/shm'} and
            all(type(value) is int and value >= 0 for value in required.values()), 'Exact Root+SHM nonnegative byte ledgers required')
    observed = {path: shutil.disk_usage(path).free for path in required}
    require(all(observed[path] >= required[path] for path in required), 'Fresh available capacity below admitted additional ledger')
    return dict(admission=row, additionalBytesRequired=required, availableBytes=observed)


def test_inventory(bindings):
    roots = [Path(bindings['appOutput']) / 'intermediates/built_in_kotlinc/debugAndroidTest/compileDebugAndroidTestKotlin/classes',
             Path(bindings['appOutput']) / 'intermediates/javac/debugAndroidTest/compileDebugAndroidTestJavaWithJavac/classes']
    inventory = []
    for root in roots:
        require(root.is_dir() and root.resolve() == root, 'Actual TEST class directory missing or aliased')
        rows = []
        for file in sorted(root.rglob('*')):
            require(not file.is_symlink(), 'TEST class output alias')
            if file.is_file():
                rows.append(dict(relativePath=file.relative_to(root).as_posix(), **pin(file)))
        require(rows, 'Actual TEST class inventory empty')
        inventory.append(dict(path=str(root), files=rows))
    return dict(scope='ACTUAL_CLASS_FILE_BYTES_NOT_JUNIT_DEX_OR_RUNTIME_QUALIFICATION', outputs=inventory,
                sourceExpectedTestDeclarations=100, selectedMethods=read(bindings['sourcePins'])['selectors'],
                selectedMethodCount=59, registeredMethodsObserved=None, dexQualification=None)


def prepare_stage(bindings, phase):
    selected = read(bindings['sourcePins'])
    rows = []
    for source_key, target_key in [('manifest', 'stagedManifest'), ('serviceRegistration', 'stagedServiceRegistration')]:
        source = verify(selected[source_key])
        target = verify(bindings['execution'][target_key])
        require(source['bytes'] == target['bytes'] and source['sha256'] == target['sha256'],
                'Scoped TEST manifest/service is not the selected source; refuse without overwrite')
        rows.append(target)
    return emit(phase, 'SCOPED-TEST-SOURCE-PREPARED.json', dict(status='EXISTING_MATCH_VERIFIED_NO_STAGE_WRITES',
                inputs=rows, newCheckoutCreated=False, stageFilesCopiedOrReplaced=False))


def run(args):
    bindings = read(dict(path=str(HERE / 'BINDINGS.json'), bytes=(HERE / 'BINDINGS.json').stat().st_size,
                         sha256=args.bindings_sha256))
    command = read(dict(path=str(HERE / 'ORDINARY-COMMAND.json'), bytes=(HERE / 'ORDINARY-COMMAND.json').stat().st_size,
                        sha256=args.command_sha256))
    acceptance = read(dict(path=str(args.acceptance), bytes=args.acceptance.stat().st_size, sha256=args.acceptance_sha256))
    require(acceptance['decision'] == 'ACCEPT' and acceptance['scope'] == 'fresh0fe-all59-test-unsigned-only' and
            acceptance['bindings'] == pin(HERE / 'BINDINGS.json') and acceptance['command'] == pin(HERE / 'ORDINARY-COMMAND.json'),
            'Exact operations source council required')
    for row in acceptance['code']:
        verify(row)
    phase, checkout, app = Path(bindings['execution']['phase']), Path(bindings['execution']['checkout']), Path(bindings['appOutput'])
    require(command['bindings'] == pin(HERE / 'BINDINGS.json') and command['cwd'] == str(checkout) and
            command['argv'][-1:] == [':app:assembleDebugAndroidTest'], 'Command/binding/ordinary task differs')
    require(checkout.is_dir() and checkout.resolve(strict=True) == checkout and not phase.exists() and
            phase.parent.is_dir() and phase.parent.resolve(strict=True) == phase.parent,
            'Existing real checkout/physical parent/fresh phase required')
    result = dict(status='GUARD_REFUSAL', exitCode=None, unsignedAppApk=None, frozenPair=None,
                  apkQualified=False, sdkQualified=False, runtimeVerified=False,
                  originalGradleExitCode=None, originalClosure=None, sourceExpectedTestDeclarations=100, selectedMethodCount=59)
    with LOCK.open('rb') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return 75
        phase.mkdir(mode=0o700)
        emit(phase, 'LOCK.json', dict(pid=os.getpid(), mode='LOCK_EX|LOCK_NB', acquired=True))
        before = None
        main_preserved = None
        try:
            require(not active_jvms(), 'Another Gradle/Kotlin JVM is active')
            resource = resource_admission(args, bindings, command, phase)
            emit(phase, 'RESOURCE-ADMISSION-CHECK.json', resource)
            qualify(bindings, False)
            prepare_stage(bindings, phase)
            before = qualify(bindings, True)
            before_pin = emit(phase, 'GUARDS-BEFORE.json', before)
            emit(phase, 'CLASSDATA-REUSE-BEFORE.json', dict(kind='FRESH_SUCCESSFUL_CLASSDATA',
                bindingSha256=pin(HERE / 'BINDINGS.json')['sha256'], classData=bindings['classData'],
                qualifiedCurrentProtectedBytes=True, guards=before_pin, taskPolicy='EXPLICIT_DISABLED_NOT_KGP_CACHE_HIT'))
            prior = phase / 'prior-test-outputs'
            rotation = []
            for relative in ROTATION:
                path = app / relative
                require(path.resolve() == path and (not path.exists() or path.is_dir()), 'Unexpected TEST output alias/type')
                if path.exists():
                    destination = prior / relative
                    destination.parent.mkdir(parents=True, exist_ok=True)
                    os.rename(path, destination)
                    rotation.append(dict(path=str(path), retained=str(destination), digest=tree(destination)))
            emit(phase, 'TEST-OUTPUT-ROTATION.json', dict(entries=rotation, reclaimedBytes=0))
            temporary = phase / 'jvm-tmp'
            temporary.mkdir(mode=0o700)
            require(command['environment']['TMPDIR'] == str(temporary), 'Phase-local JVM TMP required')
            require(Path('/sys/fs/cgroup/memory.max').read_text().strip() == '8589934592', 'Expected8GiB cgroup')
            emit(phase, 'START.json', dict(argv=command['argv'], cwd=str(checkout), environment=command['environment'],
                command=pin(HERE / 'ORDINARY-COMMAND.json'), acceptance=pin(args.acceptance),
                freeRootBytes=shutil.disk_usage('/workspace/alldoc').free, freeShmBytes=shutil.disk_usage(phase).free,
                selectedSource=bindings['sourcePins'], reuseTasks=bindings['reuseTasks']))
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
                        terminal = emit(phase, 'ACTUAL-TERMINAL.json', dict(process, exitCode=code, seconds=time.monotonic() - started))
                        result.update(exitCode=code, gradleExitCode=code, terminal=terminal, status='GRADLE_FAILURE' if code else 'OUTPUT_PROOF_FAILURE')
                        resources.finish(child.pid, code)
                    finally:
                        for sig, handler in handlers.items():
                            signal.signal(sig, handler)
            require(code == 0, 'Ordinary Gradle TEST command failed')
            graph = read(pin(phase / 'TASK-GRAPH.json'))
            require(graph['allowed'] is True, 'Graph refused')
            lines = (phase / 'command.log').read_text(errors='replace').splitlines()
            mandatory = [':app:generateDebugAndroidTestBuildConfig', ':app:compileDebugAndroidTestKotlin',
                ':app:compileDebugAndroidTestJavaWithJavac', ':app:dexBuilderDebugAndroidTest',
                ':app:mergeProjectDexDebugAndroidTest', ':app:packageDebugAndroidTest']
            task_lines = {name: [line for line in lines if line.split()[:3] == ['>', 'Task', name]]
                          for name in mandatory + bindings['reuseTasks']}
            require(all(task_lines[name] == ['> Task ' + name] for name in mandatory), 'Fresh TEST actions required')
            require(all(task_lines[name] == ['> Task ' + name + ' SKIPPED'] for name in bindings['reuseTasks']),
                    'Explicit disabled producer actions differ; not an UP-TO-DATE claim')
            audits = {key: pin(phase / name) for key, name in dict(graph='FOCUSED-SOURCES.json',
                kotlin='FOCUSED-KOTLIN-SOURCES.json', java='FOCUSED-JAVA-SOURCES.json', argumentsAfter='EFFECTIVE-ARGUMENTS-AFTER.json').items()}
            observed = read(pin(phase / 'OBSERVED-CONSUMER-BINDINGS.json'))
            require(observed['targetApp']['normalFriends'] and observed['targetApp']['normalFriendsObserved'] is True,
                    'Actual public provider baseline missing')
            for key in ('graph', 'kotlin', 'java'):
                audit = read(audits[key])
                require(audit['sourcePins'] == bindings['sourcePins'] and audit['expectedOwnedTestAnnotations'] == 100 and audit['selectedTestCount'] == 59 and
                        audit['generatedTestBuildConfig'] == observed['execution']['generatedTestBuildConfig'], 'Source/BuildConfig audits differ')
            output = app / 'outputs/apk/androidTest/debug'
            metadata, apk = output / 'output-metadata.json', output / 'app-debug-androidTest.apk'
            meta = read(pin(metadata))
            require(meta['applicationId'] == 'app.smallthingz.alldoc.test' and meta['variantName'] == 'debugAndroidTest' and
                    len(meta['elements']) == 1 and meta['elements'][0]['filters'] == [] and
                    meta['elements'][0]['outputFile'] == apk.name, 'Single ordinary TEST APK output required')
            frozen = phase / 'frozen-test'
            frozen.mkdir(mode=0o700)
            for source, name in ((apk, 'test-unsigned.apk'), (metadata, 'test-output-metadata.json')):
                shutil.copyfile(source, frozen / name)
                require(pin(source)['sha256'] == pin(frozen / name)['sha256'], 'TEST output freeze differs')
            result.update(status='ALL59_TEST_UNSIGNED_ASSEMBLED_APP_APK_UNBOUND', test=pin(frozen / 'test-unsigned.apk'),
                testMetadata=pin(frozen / 'test-output-metadata.json'), ordinaryTestMetadata=pin(metadata),
                appCompileJar=bindings['targetApp']['compileJar'], classData=bindings['classData'],
                ordinaryTestApk=pin(apk), testClassInventory=emit(phase, 'TEST-CLASS-FILES.json', test_inventory(bindings)),
                testFreezeRole='BYTE_EXACT_COPY_NOT_AGP_OUTPUT_METADATA_ADJACENCY', selectedMethods=read(bindings['sourcePins'])['selectors'],
                sourceAudits=audits, observedConsumerBindings=pin(phase / 'OBSERVED-CONSUMER-BINDINGS.json'),
                taskLines=task_lines, graph=pin(phase / 'TASK-GRAPH.json'))
        except BaseException as error:
            result['firstFailure'] = type(error).__name__ + ': ' + str(error)
        finally:
            if before is not None:
                try:
                    after = qualify(bindings, True)
                    matched = after == before and not active_jvms()
                    main_preserved = matched
                    result['guardsAfter'] = emit(phase, 'GUARDS-AFTER.json', dict(state=after, matches=matched))
                    require(matched, 'Protected bytes/watch/JVM closure differs')
                except BaseException as error:
                    result['status'] = 'GUARD_CLOSURE_FAILURE'
                    result['guardError'] = type(error).__name__ + ': ' + str(error)
            result['freshSuccessfulMainClassDataPreserved'] = main_preserved
            result['driverExitCode'] = 0 if result['status'] == 'ALL59_TEST_UNSIGNED_ASSEMBLED_APP_APK_UNBOUND' else 1
            result_pin = None
            try:
                result_pin = emit(phase, 'RESULT.json', result)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                emit(phase, 'LOCK-RELEASED.json', dict(released=True, result=result_pin, freshSuccessfulMainClassDataPreserved=main_preserved))
    return 0 if result['status'] == 'ALL59_TEST_UNSIGNED_ASSEMBLED_APP_APK_UNBOUND' else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bindings-sha256', required=True)
    parser.add_argument('--command-sha256', required=True)
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--resource-admission', type=Path, required=True)
    parser.add_argument('--resource-admission-sha256', required=True)
    raise SystemExit(run(parser.parse_args()))
