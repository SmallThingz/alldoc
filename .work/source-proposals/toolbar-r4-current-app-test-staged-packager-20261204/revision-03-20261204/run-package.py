#!/usr/bin/env python3
"""SOURCE-ONLY current71 staged unsigned packaging; exact closure and lifecycle bindings mandatory."""
import argparse
import fcntl
import hashlib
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


SCOPE = 'current71-staged-unsigned-packaging'
SLOT_BYTES = {'process': 16384, 'terminal': 16384, 'result': 65536, 'release': 16384}


class CriticalRecords:
    """Four preallocated framed records; exact byte pins and a fail-closed decoder."""
    def __init__(self, directory, binding_pin, stage):
        self.directory, self.fds, self.written = Path(directory), {}, set()
        require(self.directory.is_absolute() and str(self.directory).startswith('/workspace/alldoc/.work/qualification/') and
                self.directory.parent.resolve(strict=True) == self.directory.parent and not self.directory.exists(),
                'Fresh physical owned Root critical directory required')
        self.directory.mkdir(mode=0o700)
        try:
            for name, capacity in SLOT_BYTES.items():
                fd = os.open(self.directory/(name.upper()+'.json'), os.O_RDWR|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW, 0o600)
                self.fds[name] = fd
                os.posix_fallocate(fd, 0, capacity)
                require(os.fstat(fd).st_blocks*512 >= capacity, 'Critical record lacks physical allocation')
                self._store(name, dict(status='RESERVED_NOT_AN_EVENT', stage=stage, bindings=binding_pin))
            directory_fd = os.open(self.directory, os.O_RDONLY|os.O_DIRECTORY)
            try: os.fsync(directory_fd)
            finally: os.close(directory_fd)
            parent_fd = os.open(self.directory.parent, os.O_RDONLY|os.O_DIRECTORY)
            try: os.fsync(parent_fd)
            finally: os.close(parent_fd)
        except BaseException:
            self.close()
            raise

    def _store(self, name, value):
        raw = (json.dumps(value, sort_keys=True, separators=(',', ':'))+'\n').encode()
        capacity = SLOT_BYTES[name]
        require(len(raw)+40 <= capacity, 'Bounded critical record overflow')
        raw = len(raw).to_bytes(8,'big') + hashlib.sha256(raw).digest() + raw
        raw += b'\0'*(capacity-len(raw))
        offset = 0
        while offset < len(raw):
            count = os.pwrite(self.fds[name], raw[offset:], offset)
            require(count > 0, 'Short critical record write')
            offset += count
        os.fsync(self.fds[name])

    def write(self, name, value):
        require(name not in self.written, 'Critical event already persisted')
        self._store(name, value)
        self.written.add(name)
        path = self.directory/(name.upper()+'.json')
        actual = pin(path)
        descriptor, named = os.fstat(self.fds[name]), path.stat()
        require((descriptor.st_dev,descriptor.st_ino,descriptor.st_size,descriptor.st_nlink) ==
                (named.st_dev,named.st_ino,named.st_size,1), 'Critical descriptor/name identity differs')
        return actual

    def close(self):
        for fd in self.fds.values(): os.close(fd)
        self.fds.clear()


def read_critical(row):
    """Read one matched pinned buffer; reject torn/truncated/oversized/bad-padding frames."""
    path = Path(row['path'])
    require(path.is_file() and path.resolve(strict=True) == path and row['bytes'] in set(SLOT_BYTES.values()),
            'Exact bounded physical critical slot required')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno()); raw = stream.read(max(SLOT_BYTES.values())+1)
        after_fd = os.fstat(stream.fileno())
    after = path.stat()
    keys = ('st_dev','st_ino','st_size','st_mtime_ns','st_ctime_ns')
    require(all(getattr(before,k)==getattr(after_fd,k)==getattr(after,k) for k in keys) and
            len(raw)==row['bytes'] and hashlib.sha256(raw).hexdigest()==row['sha256'], 'Critical pinned buffer changed')
    size = int.from_bytes(raw[:8],'big')
    require(0 < size <= len(raw)-40 and hashlib.sha256(raw[40:40+size]).digest()==raw[8:40] and
            raw[40+size:] == b'\0'*(len(raw)-40-size), 'Invalid critical length/digest/padding')
    value = json.loads(raw[40:40+size].decode('utf-8'))
    require(isinstance(value,dict) and value.get('status') != 'RESERVED_NOT_AN_EVENT', 'Reserved/non-object slot is not an event')
    return value


def lifecycle(bindings, binding_pin):
    council_pin, receipt_pin = bindings['preStageCouncil'], bindings['preStageReceipt']
    council, receipt = read(council_pin), read(receipt_pin)
    if bindings['execution']['stage'] == 'TEST':
        checkpoint = bindings['appCheckpoint']
        require(checkpoint is not None and receipt.get('appCheckpoint') == checkpoint and
                council.get('appCheckpoint') == checkpoint,
                'TEST lifecycle receipt AND council must bind the exact APP checkpoint')
    require(council['decision'] == 'ACCEPT' and council['scope'] == 'current71-failed-output-lifecycle' and
            council['receipt'] == receipt_pin and council['classData'] == bindings['classDataPin'] and
            council['stage'] == bindings['execution']['stage'], 'Exact external lifecycle council association required')
    require(receipt['status'] == 'CLOSED_FAILED_OUTPUT_LIFECYCLE' and receipt['released'] is True and
            receipt['errors'] == [] and receipt['classData'] == bindings['classDataPin'] and
            receipt['sourcePins'] == bindings['sourcePins'] and receipt['stage'] == bindings['execution']['stage'] and
            receipt['originalFailureRecovery'] == bindings['failedOrigin']['recovery'] and
            receipt['failedAllocation'] == bindings['failedOrigin']['allocation'] and
            receipt['appOutput'] == bindings['appOutput'] and receipt['checkout'] == bindings['execution']['checkout'] and
            receipt['opaqueApkAndAdjacentSidecarsPreserved'] is True and
            receipt['derivedOverwriteLifecycleComplete'] is True and receipt['protectedInputsUnchanged'] is True,
            'Actual opaque preservation and complete pre-stage overwrite lifecycle required')
    for row in receipt['keeperPins']: verify(row)
    require(receipt['keeperPins'] and receipt['manifest'] == council['manifest'], 'Actual keeper/manifest association missing')
    verify(receipt['manifest'])
    # The separate procedure owns moves/restores/regeneration permission. This driver does none.
    return dict(council=council_pin, receipt=receipt_pin, bindings=binding_pin)


def closed_app(bindings):
    released = read_critical(bindings['appCheckpoint'])
    result = read_critical(released['result'])
    terminal = read_critical(released['terminal'])
    require(released['released'] is True and released['knownChildClosed'] is True and released['errors'] == [] and
            released['bulkRelease'] is not None and result['stage'] == 'APP' and result['exitCode'] == 0 and
            result['status'] == 'APP_UNSIGNED_ASSEMBLED_NOT_SIGNED_NOT_SDK_NOT_RUNTIME' and
            result['gradleExitCode'] == terminal['exitCode'] == 0 and result['terminal'] == released['terminal'] and
            result['classData'] == bindings['classData'] and result['sourcePins'] == bindings['sourcePins'],
            'Actual closed successful APP command, not a combined or failed-command PASS, required')
    bulk_release = read(released['bulkRelease'])
    guards = read(result['guardsAfter'])
    require(bulk_release['result'] == released['result'] and bulk_release['released'] is True and
            guards['matches'] is True and result['classBytesPreserved'] is True, 'Complete normal APP closure required')
    phase_result = read(result['phaseResult'])
    require(all(result.get(k)==v for k,v in phase_result.items()), 'Root/normal APP result contents differ')
    for key in ('context','contextAfter','appContext','appContextAfter'): verify(result[key])
    verify(result['app']); verify(result['appMetadata'])
    native = read(bindings['appNativeQualification'])
    native_council = read(bindings['appNativeQualificationCouncil'])
    require(native_council['decision'] == 'ACCEPT' and native_council['scope'] == 'current71-app-checkpoint-native-payload' and
            native_council['proof'] == bindings['appNativeQualification'] and
            native_council['appCheckpoint'] == bindings['appCheckpoint'] and
            native['status'] == 'QUALIFIED_UNSIGNED_APP_NATIVE4_PAYLOAD' and native['errors'] == [] and
            native['app'] == result['app'] and native['appMetadata'] == result['appMetadata'] and
            native['native4'] == bindings['native4'] and native['appCheckpoint'] == bindings['appCheckpoint'],
            'Actual maintained APP/native4 proof with exact independent association required')
    return dict(release=bindings['appCheckpoint'], result=released['result'], app=result['app'],
                appMetadata=result['appMetadata'], nativeQualification=bindings['appNativeQualification'])


def authenticate_lock(fd):
    """Named physical shared lock generation supplied by the current source contract."""
    descriptor, named = os.fstat(fd), os.lstat(LOCK)
    require(LOCK.resolve(strict=True) == LOCK and stat.S_ISREG(descriptor.st_mode) and
            stat.S_ISREG(named.st_mode) and descriptor.st_nlink == named.st_nlink == 1 and
            (descriptor.st_dev,descriptor.st_ino) == (named.st_dev,named.st_ino) == (26,952175),
            'Physical shared lock descriptor/name generation differs')
    return dict(path=str(LOCK),dev=descriptor.st_dev,ino=descriptor.st_ino,nlink=descriptor.st_nlink)


def settle_child(child):
    """Failure finalizer independent of telemetry. Retry interrupted observations, never the job."""
    def observed_poll():
        while True:
            try: return child.poll()
            except InterruptedError: continue
    def observed_wait(timeout=None):
        deadline = None if timeout is None else time.monotonic()+timeout
        while True:
            try:
                if deadline is None: return child.wait()
                return child.wait(timeout=max(0.0,deadline-time.monotonic()))
            except InterruptedError:
                if deadline is not None and time.monotonic() >= deadline:
                    raise subprocess.TimeoutExpired(getattr(child,'args','<existing-child>'),timeout)
    if observed_poll() is None:
        try: os.killpg(child.pid, signal.SIGTERM)
        except ProcessLookupError: pass
        try: return observed_wait(timeout=10)
        except subprocess.TimeoutExpired:
            try: os.killpg(child.pid, signal.SIGKILL)
            except ProcessLookupError: pass
    return observed_wait()



def resource(args, bindings, command, phase):
    row = argument_pin(args.resource_admission, args.resource_admission_sha256)
    data = read(row)
    require(data['decision'] == 'ACCEPT' and data['scope'] == SCOPE and data['stage'] == bindings['execution']['stage'] and
        data['phase'] == str(phase) and data['bindingsSha256'] == pin(args.bindings)['sha256'] and
        data['commandSha256'] == pin(args.command)['sha256'], 'Fresh exact packaging resource ledger required')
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
    require(type(data['criticalRootAllocatedBytesRequired']) is int and
        data['criticalRootAllocatedBytesRequired'] >= sum(SLOT_BYTES.values()) and
        full_rss == bindings['resourceRequirements']['fullPackagingRssBytesRequired'] and
        data['remainingGrowthComplete'] is True and data['retainedBaselineComplete'] is True and
        data['nativeRegenerationCopySets'] == bindings['resourceRequirements']['nativeRegenerationCopySets'] and
        data['nativeRegenerationCopySets'] in (2,3), 'Full stage regrowth and critical Root extents must be charged')
    memory = memory_plan(data)
    memory_receipt = emit(phase, 'MEMORY-PLAN.json', memory)
    require(memory['fits'], 'Fresh cgroup full cost exceeds the clean non-SHM cache-aware memory plan')
    require(set(data['chargedCostFamilies']) >= {'nativeCopySets', 'dexAndDesugar', 'unsignedApks',
        'retainedOutputs', 'temporaryFiles', 'metadataAndClassVerification',
        'criticalRootSlots', 'failedOutputPreservation', 'userAndProjectCaches', 'daemonLogs',
        'uiTransforms', 'allFourContextsAndGuards', 'partialWriteOverlapAndReserve'}, 'Full packaging cost families required')
    return dict(admission=row, observedAvailableBytes=available,
        observedMemoryCurrent=memory['memoryCurrentUsed'], memoryMaxBytes=memory['memoryMaxBytes'],
        memoryPlan=memory, memoryPlanReceipt=memory_receipt)


def run(args):
    binding_pin = argument_pin(args.bindings, args.bindings_sha256)
    command_pin = argument_pin(args.command, args.command_sha256)
    b, command = read(binding_pin), read(command_pin)
    council_pin = argument_pin(args.acceptance, args.acceptance_sha256)
    council = read(council_pin)
    require(council['decision'] == 'ACCEPT' and council['scope'] == SCOPE and
        council['bindings'] == binding_pin and council['command'] == command_pin, 'Exact staged source council required')
    require({row['path'] for row in council['code']} == set(b['execution']['codePaths']), 'Exact code set required')
    for row in council['code']: verify(row)
    stage = b['execution']['stage']
    require(stage in ('APP','TEST'), 'One explicit stage required')
    requested = [':app:assembleDebug' if stage == 'APP' else ':app:assembleDebugAndroidTest']
    checkout, phase, app = Path(b['execution']['checkout']), Path(b['execution']['phase']), Path(b['appOutput'])
    require(command['bindings'] == binding_pin and command['cwd'] == str(checkout) and
        command['stage'] == stage and command['argv'][-1:] == requested and
        checkout.resolve(strict=True) == checkout and not phase.exists(), 'Fresh exact singleton stage required')
    require(command['environment']['ALLDOC_PDF_R4_PACKAGE_APP_OUTPUT'] == str(app) and
        command['environment']['ALLDOC_NATIVE_UI_TRACE_DIR'] == str(phase), 'Stage output/trace differs')
    result = dict(status='GUARD_REFUSAL', stage=stage, exitCode=1, gradleExitCode=None, app=None, test=None,
        appMetadata=None, testMetadata=None, signed=False, sdkQualified=False, runtimeVerified=False,
        combinedGradlePass=False, bulkReceiptErrors=[])
    before = child = terminal = critical = app_checkpoint = None
    candidate = False
    result_pin = phase_result = phase_release = None
    critical_errors = []
    def failure(name, error):
        result['bulkReceiptErrors'].append(dict(name=name, error=(type(error).__name__+': '+str(error))[:2048]))
    def capture_terminal(code, start, process):
        nonlocal terminal
        result['gradleExitCode'] = code  # retained even if every subsequent writer fails
        if terminal is None:
            terminal = critical.write('terminal', dict(process, exitCode=code, seconds=time.monotonic()-start,
                stage=stage, bindings=binding_pin, observedFromActualChild=True, status='OBSERVED_CHILD_TERMINAL'))
            result['terminal'] = terminal
        return terminal
    with os.fdopen(os.open(LOCK,os.O_RDONLY|os.O_NOFOLLOW),'rb') as lock:
        authenticate_lock(lock.fileno())
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            result['lockIdentity'] = authenticate_lock(lock.fileno())
            require(not active_jvms(), 'Another Gradle/Kotlin JVM is active')
            # Admission precedes allocation; no child can exist before all critical extents are durable.
            phase.mkdir(mode=0o700)
            admitted = resource(args, b, command, phase)
            critical = CriticalRecords(b['execution']['criticalDirectory'], binding_pin, stage)
            emit(phase, 'LOCK.json', dict(pid=os.getpid(), acquired=True, mode='LOCK_EX|LOCK_NB'))
            lifecycle_pin = lifecycle(b, binding_pin)
            if stage == 'TEST': app_checkpoint = closed_app(b)
            for relative in (['outputs/apk/debug','outputs/apk/androidTest/debug'] if stage == 'APP' else ['outputs/apk/androidTest/debug']):
                output = app/relative
                require(not (output/'output-metadata.json').exists() and not any(output.glob('*.apk')),
                    'Failed role output must be preserved by the external exact lifecycle before overwrite')
            before = qualify(b)
            before_pin = emit(phase, 'GUARDS-BEFORE.json', before)
            emit(phase, 'CLASSDATA-REUSE-BEFORE.json', dict(kind='CLOSED_MATCHING_APP_TEST_CLASSES',
                bindingSha256=binding_pin['sha256'], compileResult=b['classData']['compileResult'],
                sourcePins=b['sourcePins'], qualifiedCurrentProtectedBytes=True, guards=before_pin))
            temporary = phase/'jvm-tmp'; temporary.mkdir(mode=0o700)
            require(command['environment']['TMPDIR'] == str(temporary) and
                command['environment']['JAVA_TOOL_OPTIONS'] == '-Djava.io.tmpdir='+str(temporary), 'Explicit SHM temporary required')
            emit(phase, 'START.json', dict(command=command_pin, acceptance=council_pin, resourceAdmission=admitted,
                stage=stage, lifecycle=lifecycle_pin, appCheckpoint=app_checkpoint,
                argv=command['argv'], environment=command['environment'], cwd=str(checkout), noSignedOrSdkOrRuntime=True))
            telemetry_row = verify(b['telemetry'])
            telemetry = runpy.run_path(telemetry_row['path'])['ResourceTelemetry']
            authenticate_lock(lock.fileno())
            start = time.monotonic()
            process = None
            with (phase/'command.log').open('xb') as log, telemetry(checkout, phase) as resources:
                with subprocess.Popen(command['argv'], cwd=checkout, env=command['environment'], stdout=log,
                    stderr=subprocess.STDOUT, start_new_session=True, pass_fds=(lock.fileno(),)) as child:
                    process = dict(pid=child.pid, session=os.getsid(child.pid), parentPid=os.getpid())
                    def forward(signum, _frame):
                        if child.poll() is None: os.killpg(child.pid, signum)
                    handlers = {sig: signal.signal(sig, forward) for sig in (signal.SIGINT,signal.SIGTERM)}
                    try:
                        critical.write('process', dict(process, stage=stage, bindings=binding_pin, status='ACTUAL_CHILD_STARTED'))
                        emit(phase, 'PROCESS.json', process)
                        code = resources.wait(child)
                    finally:
                        # Runs even when process/telemetry/bulk writes raise. Actual wait is independent.
                        code = settle_child(child)
                        try: capture_terminal(code, start, process)
                        finally:
                            for sig, handler in handlers.items(): signal.signal(sig, handler)
                    # Root actual terminal is fsynced before either of these operations.
                    emit(phase, 'ACTUAL-TERMINAL.json', dict(process, exitCode=code, rootTerminal=terminal))
                    resources.finish(child.pid, code)
            require(code == 0, 'Ordinary stage packaging failed')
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
                ([('APP','outputs/apk/debug')] if stage == 'APP' else [('TESTS','outputs/apk/androidTest/debug')])}
            if stage == 'APP':
                helper = verify(b['appMetadataHelper'])
                app_role = runpy.run_path(helper['path'])['ordinary_app_role'](metadata['APP'], str(app))
                result.update(app=app_role['app'], appMetadata=metadata['APP'])
            else:
                verify(app_checkpoint['app']); verify(app_checkpoint['appMetadata'])
                result.update(app=app_checkpoint['app'], appMetadata=app_checkpoint['appMetadata'],
                    test=ordinary_role(metadata['TESTS'],'app.smallthingz.alldoc.test','debugAndroidTest'),
                    testMetadata=metadata['TESTS'], appCheckpoint=app_checkpoint,
                    appByteEqualityAfterTest=True, pairMode='TWO_INDEPENDENT_CLOSED_COMMANDS')
            result.update(graph=pin(phase/'TASK-GRAPH.json'), context=pin(phase/'PACKAGING-COMPILER-CONTEXT.json'),
                contextAfter=pin(phase/'PACKAGING-COMPILER-CONTEXT-AFTER.json'),
                appContext=pin(phase/'APP-PACKAGING-COMPILER-CONTEXT.json'),
                appContextAfter=pin(phase/'APP-PACKAGING-COMPILER-CONTEXT-AFTER.json'),
                classData=b['classData'], sourcePins=b['sourcePins'], taskLines=outcomes,
                producerDisposition={name:'EXPLICIT_DISABLED' if name in paths else 'NOT_IN_GRAPH' for name in b['reuseTasks']})
            candidate = True
        except BaseException as error:
            result.update(status='ASSEMBLY_OR_PROOF_FAILURE', error=(type(error).__name__+': '+str(error))[:4096])
        finally:
            preserved = None
            try:
                if child is not None:
                    code = settle_child(child)
                    capture_terminal(code, start, process)
                if before is not None:
                    after = qualify(b); preserved = after == before and not active_jvms()
                    result['guardsAfter'] = emit(phase,'GUARDS-AFTER.json',dict(state=after,matches=preserved))
                    require(preserved, 'Full class/source/module/native/JVM bookends differ')
                if stage == 'TEST' and app_checkpoint is not None:
                    verify(app_checkpoint['app']); verify(app_checkpoint['appMetadata'])
                if candidate:
                    require(preserved is True and terminal is not None, 'Complete normal guards and observed terminal required')
                    result.update(status=('APP_UNSIGNED_ASSEMBLED_NOT_SIGNED_NOT_SDK_NOT_RUNTIME' if stage == 'APP' else
                        'STAGED_APP_TEST_UNSIGNED_APKS_ASSEMBLED_NOT_SIGNED_NOT_SDK_NOT_RUNTIME'),exitCode=0)
            except BaseException as error:
                result.update(status='GUARD_CLOSURE_FAILURE',exitCode=1,guardError=(type(error).__name__+': '+str(error))[:4096])
            result['classBytesPreserved'] = preserved
            try:
                phase_result = emit(phase,'RESULT.json',result)
            except BaseException as error:
                failure('RESULT.json',error)
                result.update(status='BULK_RECEIPT_CLOSURE_FAILURE',exitCode=1)
            try:
                if critical is not None:
                    result_pin = critical.write('result',dict(result, phaseResult=phase_result, bindings=binding_pin, command=command_pin))
            except BaseException as error:
                critical_errors.append(type(error).__name__+': '+str(error))
            finally:
                # Authenticate again, but an error must never prevent unlocking the actual held descriptor.
                try: authenticate_lock(lock.fileno())
                except BaseException as error: critical_errors.append((type(error).__name__+': '+str(error))[:2048])
                # Actual unlock occurs after child closure/guard/result attempts, never inferred from an emit.
                fcntl.flock(lock, fcntl.LOCK_UN)
                try:
                    phase_release = emit(phase,'LOCK-RELEASED.json',dict(released=True,result=result_pin,
                        phaseResult=phase_result,terminal=terminal,classBytesPreserved=preserved))
                except BaseException as error: failure('LOCK-RELEASED.json',error)
                try:
                    if critical is not None:
                        critical.write('release',dict(released=True,result=result_pin,terminal=terminal,
                            bulkRelease=phase_release,knownChildClosed=(child is None or child.poll() is not None),
                            errors=result['bulkReceiptErrors']+critical_errors,stage=stage,status='ACTUAL_STAGE_UNLOCK_RECORDED'))
                finally:
                    if critical is not None: critical.close()
    return result['exitCode'] if phase_release is not None and not critical_errors else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bindings',type=Path,required=True)
    parser.add_argument('--bindings-sha256',required=True)
    parser.add_argument('--command',type=Path,required=True)
    parser.add_argument('--command-sha256',required=True)
    parser.add_argument('--acceptance',type=Path,required=True)
    parser.add_argument('--acceptance-sha256',required=True)
    parser.add_argument('--resource-admission',type=Path,required=True)
    parser.add_argument('--resource-admission-sha256',required=True)
    raise SystemExit(run(parser.parse_args()))
