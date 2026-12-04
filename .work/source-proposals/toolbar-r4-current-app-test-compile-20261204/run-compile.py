#!/usr/bin/env python3
"""One matching PDF-R4 APP+TEST compile consumer; immutable UI reuse, no APK/runtime qualification."""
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
    'kotlin/compileDebugAndroidTestKotlin', 'tmp/compileDebugAndroidTestJavaWithJavac')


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
    require(descriptor['kind'] == 'FRESH_SUCCESSFUL_CLASSDATA', 'Independent successful UI authority required')
    root, provenance = read(descriptor['rootResult']), read(descriptor['classProvenance'])
    output, qualified = read(descriptor['outputByteProof']), read(descriptor['qualifiedOutputProof'])
    release, terminal = read(descriptor['release']), read(descriptor['actualTerminal'])
    require(root['exitCode'] == root['gradleExitCode'] == terminal['exitCode'] == 0 and release['released'] is True
            and release['result'] == descriptor['rootResult'] and root['actualProvenance'] == descriptor['classProvenance']
            and root['outputProof'] == provenance['qualifiedOutputProof'] == descriptor['qualifiedOutputProof']
            and root['terminal'] == descriptor['actualTerminal'] and qualified['receipt'] == descriptor['outputByteProof'],
            'Closed independent UI producer receipt joins differ')
    require(provenance['uiTree'] == bindings['uiTree'] == '0fe35364d787cd7c2fff03fed11d73f0821031b7'
            and provenance['actualUiSourceReceipt'] == bindings['ui420']['sourceEvidence'], 'Independent UI source projection differs')
    rows = []
    for key in ('actualUiCompileJar','actualUiModuleMetadata','actualUiOwnR'):
        require(qualified[key] == output[key], 'Independent UI role differs')
        rows.append(verify(output[key]))
    for key in ('uiInputs','uiOutputs'):
        rows.append(verify(descriptor['compilerEvidence'][key]))
    ui_tree = tree(output['uiDestination'],output['uiFiles'])
    # These snapshots are preservation-only, never APP authority for the new compile target.
    preserved = read(bindings['preservedCohort'])
    old_app = read(preserved['appProof']); old_test = read(preserved['testClassInventory'])
    preservation = [tree(old_app['appDestination'],old_app['appFiles']),tree(old_app['appJavaDestination'],old_app['appJavaFiles'])]
    for key in ('actualAppCompileJar','actualAppOwnR','actualAppRuntimeR'):
        rows.append(verify(old_app[key]))
    for item in old_test['outputs']:
        expected = {x['relativePath']:{k:x[k] for k in ('bytes','sha256')} for x in item['files']}
        require(len(expected) == len(item['files']), 'Duplicate preserved TEST row')
        preservation.append(tree(item['path'],expected))
    for row in bindings['native4'] + bindings['protectedProductPins']:
        rows.append(verify(row))
    source_check = read(bindings['existingSourceVerification'])
    for row in ([source_check['script'],source_check['buildScript'],source_check['manifest'],source_check['patch'],source_check['manifestReceipt']]
                + source_check['sourceInputs'] + source_check['generatedFiles']):
        rows.append(verify(row))
    generated_files = {row['relativePath']:{key:row[key] for key in ('bytes','sha256')} for row in source_check['generatedFiles']}
    generated_files['.source-manifest.sha256'] = {key:source_check['manifestReceipt'][key] for key in ('bytes','sha256')}
    source_tree = tree(source_check['generatedOutput'],generated_files)
    selected = read(bindings['sourcePins']); counts = bindings['testSourceCounts']
    require(selected['sourceFileCount'] == counts['sourceFiles'] and selected['sourceBytes'] == counts['sourceBytes']
            and len(selected['kotlinSources']) == counts['kotlin'] and len(selected['javaSources']) == counts['java']
            and selected['selectedCount'] == counts['selected'] and selected['expectedOwnedTestAnnotations'] == counts['declaredTestAnnotations']
            and len(selected['selectors']) == len(set(selected['selectors'])) == counts['selected'], 'Sealed current source/declaration/selection counts differ')
    for row in selected['kotlinSources'] + selected['javaSources'] + [selected['manifest'],selected['serviceRegistration']]:
        rows.append(verify(row))
    prior = read(selected['preservedPrior69Source'])
    require(selected['selectors'][:len(prior['selectors'])] == prior['selectors']
            and selected['selectors'][len(prior['selectors']):] == bindings['currentAddedSelectors'],
            'Current selector union must preserve every previous method and add only adopted R4 cases')
    adoption = read(bindings['toolbarAdoption'])
    for target in adoption['targets']:
        actual = verify(dict(path='/workspace/alldoc/'+target['path'],bytes=target['afterBytes'],sha256=target['afterSha256']))
        rows.append(actual)
    overlay = read(bindings['appProduction']['sourceOverlay'])
    require(overlay['toolbarCanonicalAdoption'] == bindings['toolbarAdoption'] and len(overlay['toolbarReplacements']) == 2,
            'Current product adoption/source overlay differs')
    for row in overlay['selectedSources']:
        rows.append(verify(row))
    scoped = read(bindings['scopedInputs']); stage_rows = [verify(row)for row in scoped['files']]
    canonical = read(bindings['canonicalCurrentAuthority'])
    for row in canonical['sourceCanonicalNow']:
        rows.append(verify(row))
    for row in bindings['execution']['guardRecipes']:
        rows.append(verify(row))
    return dict(protectedPins=rows,immutableUiClassTree=ui_tree,preservedOldAppTestTrees=preservation,
        scopedSources=dict(record=bindings['scopedInputs'],files=len(stage_rows),canonicalSha256=hashlib.sha256(json.dumps(stage_rows,sort_keys=True).encode()).hexdigest()),
        watch=[pin(path)for path in bindings['watchPaths']],immutableUiClassData=bindings['classData'],
        oldAppRoleUse='PRESERVATION_ONLY_NOT_NEW_APP_AUTHORITY',newAppSourceOverlay=bindings['appProduction']['sourceOverlay'],
        currentToolbarAdoption=bindings['toolbarAdoption'],existingVerifiedSvgSources=source_tree)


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


def resource_admission(args, bindings, command, phase):
    row = pin(args.resource_admission)
    require(row['sha256'] == args.resource_admission_sha256, 'Resource admission hash differs')
    resource = read(row)
    require(resource['decision'] == 'ACCEPT' and resource['scope'] == 'pdf-r4-app-test-compile-only' and
            resource['bindingsSha256'] == pin(HERE / 'BINDINGS.json')['sha256'] and
            resource['commandSha256'] == pin(HERE / 'ORDINARY-COMMAND.json')['sha256'] and
            resource['phase'] == str(phase), 'Fresh exact source/command/phase resource admission required')
    required = resource['additionalBytesRequired']
    require(set(required) == {'/workspace/alldoc', '/dev/shm'} and
            all(type(value) is int and value >= 0 for value in required.values()), 'Exact Root+SHM nonnegative byte ledgers required')
    observed = {path: shutil.disk_usage(path).free for path in required}
    require(all(observed[path] >= required[path] for path in required), 'Fresh available capacity below admitted additional ledger')
    definitions = bindings['memoryPlanningDefinition']
    verify(definitions['module']); verify(definitions['sourceCouncil'])
    full_rss = resource['fullCompileRssBytesRequired']
    require(type(full_rss) is int and full_rss > 0 and
            type(resource['additionalMemoryBytesRequired']) is int and
            resource['additionalMemoryBytesRequired'] >= full_rss + sum(required.values()),
            'Full NEW compile RSS plus both filesystem growth costs must be charged, without inherited APK bills')
    memory = memory_plan(resource)
    memory_receipt = emit(phase, 'MEMORY-PLAN.json', memory)
    require(memory['fits'], 'Fresh cgroup full compile cost exceeds clean non-SHM cache-aware memory plan')
    return dict(admission=row, additionalBytesRequired=required, availableBytes=observed,
                fullCompileRssBytesRequired=full_rss, memoryPlan=memory, memoryPlanReceipt=memory_receipt,
                memoryPlanningDefinition=definitions)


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
    modules = [row for row in inventory[0]['files'] if row['relativePath'].endswith('.kotlin_module')]
    require(modules and all(row['bytes'] > 0 for row in modules), 'Actual TEST Kotlin module metadata missing')
    require(all(any(row['relativePath'].endswith('.class') for row in root['files']) for root in inventory),
            'Both normal TEST compilers must produce class bytes')
    return dict(scope='ACTUAL_CLASS_AND_MODULE_FILE_BYTES_NOT_JUNIT_DEX_APK_OR_RUNTIME_QUALIFICATION', outputs=inventory,
                kotlinModuleFiles=modules, sourceExpectedTestDeclarations=bindings['testSourceCounts']['declaredTestAnnotations'],
                selectedMethods=read(bindings['sourcePins'])['selectors'], selectedMethodCount=bindings['testSourceCounts']['selected'],
                selectedMethodsExecuted=False, registrationQualification=None)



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
    require(acceptance['decision'] == 'ACCEPT' and acceptance['scope'] == 'pdf-r4-app-test-compile-only' and
            acceptance['bindings'] == pin(HERE / 'BINDINGS.json') and acceptance['command'] == pin(HERE / 'ORDINARY-COMMAND.json'),
            'Exact operations source council required')
    for row in acceptance['code']:
        verify(row)
    phase, checkout, app = Path(bindings['execution']['phase']), Path(bindings['execution']['checkout']), Path(bindings['appOutput'])
    require(command['bindings'] == pin(HERE / 'BINDINGS.json') and command['cwd'] == str(checkout) and
            command['argv'][-5:] == bindings['requestedTasks'], 'Command/binding/ordinary task differs')
    require(checkout.is_dir() and checkout.resolve(strict=True) == checkout and not phase.exists() and
            phase.parent.is_dir() and phase.parent.resolve(strict=True) == phase.parent,
            'Existing real checkout/physical parent/fresh phase required')
    result = dict(status='GUARD_REFUSAL', exitCode=None, apkProduced=False, runtimeVerified=False,
                  originalGradleExitCode=None, originalClosure=None,
                  sourceExpectedTestDeclarations=bindings['testSourceCounts']['declaredTestAnnotations'],
                  selectedMethodCount=bindings['testSourceCounts']['selected'],sourcePins=bindings['sourcePins'],appOriginMode='CURRENT_CLOSED_MATCHING_COMMAND')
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
            require(not app.exists(), 'Fresh NEW APP output root required; old cohort paths are not retargeted')
            qualify(bindings, False)
            prepare_stage(bindings, phase)
            before = qualify(bindings, True)
            before_pin = emit(phase, 'GUARDS-BEFORE.json', before)
            emit(phase, 'CLASSDATA-REUSE-BEFORE.json', dict(kind='IMMUTABLE_UI_REUSE_OLD_APP_PRESERVATION_ONLY',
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
            emit(phase, 'START.json', dict(phase=str(phase), bindings=pin(HERE / 'BINDINGS.json'), sourceOverlay=bindings['appProduction']['sourceOverlay'], argv=command['argv'], cwd=str(checkout), environment=command['environment'],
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
            mandatory = bindings['requestedTasks'] + [':app:generateDebugBuildConfig',
                ':app:generateDebugAndroidTestBuildConfig', bindings['appProduction']['proofTask']]
            graph_paths = {task['path'] for task in graph['tasks']}
            present_reuse = [name for name in bindings['reuseTasks'] if name in graph_paths]
            task_lines = {name: [line for line in lines if line.split()[:3] == ['>', 'Task', name]]
                          for name in mandatory + present_reuse}
            require(all(task_lines[name] == ['> Task ' + name] for name in mandatory), 'Fresh TEST compiler/BuildConfig actions required')
            require(all(task_lines[name] == ['> Task ' + name + ' SKIPPED'] for name in present_reuse),
                    'Present qualified producer must be explicitly disabled; not an UP-TO-DATE claim')
            reuse_status = {name: 'DISABLED_QUALIFIED_BYTE_REUSE' if name in graph_paths else 'NOT_IN_GRAPH'
                           for name in bindings['reuseTasks']}
            audits = {key: pin(phase / name) for key, name in dict(graph='FOCUSED-SOURCES.json',
                kotlin='FOCUSED-KOTLIN-SOURCES.json', java='FOCUSED-JAVA-SOURCES.json', argumentsAfter='EFFECTIVE-ARGUMENTS-AFTER.json',
                javaInputs='TEST-CURRENT-JAVA-INPUTS.json', javaAfter='TEST-CURRENT-JAVA-INPUTS-AFTER.json',
                javaOutputs='TEST-CURRENT-JAVA-OUTPUTS.json',
                testProfile='GENERATED-TEST-BUILDCONFIG-PROFILE.json').items()}
            observed = read(pin(phase / 'OBSERVED-CONSUMER-BINDINGS.json'))
            require(observed['targetApp']['normalFriends'] and observed['targetApp']['normalFriendsObserved'] is True,
                    'Actual public provider baseline missing')
            for key in ('graph', 'kotlin', 'java'):
                audit = read(audits[key])
                require(audit['sourcePins'] == bindings['sourcePins'] and audit['expectedOwnedTestAnnotations'] == bindings['testSourceCounts']['declaredTestAnnotations'] and
                        audit['selectedTestCount'] == bindings['testSourceCounts']['selected'] and
                        audit['generatedTestBuildConfig'] == observed['execution']['generatedTestBuildConfig'], 'Source/BuildConfig audits differ')
            new_app = read(pin(phase / 'IN-GRAPH-APP-CLASSDATA.json'))
            require(new_app['kind'] == 'IN_GRAPH_APP_CLASSDATA' and
                    new_app['status'] == 'PROVISIONAL_PRODUCER_OUTPUT_NOT_COMMAND_TERMINAL' and
                    new_app['phase'] == str(phase) and new_app['bindingsSha256'] == args.bindings_sha256 and
                    new_app['sourceOverlay'] == bindings['appProduction']['sourceOverlay'] and
                    new_app['appOutput'] == str(app) and new_app['test'] is None and new_app['apk'] is None and
                    new_app['runtime'] is None and new_app['gradleCommandPassed'] is None and
                    Path(new_app['actualAppCompileJar']['path']).is_relative_to(app), 'Current NEW APP proof boundary differs')
            verify(new_app['actualAppCompileJar']); verify(new_app['actualAppOwnR']); verify(new_app['actualAppRuntimeR'])
            tree(new_app['appDestination'], new_app['appFiles'])
            tree(new_app['appJavaDestination'], new_app['appJavaFiles'])
            require(observed['targetApp']['compileJar'] == new_app['actualAppCompileJar'], 'TEST friend target is not the produced NEW APP')
            test_profile = read(audits['testProfile'])
            require(test_profile['file'] == bindings['execution']['generatedTestBuildConfig'] ==
                    observed['execution']['generatedTestBuildConfig'] and test_profile['debug'] is True and
                    test_profile['readerTiming'] is True and test_profile['actualObservation'] ==
                    bindings['execution']['generatedTestBuildConfigObservation'], 'Exact generated TEST profile proof differs')
            java_entry, java_after = read(audits['javaInputs']), read(audits['javaAfter'])
            require(java_entry == java_after and java_entry['scope'] == 'NORMAL_JAVAC_TASK_CONFIGURATION_NOT_OS_ARGV' and
                    java_entry['task'] == ':app:compileDebugAndroidTestJavaWithJavac' and len(java_entry['sources']) == 4,
                    'Java source/classpath/task arguments changed or packet3+BuildConfig missing')
            for row in java_entry['sources']:
                require(row['exists'] is True and row['directory'] is False, 'Java input missing or not a file')
                verify(dict(path=row['physicalPath'], bytes=row['bytes'], sha256=row['sha256']))
            java_outputs = read(audits['javaOutputs'])
            require(java_outputs['exists'] is True and java_outputs['directory'] is True and java_outputs['files'] and
                    java_outputs['physicalPath'] == java_entry['destination'], 'Normal Java actual output directory differs')
            tree(java_outputs['physicalPath'], {row['relativePath']: {key: row[key] for key in ('bytes', 'sha256')}
                                               for row in java_outputs['files']})
            source_check = read(bindings['existingSourceVerification'])
            if source_check['task'] in graph_paths:
                source_task_lines = [line for line in lines if line.split()[:3] == ['>', 'Task', source_check['task']]]
                require(source_task_lines == ['> Task ' + source_check['task']] and
                        lines.count(source_check['exactSuccessWitness']) == 1 and
                        not any(source_check['rejectedRematerializationWitness'] in line for line in lines),
                        'Original source verification did not take proven existing-output return')
                source_before = read(pin(phase / 'EXISTING-SOURCE-VERIFICATION-BEFORE.json'))
                source_after = read(pin(phase / 'EXISTING-SOURCE-VERIFICATION-AFTER.json'))
                require(all(source_after[key] == value for key, value in source_before.items()),
                        'Existing generated source bytes differ around original verification Exec')
                result['sourceVerification'] = dict(status='EXECUTED_EXISTING_SOURCE_VERIFICATION',
                    before=pin(phase / 'EXISTING-SOURCE-VERIFICATION-BEFORE.json'),
                    after=pin(phase / 'EXISTING-SOURCE-VERIFICATION-AFTER.json'))
            else:
                result['sourceVerification'] = dict(status='NOT_IN_GRAPH')
            result.update(status='MATCHING_APP_TEST_CLASSES_COMPILED_NOT_APK_NOT_RUNTIME',
                appCompileJar=new_app['actualAppCompileJar'], immutableUiClassData=bindings['classData'],
                provisionalAppClassData=pin(phase / 'IN-GRAPH-APP-CLASSDATA.json'),
                testClassInventory=emit(phase, 'TEST-CLASS-FILES.json', test_inventory(bindings)),
                selectedMethods=read(bindings['sourcePins'])['selectors'], sourceAudits=audits,
                observedConsumerBindings=pin(phase / 'OBSERVED-CONSUMER-BINDINGS.json'),
                taskLines=task_lines, qualifiedUiProducerStatus=reuse_status, graph=pin(phase / 'TASK-GRAPH.json'))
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
            result['retainedOldAppAndUiClassDataPreserved'] = main_preserved
            result['driverExitCode'] = 0 if result['status'] == 'MATCHING_APP_TEST_CLASSES_COMPILED_NOT_APK_NOT_RUNTIME' else 1
            result_pin = None
            try:
                result_pin = emit(phase, 'RESULT.json', result)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                release_pin = emit(phase, 'LOCK-RELEASED.json', dict(released=True, result=result_pin, retainedOldAppAndUiClassDataPreserved=main_preserved))
    if result['status'] == 'MATCHING_APP_TEST_CLASSES_COMPILED_NOT_APK_NOT_RUNTIME':
        context = dict(schema=1,status='ACTUAL_MATCHING_APP_TEST_CLASSDATA_NOT_APK_NOT_RUNTIME',
            appOriginMode='CURRENT_CLOSED_MATCHING_COMMAND',sourcePins=bindings['sourcePins'],sourceInterface=bindings['sourceInterface'],
            bindings=pin(HERE/'BINDINGS.json'),rootResult=result_pin,rootTerminal=result['terminal'],rootGuardsAfter=result['guardsAfter'],rootRelease=release_pin,
            APP=dict(appProof=result['provisionalAppClassData'],actualCompileJar=new_app['actualAppCompileJar'],actualOwnR=new_app['actualAppOwnR'],
                actualRuntimeR=new_app['actualAppRuntimeR'],kotlinDestination=new_app['appDestination'],javaDestination=new_app['appJavaDestination'],
                module=new_app['appModuleMetadata'],sourceIdentity=new_app['sourceIdentity'],sourceOverlay=new_app['sourceOverlay'],
                diagnosticBuildConfig=new_app['diagnosticBuildConfig'],qaProfile=new_app['qaProfile'],wholeOriginCommandPassed=True,freshAppProductionCompleted=True),
            TEST=dict(sourceFiles=bindings['testSourceCounts']['sourceFiles'],sourceBytes=bindings['testSourceCounts']['sourceBytes'],
                sourceDeclaredTestAnnotations=bindings['testSourceCounts']['declaredTestAnnotations'],selectedMethods=bindings['testSourceCounts']['selected'],
                selectedAPP=read(bindings['sourcePins'])['selectedAppCount'],selectedUI=read(bindings['sourcePins'])['selectedUiCount'],
                selectedOwners=read(bindings['sourcePins'])['selectedOwnerCount'],classInventory=result['testClassInventory'],
                observedConsumerBindings=result['observedConsumerBindings'],compilerAudits=audits,selectedMethodsExecuted=False,registrationQualification=None),
            UI=dict(authority=bindings['classData'],tree=bindings['uiTree'],sourceReceipt=bindings['ui420']['sourceEvidence'],
                compileJar=bindings['uiRoles']['actualUiCompileJar'],module=bindings['uiRoles']['actualUiModuleMetadata'],ownR=bindings['uiRoles']['actualUiOwnR'],
                role='IMMUTABLE_UI_ONLY_NO_OLD_APP_AUTHORITY'),APK=None,SDK=None,JUnit=None,device=None,runtime=None,signing=None)
        context_pin = emit(phase,'MATCHING-CLASS-CONTEXT.json',context)
        catalogue = [pin(p)for p in sorted(phase.rglob('*'))if p.is_file() and p.name not in ('CLOSURE.json','CLASSDATA.json')]
        closure_pin = emit(phase,'CLOSURE.json',dict(status='CURRENT_MATCHING_COMPILE_CLOSED_PHASE_FILES_CATALOGUED',exitCode=0,
            result=result_pin,terminal=result['terminal'],guardsAfter=result['guardsAfter'],release=release_pin,matchingClassContext=context_pin,
            phaseFiles=catalogue,phaseFileCount=len(catalogue),excludedOwnFinalRecords=['CLOSURE.json','CLASSDATA.json'],
            sourcePins=bindings['sourcePins'],appOriginMode='CURRENT_CLOSED_MATCHING_COMMAND',sourceOnlyQualification=False))
        emit(phase,'CLASSDATA.json',dict(kind='CURRENT_CLOSED_MATCHING_CLASSDATA',appOriginMode='CURRENT_CLOSED_MATCHING_COMMAND',
            compileResult=result_pin,compileTerminal=result['terminal'],compileGuards=result['guardsAfter'],compileRelease=release_pin,
            compileClosure=closure_pin,matchingClassContext=context_pin,sourcePins=bindings['sourcePins'],appProof=result['provisionalAppClassData'],
            uiAuthority=bindings['classData'],uiTree=bindings['uiTree'],uiSourceReceipt=bindings['ui420']['sourceEvidence'],uiRoles=bindings['uiRoles']))
    return 0 if result['status'] == 'MATCHING_APP_TEST_CLASSES_COMPILED_NOT_APK_NOT_RUNTIME' else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bindings-sha256', required=True)
    parser.add_argument('--command-sha256', required=True)
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--resource-admission', type=Path, required=True)
    parser.add_argument('--resource-admission-sha256', required=True)
    raise SystemExit(run(parser.parse_args()))
