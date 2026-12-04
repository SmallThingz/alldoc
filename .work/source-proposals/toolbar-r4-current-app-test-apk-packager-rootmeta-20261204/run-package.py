#!/usr/bin/env python3
"""SOURCE-ONLY matching unsigned APP+TEST packager; actual successful class bindings mandatory."""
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


def class_view(bindings):
    helper = verify(bindings['matchingClassDataHelper'])
    return runpy.run_path(helper['path'])['qualified_view'](bindings['classData'], bindings['classDataQualification'])


def qualify(bindings):
    view = class_view(bindings)
    rows = [verify(row) for row in bindings['native4'] + bindings['stageNativeInputPins'] +
            bindings['protectedProductPins'] + bindings['execution']['guardRecipes'] + bindings['stageNativeLibraries']]
    # Native anchors and physical stage leaves must retain exact four basename/byte identities.
    anchors = {Path(row['path']).name: row for row in bindings['native4']}
    require(len(anchors) == len(bindings['stageNativeLibraries']) == 4 and
        {Path(row['path']).name for row in bindings['stageNativeLibraries']} == set(anchors) and all(
        Path(row['path']).name in anchors and all(row[k] == anchors[Path(row['path']).name][k]
        for k in ('bytes', 'sha256')) for row in bindings['stageNativeLibraries']), 'Exact immutable stage/native4 differs')
    require(bindings['appOutput'] == view['app']['appOutput'] and
        bindings['execution']['checkout'] == view['app']['checkout'] and
        bindings['sourcePins'] == bindings['classData']['sourcePins'], 'Actual matching class role/destination differs')
    scoped = read(bindings['scopedInputs'])
    rows += [verify(row) for row in scoped['files']]
    manifest = read(bindings['uiBuildManifest'])
    ui_files = dict(manifest['files'])
    for name, digest in manifest['notice_sources'].items():
        require(name not in ui_files or ui_files[name] == digest, 'UI build/legal digest conflict')
        ui_files[name] = digest
    require(len(ui_files) == 1408, 'Exact retained UI build/legal input membership differs')
    for relative, digest in sorted(ui_files.items()):
        require(not Path(relative).is_absolute() and '..' not in Path(relative).parts, 'Unsafe UI source member')
        actual = pin(Path(bindings['uiSource'])/relative)
        require(actual['sha256'] == digest, 'UI build/resource/legal bytes changed')
        rows.append(actual)
    source_check = read(bindings['existingSourceVerification'])
    rows += [verify(row) for row in [source_check['script'], source_check['buildScript'], source_check['manifest'],
        source_check['patch'], source_check['manifestReceipt']] + source_check['sourceInputs'] + source_check['generatedFiles']]
    generated = {x['relativePath']: {k:x[k] for k in ('bytes','sha256')} for x in source_check['generatedFiles']}
    generated['.source-manifest.sha256'] = {k:source_check['manifestReceipt'][k] for k in ('bytes','sha256')}
    svg_tree = tree(source_check['generatedOutput'], generated)
    source = view['source']
    return dict(protectedPins=rows, classData=bindings['classData'],
        appClassTrees=view['currentAppClassTrees'], uiClassTrees=view['currentUiClassTrees'],
        testClassTrees=view['currentTestClassTrees'], readonlySvgSources=svg_tree,
        watch=[pin(path) for path in bindings['watchPaths']],
        selectedMethods=source['selectors'], selectedCount=source['selectedCount'],
        sourceDeclarations=source['expectedOwnedTestAnnotations'],
        finalClassCommandPassed=True, packagingOrSdkOrRuntimePassed=False)


def memory_plan(data):
    additional = data['additionalMemoryBytesRequired']
    require(type(additional) is int and additional >= 0, 'Full additional memory cost must remain an integer')
    directory = Path('/sys/fs/cgroup')
    started = time.time_ns()
    current_before = int((directory/'memory.current').read_text())
    maximum = int((directory/'memory.max').read_text())
    statistics = {}
    for line in (directory/'memory.stat').read_text().splitlines():
        key, value = line.split()
        require(key not in statistics and value.isdecimal(), 'Invalid keyed cgroup memory statistic')
        statistics[key] = int(value)
    current_after = int((directory/'memory.current').read_text())
    maximum_after = int((directory/'memory.max').read_text())
    current = max(current_before, current_after)
    require(current >= 0 and maximum > 0 and maximum_after == maximum == data['memoryMaxBytes'],
        'Fresh finite cgroup maximum must match the actual admission')
    require(all(key in statistics for key in ('file', 'shmem', 'file_dirty', 'file_writeback')),
        'Required clean non-SHM file-cache statistics missing')
    # Credit only the clean disk-backed file-cache candidate, never shmem, anon or slab.
    candidate = max(0, statistics['file'] - statistics['shmem'] -
        statistics['file_dirty'] - statistics['file_writeback'])
    eligible = min(current, candidate)
    original_total = current + additional
    required_reclaim = max(0, original_total - maximum)
    credit = min(required_reclaim, eligible)
    baseline = current - credit
    return dict(model='CLEAN_NON_SHM_FILE_CACHE_PLANNING_NOT_MEASURED_RECLAIM',
        cgroupDirectory=str(directory), pid=os.getpid(),
        ownCgroupMembership=Path('/proc/self/cgroup').read_text(),
        startedUnixNs=started, finishedUnixNs=time.time_ns(),
        memoryCurrentBefore=current_before, memoryCurrentAfter=current_after,
        memoryCurrentUsed=current, memoryMaxBytes=maximum,
        fullMemoryStat=statistics, additionalMemoryBytesRequired=additional,
        originalCurrentPlusCostBytes=original_total, requiredReclaimBytes=required_reclaim,
        cleanNonShmemFileCacheCandidateBytes=candidate, eligibleReclaimCreditBytes=eligible,
        reclaimCreditBytes=credit, planningBaselineBytes=baseline,
        planningBaselinePlusFullCostBytes=baseline + additional,
        remainingCandidateAfterCreditBytes=eligible - credit,
        slabReclaimCreditBytes=0, actualReclaimMeasured=False,
        allocationOrReclaimSuccessGuaranteed=False, cgroupOrCacheSettingsChanged=False,
        fits=required_reclaim <= eligible and baseline + additional <= maximum)


def resource(args, bindings, command, phase):
    row = argument_pin(args.resource_admission, args.resource_admission_sha256)
    data = read(row)
    require(data['decision'] == 'ACCEPT' and data['scope'] == 'pdf-r4-app-test-unsigned-packaging' and
        data['phase'] == str(phase) and data['bindingsSha256'] == pin(HERE/'BINDINGS.json')['sha256'] and
        data['commandSha256'] == pin(HERE/'ORDINARY-COMMAND.json')['sha256'], 'Fresh exact packaging resource ledger required')
    required = data['additionalBytesRequired']
    require(set(required) == {'/workspace/alldoc', '/dev/shm'} and
        all(type(value) is int and value >= 0 for value in required.values()), 'Exact two-filesystem additional byte costs required')
    available = {path: shutil.disk_usage(path).free for path in required}
    require(all(available[path] >= required[path] for path in required), 'Actual free bytes below admitted full additional cost')
    verify(bindings['memoryPlanningDefinition']['module'])
    verify(bindings['memoryPlanningDefinition']['sourceCouncil'])
    full_rss = data['fullPackagingRssBytesRequired']
    require(type(full_rss) is int and full_rss > 0 and type(data['additionalMemoryBytesRequired']) is int and
        data['additionalMemoryBytesRequired'] >= full_rss + sum(required.values()),
        'Full NEW packaging RSS plus Root and SHM growth must be charged without inherited budgets')
    memory = memory_plan(data)
    memory_receipt = emit(phase, 'MEMORY-PLAN.json', memory)
    require(memory['fits'], 'Fresh cgroup full cost exceeds the clean non-SHM cache-aware memory plan')
    require(set(data['chargedCostFamilies']) >= {'nativeCopySets', 'dexAndDesugar', 'unsignedApks',
        'retainedOutputs', 'temporaryFiles', 'metadataAndClassVerification'}, 'Full packaging cost families required')
    return dict(admission=row, observedAvailableBytes=available,
        observedMemoryCurrent=memory['memoryCurrentUsed'], memoryMaxBytes=memory['memoryMaxBytes'],
        memoryPlan=memory, memoryPlanReceipt=memory_receipt)


def run(args):
    binding_pin = argument_pin(HERE/'BINDINGS.json', args.bindings_sha256)
    command_pin = argument_pin(HERE/'ORDINARY-COMMAND.json', args.command_sha256)
    b, command = read(binding_pin), read(command_pin)
    council_pin = argument_pin(args.acceptance, args.acceptance_sha256)
    council = read(council_pin)
    require(council['decision'] == 'ACCEPT' and council['scope'] == 'pdf-r4-app-test-unsigned-packaging' and
        council['bindings'] == binding_pin and council['command'] == command_pin, 'Exact bound packaging source council required')
    require({row['path'] for row in council['code']} == set(b['execution']['codePaths']), 'Exact full packaging code set required')
    for row in council['code']:
        verify(row)
    requested = [':app:assembleDebug', ':app:assembleDebugAndroidTest']
    checkout, phase, app = Path(b['execution']['checkout']), Path(b['execution']['phase']), Path(b['appOutput'])
    temporary = Path(b['execution']['tempDir'])
    metadata_owner = Path(b['execution']['metadataOwnerRoot'])
    require(metadata_owner == Path('/workspace/alldoc') and metadata_owner.resolve(strict=True) == metadata_owner and
        phase.parent == metadata_owner/'.work/qualification' and phase.parent.resolve(strict=True) == phase.parent and
        temporary.is_absolute() and temporary.parent == Path('/dev/shm/alldoc-control8a-build-c64cc5a') and
        temporary.parent.resolve(strict=True) == temporary.parent and not temporary.exists(),
        'Exact owned Root metadata phase and fresh separate SHM JVM temporary directory required')
    require(command['bindings'] == binding_pin and command['cwd'] == str(checkout) and
        command['argv'][-2:] == requested and checkout.resolve(strict=True) == checkout and not phase.exists(),
        'One existing checkout/fresh packaging phase/ordinary pair command required')
    require(command['environment']['ALLDOC_PDF_R4_PACKAGE_APP_OUTPUT'] == str(app), 'APP public layout env must equal qualified class role')
    result = dict(status='GUARD_REFUSAL', exitCode=1, gradleExitCode=None, app=None, test=None,
        appMetadata=None, testMetadata=None, signed=False, sdkQualified=False, runtimeVerified=False)
    before = child = terminal = None
    candidate = False
    result_pin = None
    with LOCK.open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        phase.mkdir(mode=0o700)
        emit(phase, 'LOCK.json', dict(pid=os.getpid(), acquired=True, mode='LOCK_EX|LOCK_NB'))
        try:
            require(not active_jvms(), 'Another Gradle/Kotlin JVM is active')
            admitted = resource(args, b, command, phase)
            for relative in ('outputs/apk/debug', 'outputs/apk/androidTest/debug'):
                output = app/relative
                require(not (output/'output-metadata.json').exists() and not any(output.glob('*.apk')),
                    'Prior packaging output present; no unchanged retry/overwrite')
            before = qualify(b)
            before_pin = emit(phase, 'GUARDS-BEFORE.json', before)
            emit(phase, 'CLASSDATA-REUSE-BEFORE.json', dict(kind='CLOSED_MATCHING_APP_TEST_CLASSES',
                bindingSha256=binding_pin['sha256'], compileResult=b['classData']['compileResult'],
                sourcePins=b['sourcePins'], qualifiedCurrentProtectedBytes=True, guards=before_pin))
            temporary.mkdir(mode=0o700)
            require(command['environment']['TMPDIR'] == str(temporary) and
                command['environment']['JAVA_TOOL_OPTIONS'] == '-Djava.io.tmpdir='+str(temporary),
                'Exact separate SHM TMPDIR and java.io.tmpdir required')
            emit(phase, 'START.json', dict(command=command_pin, acceptance=council_pin, resourceAdmission=admitted,
                metadataOwnerRoot=str(metadata_owner), metadataPhase=str(phase), jvmTemporaryDirectory=str(temporary),
                argv=command['argv'], environment=command['environment'], cwd=str(checkout), noSignedOrSdkOrRuntime=True))
            telemetry_row = verify(b['telemetry'])
            telemetry = runpy.run_path(telemetry_row['path'])['ResourceTelemetry']
            start = time.monotonic()
            with (phase/'command.log').open('xb') as log, telemetry(metadata_owner, phase) as resources:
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
                        terminal = emit(phase, 'ACTUAL-TERMINAL.json', dict(process, exitCode=code, seconds=time.monotonic()-start))
                        result.update(gradleExitCode=code, terminal=terminal)
                        resources.finish(child.pid, code)
                    finally:
                        for sig, handler in handlers.items(): signal.signal(sig, handler)
            require(code == 0, 'Ordinary unsigned pair packaging failed')
            graph = read(pin(phase/'TASK-GRAPH.json'))
            require(graph['allowed'] is True and graph['requested'] == requested, 'Actual graph refused')
            logs = (phase/'command.log').read_text(errors='replace').splitlines()
            paths = {row['path'] for row in graph['tasks']}
            outcomes = {name: [line for line in logs if line.split()[:3] == ['>', 'Task', name]]
                for name in b['reuseTasks'] + read(b['execution']['graphContract'])['requiredTasks']}
            for name in b['reuseTasks']:
                require(outcomes[name] == (['> Task '+name+' SKIPPED'] if name in paths else []),
                    'Qualified class producers must be explicitly disabled only if present')
            context = read(pin(phase/'PACKAGING-COMPILER-CONTEXT.json'))
            require(context['scope'] == 'TEST_PACKAGING_TASK_CONTEXT_NOT_COMPILER_EXECUTION' and
                context['matchesSuccessfulCompilerContext'] is True and context['compilerInvocation'] is False,
                'Configured compiler context must match without claiming a compiler invocation')
            after_context = read(pin(phase/'PACKAGING-COMPILER-CONTEXT-AFTER.json'))
            app_context = read(pin(phase/'APP-PACKAGING-COMPILER-CONTEXT.json'))
            app_after = read(pin(phase/'APP-PACKAGING-COMPILER-CONTEXT-AFTER.json'))
            require(after_context['matchesSuccessfulCompilerContext'] is True and after_context['compilerInvocation'] is False and
                all(after_context[k] == context[k] for k in ('sources','arguments','javaTaskConfiguration')),
                'Explicit TEST context AFTER must match BEFORE')
            require(app_context['scope'] == app_after['scope'] == 'APP_PACKAGING_TASK_CONTEXT_NOT_COMPILER_EXECUTION' and
                app_context['matchesSuccessfulCompilerContext'] is True and app_after['matchesSuccessfulCompilerContext'] is True and
                app_context['compilerInvocation'] is False and app_after['compilerInvocation'] is False and
                app_context['javaTaskConfiguration'] == app_after['javaTaskConfiguration'] and
                {k:v for k,v in app_context['kotlinTaskConfiguration'].items() if k != 'moment'} ==
                {k:v for k,v in app_after['kotlinTaskConfiguration'].items() if k != 'moment'},
                'Explicit APP context pre/post differs beyond its observation moment')
            source_check = read(b['existingSourceVerification'])
            if source_check['task'] in paths:
                require([line for line in logs if line.split()[:3] == ['>', 'Task', source_check['task']]] ==
                    ['> Task '+source_check['task']] and logs.count(source_check['exactSuccessWitness']) == 1 and
                    not any(source_check['rejectedRematerializationWitness'] in line for line in logs),
                    'Original source Exec did not take verified existing-output branch')
                svg_before = read(pin(phase/'EXISTING-SOURCE-VERIFICATION-BEFORE.json'))
                svg_after = read(pin(phase/'EXISTING-SOURCE-VERIFICATION-AFTER.json'))
                require(all(svg_after[k] == value for k,value in svg_before.items()), 'SVG generated source bytes changed')
            metadata = {role: pin(app/relative/'output-metadata.json') for role, relative in
                [('APP', 'outputs/apk/debug'), ('TESTS', 'outputs/apk/androidTest/debug')]}
            app_metadata_helper = verify(b['appMetadataHelper'])
            app_role = runpy.run_path(app_metadata_helper['path'])['ordinary_app_role'](metadata['APP'], str(app))
            roles = dict(APP=app_role['app'],
                TESTS=ordinary_role(metadata['TESTS'], 'app.smallthingz.alldoc.test', 'debugAndroidTest'))
            result.update(app=roles['APP'], test=roles['TESTS'], appMetadata=metadata['APP'], testMetadata=metadata['TESTS'],
                graph=pin(phase/'TASK-GRAPH.json'), context=pin(phase/'PACKAGING-COMPILER-CONTEXT.json'),
                contextAfter=pin(phase/'PACKAGING-COMPILER-CONTEXT-AFTER.json'),
                appContext=pin(phase/'APP-PACKAGING-COMPILER-CONTEXT.json'),
                appContextAfter=pin(phase/'APP-PACKAGING-COMPILER-CONTEXT-AFTER.json'),
                classData=b['classData'], sourcePins=b['sourcePins'], taskLines=outcomes,
                producerDisposition={name: 'EXPLICIT_DISABLED' if name in paths else 'NOT_IN_GRAPH' for name in b['reuseTasks']})
            candidate = True
        except BaseException as error:
            result.update(status='ASSEMBLY_OR_PROOF_FAILURE', error=type(error).__name__+': '+str(error))
        finally:
            preserved = None
            try:
                if child is not None: child.wait()
                if before is not None:
                    after = qualify(b); preserved = after == before and not active_jvms()
                    result['guardsAfter'] = emit(phase, 'GUARDS-AFTER.json', dict(state=after, matches=preserved))
                    require(preserved, 'Class/source/module/native/context or JVM bookends differ')
                if candidate:
                    require(preserved is True, 'Successful packaging requires actual matched bookends')
                    result.update(status='MATCHING_APP_TEST_UNSIGNED_APKS_ASSEMBLED_NOT_SIGNED_NOT_SDK_NOT_RUNTIME', exitCode=0)
            except BaseException as error:
                result.update(status='GUARD_CLOSURE_FAILURE', guardError=type(error).__name__+': '+str(error))
            result['classBytesPreserved'] = preserved
            try:
                result_pin = emit(phase, 'RESULT.json', result)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                emit(phase, 'LOCK-RELEASED.json', dict(released=True, result=result_pin, terminal=terminal,
                    classBytesPreserved=preserved))
    return result['exitCode']


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bindings-sha256', required=True)
    parser.add_argument('--command-sha256', required=True)
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--resource-admission', type=Path, required=True)
    parser.add_argument('--resource-admission-sha256', required=True)
    raise SystemExit(run(parser.parse_args()))
