#!/usr/bin/env python3
"""Reviewed DATA controls only: owned Root files and synthetic child results; no process launch."""
import ast
import errno
import hashlib
import json
import os as real_os
from pathlib import Path
import signal
from subprocess import TimeoutExpired
import sys
import types

HERE = Path(__file__).resolve().parent
CORE = HERE.parent
PARENT = CORE.parent
SCRATCH = Path('/workspace/alldoc/.work/qualification/current71-staged-critical-data-20261204-01')
SOURCE = CORE / 'run-package.py'
SOURCE_SHA = '3d72900e58e15b2a1a38d1fb35af39702d7cd8a5d23f75a147080ae26349833d'
ORIGINAL_SHA = 'd23cfb5bdb156791ab0482ef9759eb10617271a1f27d0831081f2f8e55b00b6f'
PARENT_PINS_SHA = 'ed9ac047c0120fb7907063140c29f6e8dac5ea424a10d633fe9ab3f5822d7ed2'
ROOT_TOTAL_ENVELOPE = 327680


def check(ok, message):
    if not ok:
        raise AssertionError(message)


class OwnedOS:
    """Real owned-file allocation/readback, injected creation failure, and never-real signals."""
    def __init__(self):
        self.deny_creation = False
        self.denied = 0
        self.allocations = []
        self.synced = set()
        self.signals = []
        self.missing_process = False

    def __getattr__(self, name):
        return getattr(real_os, name)

    def open(self, path, flags, mode=0o777):
        path = Path(path)
        check(path.is_relative_to(SCRATCH), 'OS.open outside exclusive DATA scratch')
        if self.deny_creation and flags & real_os.O_CREAT:
            self.denied += 1
            raise OSError(errno.ENOSPC, 'INJECTED_NEW_FILE_CREATION_ENOSPC')
        return real_os.open(path, flags, mode)

    def posix_fallocate(self, fd, offset, size):
        real_os.posix_fallocate(fd, offset, size)
        self.allocations.append((fd, offset, size))

    def fsync(self, fd):
        real_os.fsync(fd)
        self.synced.add(fd)

    def killpg(self, pid, signum):
        check(pid == 2147483647, 'Only the synthetic child identity may be signalled')
        self.signals.append((pid, signum))
        if self.missing_process:
            raise ProcessLookupError('INJECTED_SYNTHETIC_PROCESS_ABSENT')


class SyntheticChild:
    pid = 2147483647

    def __init__(self, polls, waits, initial=None):
        self.polls, self.waits = list(polls), list(waits)
        self.returncode = initial
        self.poll_calls, self.wait_calls = 0, []

    def poll(self):
        self.poll_calls += 1
        value = self.polls.pop(0) if self.polls else self.returncode
        if isinstance(value, BaseException):
            raise value
        return value

    def wait(self, timeout=None):
        self.wait_calls.append(timeout)
        check(bool(self.waits), 'Unexpected extra synthetic wait')
        value = self.waits.pop(0)
        if isinstance(value, BaseException):
            raise value
        self.returncode = value
        return value


def main():
    check(not SCRATCH.exists(), 'ONE attempt only; DATA scratch already exists')
    check(len(sys.argv) == 1, 'No arbitrary inputs or commands')
    raw = SOURCE.read_bytes()
    check(hashlib.sha256(raw).hexdigest() == SOURCE_SHA, 'Production successor source pin differs')
    check(hashlib.sha256((PARENT/'run-package.py').read_bytes()).hexdigest() == ORIGINAL_SHA,
          'Original frozen driver differs')
    check(hashlib.sha256((PARENT/'PINS.json').read_bytes()).hexdigest() == PARENT_PINS_SHA,
          'Original ed9ac freeze differs')
    # Extract exact production definitions only. No top-level driver/BIND/qualifier/resource/lock code.
    tree = ast.parse(raw, filename=str(SOURCE))
    names = {'require', 'pin', 'CriticalRecords', 'read_critical', 'settle_child', 'lifecycle'}
    selected = [node for node in tree.body if
                isinstance(node, (ast.FunctionDef, ast.ClassDef)) and node.name in names or
                isinstance(node, ast.Assign) and any(isinstance(t, ast.Name) and t.id == 'SLOT_BYTES'
                                                    for t in node.targets)]
    check(len(selected) == 7, 'Unexpected production AST extraction boundary')
    owned_os = OwnedOS()
    namespace = {'Path': Path, 'hashlib': hashlib, 'json': json, 'os': owned_os, 'signal': signal,
                 'subprocess': types.SimpleNamespace(TimeoutExpired=TimeoutExpired),
                 'time': types.SimpleNamespace(monotonic=lambda: 0.0)}
    exec(compile(ast.Module(body=selected, type_ignores=[]), str(SOURCE), 'exec'), namespace)
    pin, decode = namespace['pin'], namespace['read_critical']
    inputs = [PARENT/'PINS.json', PARENT/'run-package.py', CORE/'PINS.json', SOURCE, Path(__file__), HERE/'PINS.json']
    before = [pin(path) for path in inputs]
    SCRATCH.mkdir(mode=0o700)
    results, records = [], None
    mutation = SCRATCH/'MUTATED-SLOT.bin'

    def case(name, body):
        try:
            evidence = body()
            results.append(dict(name=name, status='PASS', evidence=evidence))
        except Exception as error:
            results.append(dict(name=name, status='FAIL', error=type(error).__name__+': '+str(error)))

    def refused(call, message):
        try:
            call()
        except (RuntimeError, ValueError, UnicodeError) as error:
            return dict(refused=True, exception=type(error).__name__, reason=str(error)[:256])
        raise AssertionError(message)

    def physical():
        nonlocal records
        records = namespace['CriticalRecords'](SCRATCH/'slots', before[2], 'SYNTHETIC_DATA_ONLY')
        rows = []
        for name, capacity in namespace['SLOT_BYTES'].items():
            fd = records.fds[name]
            info = real_os.fstat(fd)
            check(info.st_size == capacity and info.st_blocks*512 >= capacity, 'Sparse/short slot')
            check(fd in owned_os.synced, 'Slot was not fsynced before event use')
            rows.append(dict(name=name, bytes=info.st_size, allocated=info.st_blocks*512))
        check(len(owned_os.allocations) == 4, 'All four physical allocation calls required')
        return dict(slots=rows, realOwnedAllocation=True, syntheticStage=True)

    def roundtrip():
        value = dict(status='SYNTHETIC_NONZERO_TERMINAL', exitCode=17, synthetic=True)
        row = records.write('terminal', value)
        check(decode(row) == value, 'Production frame roundtrip lost a nonzero status')
        return dict(pin=row, exitCode=17)

    def enospc():
        owned_os.deny_creation = True
        try:
            try:
                owned_os.open(SCRATCH/'MUST-NOT-EXIST', real_os.O_WRONLY|real_os.O_CREAT|real_os.O_EXCL)
            except OSError as error:
                check(error.errno == errno.ENOSPC, 'Wrong injected error')
            else:
                raise AssertionError('Creation injection did not fire')
            row = records.write('result', dict(status='SYNTHETIC_FAILURE', exitCode=1, synthetic=True))
            check(decode(row)['exitCode'] == 1, 'Allocated-FD write/readback lost failure')
            check(owned_os.denied == 1 and not (SCRATCH/'MUST-NOT-EXIST').exists(), 'Unexpected file creation')
            return dict(injectedCreationFailure=True, existingFdFramePersisted=row, actualFilesystemFull=False)
        finally:
            owned_os.deny_creation = False

    def overflow():
        path = SCRATCH/'slots/RESULT.json'
        original = path.read_bytes()
        evidence = refused(lambda: records._store('result', {'huge': 'x'*65536}), 'Oversize writer accepted')
        check(path.read_bytes() == original, 'Oversize refusal damaged the retained frame')
        return evidence

    def mutate(kind):
        data = bytearray((SCRATCH/'slots/TERMINAL.json').read_bytes())
        length = int.from_bytes(data[:8], 'big')
        if kind == 'truncated': data = data[:-1]
        elif kind == 'oversized': data += b'\0'
        elif kind == 'length': data[:8] = (len(data)+1).to_bytes(8, 'big')
        elif kind == 'checksum': data[8] ^= 1
        elif kind == 'padding': data[40+length] = 1
        elif kind == 'utf8':
            data[41] = 255
            data[8:40] = hashlib.sha256(data[40:40+length]).digest()
        else: raise AssertionError('Unknown mutation')
        with mutation.open('wb') as stream:
            stream.write(data); stream.flush(); real_os.fsync(stream.fileno())
        row = pin(mutation)  # fresh OUTER pin: controls exercise inner semantics, not stale hashes
        evidence = refused(lambda: decode(row), 'Malformed frame accepted')
        evidence.update(input=row, mutation=kind)
        return evidence

    def outer_pin():
        row = pin(SCRATCH/'slots/TERMINAL.json')
        row['sha256'] = '0'*64
        return refused(lambda: decode(row), 'Wrong outer pin accepted')

    def duplicate():
        path = SCRATCH/'slots/TERMINAL.json'; original = path.read_bytes()
        evidence = refused(lambda: records.write('terminal', {'status':'REPLACEMENT'}), 'Duplicate event accepted')
        check(path.read_bytes() == original, 'Duplicate refusal modified the first event')
        return evidence

    def child_control(polls, waits, expected, expected_signals, initial=None, missing=False):
        owned_os.signals = []; owned_os.missing_process = missing
        child = SyntheticChild(polls, waits, initial)
        try:
            actual = namespace['settle_child'](child)
        finally:
            owned_os.missing_process = False
        check(actual == expected and child.returncode == expected and child.poll() == expected,
              'Actual production finalizer did not recover the exact synthetic closed status')
        check([v for _,v in owned_os.signals] == expected_signals, 'Unexpected termination policy')
        check(not child.waits, 'Expected wait outcomes were not observed')
        return dict(returncode=actual, pollCalls=child.poll_calls, waits=child.wait_calls,
                    syntheticSignals=[v for _,v in owned_os.signals], actualProcessCreated=False)

    def interrupted_deadline():
        # Deterministic clock advances ONLY in fake waits. No sleep or real elapsed-time claim.
        clock = types.SimpleNamespace(now=0.0)
        signals = []
        original_time, original_kill = namespace['time'], owned_os.killpg
        class TimedChild(SyntheticChild):
            def __init__(self):
                super().__init__([None], [])
                self.timed_calls = 0
            def wait(self, timeout=None):
                self.wait_calls.append(timeout)
                if timeout is None:
                    self.returncode = -9
                    return -9
                check(self.timed_calls < 3, 'Original deadline was restarted')
                expected = [10.0,6.0,3.0][self.timed_calls]
                check(timeout == expected, 'Remaining wait budget did not decrease')
                clock.now += [4.0,3.0,3.0][self.timed_calls]
                self.timed_calls += 1
                raise InterruptedError('SYNTHETIC_TIMED_WAIT_INTERRUPTED')
        def record_signal(pid, signum):
            signals.append((signum,clock.now))
            original_kill(pid,signum)
        owned_os.signals = []
        owned_os.killpg = record_signal
        namespace['time'] = types.SimpleNamespace(monotonic=lambda: clock.now)
        child = TimedChild()
        try:
            code = namespace['settle_child'](child)
        finally:
            namespace['time'], owned_os.killpg = original_time, original_kill
        check(code == child.returncode == child.poll() == -9, 'Post-KILL nonzero code was lost')
        check(child.wait_calls == [10.0,6.0,3.0,None], 'Unexpected wait sequence')
        check(signals == [(signal.SIGTERM,0.0),(signal.SIGKILL,10.0)], 'KILL did not occur once at original deadline')
        return dict(waitTimeouts=child.wait_calls,syntheticSignals=signals,deadline=10.0,
                    sigkillCount=1,observedCode=code,fakeClock=True,actualSleep=False,actualProcessCreated=False)

    def lifecycle_control(which):
        # Exact production lifecycle guard; pinned metadata callbacks are synthetic in-memory maps.
        # No real keeper, APP checkpoint, lock, qualifier or APK is read.
        maps = {}
        def register(label, value):
            raw = json.dumps(value, sort_keys=True, separators=(',',':')).encode()
            row = dict(path='/SYNTHETIC-NOT-REAL/'+label, bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())
            maps[(row['path'],row['bytes'],row['sha256'])] = value
            return row
        def mapped_read(row):
            key = (row['path'],row['bytes'],row['sha256'])
            check(key in maps, 'Unexpected synthetic metadata lookup')
            value = maps[key]
            raw = json.dumps(value,sort_keys=True,separators=(',',':')).encode()
            check(len(raw)==row['bytes'] and hashlib.sha256(raw).hexdigest()==row['sha256'], 'Stale synthetic outer pin')
            return value
        def mapped_verify(row):
            mapped_read(row)
            return row
        stage = 'APP' if which == 'app_not_applicable' else 'TEST'
        checkpoint = None if stage=='APP' else register('checkpoint-A',dict(synthetic=True,identity='A'))
        foreign = register('checkpoint-B',dict(synthetic=True,identity='B'))
        class_data = register('classdata',dict(synthetic=True,cohort='SAME'))
        sources = register('sources',dict(synthetic=True,cohort='SAME'))
        recovery = register('recovery',dict(synthetic=True))
        allocation = register('allocation',dict(synthetic=True))
        manifest = register('manifest',dict(synthetic=True))
        keeper = register('keeper',dict(synthetic=True,notAnActualArtifact=True))
        receipt = dict(status='CLOSED_FAILED_OUTPUT_LIFECYCLE',released=True,errors=[],classData=class_data,
            sourcePins=sources,stage=stage,originalFailureRecovery=recovery,failedAllocation=allocation,
            appOutput='/SYNTHETIC-NOT-REAL/output',checkout='/SYNTHETIC-NOT-REAL/checkout',
            opaqueApkAndAdjacentSidecarsPreserved=True,derivedOverwriteLifecycleComplete=True,
            protectedInputsUnchanged=True,keeperPins=[keeper],manifest=manifest,
            appCheckpoint=foreign if which=='receipt_mismatch' else checkpoint,synthetic=True)
        receipt_pin = register('receipt',receipt)
        council = dict(decision='ACCEPT',scope='current71-failed-output-lifecycle',receipt=receipt_pin,
            classData=class_data,stage=stage,manifest=manifest,
            appCheckpoint=foreign if which=='council_mismatch' else checkpoint,synthetic=True)
        council_pin = register('council',council)
        bindings = dict(preStageCouncil=council_pin,preStageReceipt=receipt_pin,appCheckpoint=checkpoint,
            classDataPin=class_data,sourcePins=sources,execution=dict(stage=stage,checkout=receipt['checkout']),
            appOutput=receipt['appOutput'],failedOrigin=dict(recovery=recovery,allocation=allocation))
        namespace['read'], namespace['verify'] = mapped_read, mapped_verify
        binding_pin = register('bindings',bindings)
        if which in ('receipt_mismatch','council_mismatch'):
            evidence = refused(lambda: namespace['lifecycle'](bindings,binding_pin), 'Foreign checkpoint accepted')
            check('exact APP checkpoint' in evidence['reason'], 'Did not reach targeted checkpoint join')
            return dict(evidence, sameCohortRetained=True, freshOuterPins=True, actualArtifactRead=False)
        value = namespace['lifecycle'](bindings,binding_pin)
        check(value == dict(council=council_pin,receipt=receipt_pin,bindings=binding_pin), 'Positive lifecycle result differs')
        return dict(exactCheckpointMatch=True,stage=stage,syntheticOnly=True,actualArtifactRead=False)

    try:
        case('physical_allocation_fsync_readback', physical)
        check(records is not None, 'Physical allocation prerequisite failed')
        case('production_nonzero_frame_roundtrip', roundtrip)
        case('reserved_slot_refusal', lambda: refused(lambda: decode(pin(SCRATCH/'slots/PROCESS.json')), 'Reserved accepted'))
        case('preallocated_fd_survives_creation_enospc', enospc)
        case('oversize_writer_refusal_preserves_frame', overflow)
        for name, kind in [('truncated_refusal','truncated'), ('oversized_refusal','oversized'),
                           ('length_overflow_refusal','length'), ('checksum_refusal','checksum'),
                           ('padding_refusal','padding'), ('invalid_utf8_refusal','utf8')]:
            case(name, lambda kind=kind: mutate(kind))
        case('outer_pin_refusal', outer_pin)
        case('duplicate_event_refusal', duplicate)
        case('closed_nonzero_no_signal', lambda: child_control([7], [7], 7, [], initial=7))
        case('running_term_nonzero', lambda: child_control([None], [-15], -15, [signal.SIGTERM]))
        case('timeout_escalation_observes_sigkill', lambda: child_control([None], [TimeoutExpired('SYNTHETIC',10),-9], -9,
                                                                       [signal.SIGTERM,signal.SIGKILL]))
        case('poll_interrupted_recovery', lambda: child_control([InterruptedError(),None], [19], 19, [signal.SIGTERM]))
        case('timed_wait_interrupted_recovery', lambda: child_control([None], [InterruptedError(),23], 23, [signal.SIGTERM]))
        case('closed_wait_interrupted_recovery', lambda: child_control([13], [InterruptedError(),13], 13, [], initial=13))
        case('missing_process_still_observes_nonzero', lambda: child_control([None], [31], 31, [signal.SIGTERM], missing=True))
        case('eintr_one_monotonic_deadline', interrupted_deadline)
        case('test_lifecycle_exact_checkpoint', lambda: lifecycle_control('exact'))
        case('test_lifecycle_receipt_checkpoint_mismatch', lambda: lifecycle_control('receipt_mismatch'))
        case('test_lifecycle_council_checkpoint_mismatch', lambda: lifecycle_control('council_mismatch'))
        case('app_lifecycle_checkpoint_not_applicable', lambda: lifecycle_control('app_not_applicable'))
    finally:
        if records is not None: records.close()

    after = [pin(path) for path in inputs]
    check(before == after, 'Source input bookends differ')
    # Own roots only; no cgroup, /proc, free-space or shared-lock probe.
    unique = {}
    for directory in (HERE, SCRATCH):
        for path in [directory, *directory.rglob('*')]:
            check(not path.is_symlink(), 'Unexpected alias in owned DATA/source tree')
            info = path.stat(); unique[(info.st_dev,info.st_ino)] = info.st_blocks*512
    allocated = sum(unique.values())
    check(allocated+24576 <= ROOT_TOTAL_ENVELOPE, 'Source+DATA+remaining receipt envelope exceeded')
    failed = sum(r['status'] != 'PASS' for r in results)
    report = dict(status='PASS_DATA_CONTROLS_ONLY' if not failed else 'FAIL_DATA_CONTROLS_ONLY',
                  exitCode=1 if failed else 0, passed=len(results)-failed, failed=failed,
                  results=results, inputPinsBefore=before, inputPinsAfter=after, inputPinsUnchanged=True,
                  rootAllocatedBeforeFinalReceipt=allocated, rootEnvelopeBytes=ROOT_TOTAL_ENVELOPE,
                  argv=sys.argv, realOwnedRootAllocation=True, creationEnospcInjected=True,
                  actualFilesystemExhausted=False, actualSubprocesses=0, actualSignals=0,
                  apkAccess=False, sdk=False, jvm=False, sharedLockTouched=False,
                  qualifierInvoked=False, productionDriverImported=False, device=False)
    with (SCRATCH/'DATA-RESULT.json').open('x') as stream:
        json.dump(report, stream, indent=2); stream.write('\n'); stream.flush(); real_os.fsync(stream.fileno())
    print(json.dumps(dict(status=report['status'], passed=report['passed'], failed=failed,
                          report=pin(SCRATCH/'DATA-RESULT.json')), sort_keys=True))
    return report['exitCode']


if __name__ == '__main__':
    raise SystemExit(main())
