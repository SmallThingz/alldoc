#!/usr/bin/env python3
"""Main-only parent input observation followed by one unchanged signed39 collector."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import types

COLLECTOR_BYTES = 38708
COLLECTOR_SHA = '4b680c4c73e424c1d785ec819c7f7c6ab12c5705b9b9a393caf7180897483c3b'
FIXTURE_BYTES = 6808
FIXTURE_SHA = '55985d3d0352a5f3d5b6a6e5efd7b4e2c2225ba58021978bee65a16d17680c88'
SELECTOR = 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest#opaqueDisabledStatusKeepsReadableFirstPaintAfterInterruptedEnabledTransition'
RD_TMP = Path('/home/a/.tmp/alldoc')


def matched_bytes(path, size, digest):
    path = Path(path)
    if not path.is_absolute() or not path.is_file():
        raise RuntimeError('Pinned absolute file required')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read(size + 1)
        after = os.fstat(stream.fileno())
    named = path.stat()
    fields = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    if (not all(getattr(before, k) == getattr(after, k) == getattr(named, k) for k in fields)
            or len(raw) != size or hashlib.sha256(raw).hexdigest() != digest):
        raise RuntimeError('Pinned file changed or differs')
    return raw


def observed_binding(collector, text):
    require = collector.require
    for key, value in {'FocusedDisplayId:': '0', 'TouchStatesByDisplay:': '<no displays touched>',
                       'CursorStatesByDisplay:': '<no displays touched by cursor>',
                       'Current Window with Pointer Capture:': 'None', 'PendingEvent:': '<none>'}.items():
        require(collector.field_rows(text, key) == [value], 'Parent input quiet/display contract differs')
    apps = text.split('FocusedApplications:', 1)[1].split('FocusedWindows:', 1)[0]
    windows = text.split('FocusedWindows:', 1)[1].split('FocusRequests:', 1)[0]
    applications = re.findall(r"displayId=(\d+), name='([^']+)'", apps)
    focused = re.findall(r"displayId=(\d+), name='([^']+)'", windows)
    require(len(applications) == len(focused) == 1 and applications[0][0] == focused[0][0] == '0',
            'Parent requires one display0 focused application/window')
    activity, full_window = applications[0][1], focused[0][1]
    task = re.search(r' t([1-9][0-9]*)\}$', activity)
    require(task is not None, 'Parent activity has no exact task ID')
    token = full_window.split(maxsplit=1)[0]
    binding = collector.bind_external_caller(activity, token, int(task[1]))
    collector.require_single_caller_window(text, activity, full_window)
    require(collector.display0_viewport(text) == collector.PORTRAIT_VIEWPORT,
            'Parent viewport differs from the frozen portrait contract')
    return binding


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('adb_path')
    parser.add_argument('serial')
    parser.add_argument('--collector', required=True, type=Path)
    parser.add_argument('--fixture-admission', required=True, type=Path)
    parser.add_argument('--expected-lease', required=True, help='Exact nonsecret native lease JSON, never claim token')
    args = parser.parse_args()
    os.umask(0o077)
    root = None
    stage = 'PINNED_PREFLIGHT'
    result = dict(selector=SELECTOR, observerPassed=False, collectorLaunchAttempted=False,
                  collectorProcessStarted=False, collectorExitCode=None, instrumentationDispatched=None,
                  parentLeaseReadPassed=False, parentLeaseValuesRetained=False, claimsChanged=False,
                  errors=[], status='PARENT_REFUSAL')
    code = 1
    try:
        raw = matched_bytes(args.collector, COLLECTOR_BYTES, COLLECTOR_SHA)
        matched_bytes(args.fixture_admission, FIXTURE_BYTES, FIXTURE_SHA)
        collector = types.ModuleType('reviewed_signed39_collector_not_main')
        collector.__file__ = str(args.collector)
        exec(compile(raw, str(args.collector), 'exec'), collector.__dict__)
        expected = collector.strict_json(args.expected_lease)
        collector.validate_expected_lease(expected)
        collector.fixture_receipt(args.fixture_admission, FIXTURE_SHA)
        collector.require(Path(args.adb_path).is_absolute() and Path(args.adb_path).is_file(),
                          'Main existing absolute ADB required')
        collector.require(re.fullmatch(r'[A-Za-z0-9_-]+', args.serial), 'Main existing serial required')
        collector.require(RD_TMP.is_dir() and not RD_TMP.is_symlink(), 'Main existing owned RD.tmp required')
        root = Path(tempfile.mkdtemp(prefix='parent-observer-', dir=RD_TMP))
        stage = 'FRESH_BROKER_READ_BEFORE_ANY_ADB'
        request = (json.dumps(collector.LEASE_REQUEST, separators=(',', ':')) + '\n').encode()
        broker = subprocess.run([collector.LEASE_CLI, '--actor', collector.LEASE_ACTOR], input=request,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
        collector.validate_live_lease(expected, broker.returncode, broker.stdout, broker.stderr)
        result['parentLeaseReadPassed'] = True
        del broker  # No raw broker response, lease object or real lease-bearing argv is persisted by parent.
        stage = 'ONE_READONLY_INPUT_OBSERVATION'
        adb_argv = [args.adb_path, '-H', '127.0.0.1', '-P', '5037', '-s', args.serial,
                    'shell', 'dumpsys', 'input']
        with (root / 'input.stdout').open('xb') as out, (root / 'input.stderr').open('xb') as err:
            observed = subprocess.run(adb_argv, stdout=out, stderr=err, check=False)
        result['inputCommand'] = dict(argv=adb_argv, exitCode=observed.returncode)
        input_raw, input_error = (root / 'input.stdout').read_bytes(), (root / 'input.stderr').read_bytes()
        collector.require(observed.returncode == 0 and input_raw and not input_error, 'Parent input read incomplete')
        stage = 'FROZEN_INPUT_BINDING_PARSERS'
        activity, token, task = observed_binding(collector, input_raw.decode('utf-8', 'strict'))
        result.update(observerPassed=True, caller=activity, windowToken=token, callerTask=task)
        stage = 'EXACT_CHILD_PREFLIGHT'
        matched_bytes(args.collector, COLLECTOR_BYTES, COLLECTOR_SHA)
        matched_bytes(args.fixture_admission, FIXTURE_BYTES, FIXTURE_SHA)
        argv = [sys.executable, '-B', str(args.collector), args.adb_path, args.serial, SELECTOR,
                '--expected-caller', activity, '--expected-window', token, '--caller-task', str(task),
                '--expected-lease', args.expected_lease, '--fixture-admission', str(args.fixture_admission),
                '--fixture-admission-sha', FIXTURE_SHA]
        redacted = argv.copy()
        redacted[redacted.index('--expected-lease') + 1] = '<EXPECTED_LEASE_NOT_RETAINED_BY_PARENT>'
        result['collectorArgvRedacted'] = redacted
        stage = 'SOLE_COLLECTOR_CHILD'
        result['collectorLaunchAttempted'] = True
        with (root / 'collector.stdout').open('xb') as out, (root / 'collector.stderr').open('xb') as err:
            with subprocess.Popen(argv, stdout=out, stderr=err) as child:
                result['collectorProcessStarted'] = True
                result['collectorPid'] = child.pid
                code = child.wait()
        result.update(collectorExitCode=code, status='COLLECTOR_EXITED_NOT_PARENT_JUNIT_QUALIFICATION')
    except Exception as error:
        result['errors'].append(dict(stage=stage, type=type(error).__name__))  # Never serialize input/lease/broker errors.
        code = 1
    finally:
        if root is not None:
            (root / 'RESULT.json').write_text(json.dumps(result, indent=2) + '\n')
            hashes = [hashlib.sha256(p.read_bytes()).hexdigest() + '  ' + p.name
                      for p in sorted(root.iterdir()) if p.is_file() and p.name != 'SHA256SUMS']
            (root / 'SHA256SUMS').write_text('\n'.join(hashes) + '\n')
        print(json.dumps(dict(parentObserver=str(root) if root else None, status=result['status'],
                              collectorExitCode=result['collectorExitCode'], errors=result['errors'])), flush=True)
    return code


if __name__ == '__main__':
    raise SystemExit(main())
