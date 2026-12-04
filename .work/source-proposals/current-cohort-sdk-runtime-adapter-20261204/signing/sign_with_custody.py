"""One maintained current-cohort SDK pair signer child; no compression or retirement."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
ROOT = Path('/workspace/alldoc')
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
WORK = None
SIGNER = HERE / 'sign_pair.py'
CURRENT_BASES = [
    dict(path='/workspace/alldoc/.work/qualification/selection-f8-app-signed-retained-01/target-signed.apk', bytes=34339064,
         sha256='4a7629a5933cdb771de644b17197673c0dc023f526af48f4c20dc143397d1599'),
    dict(path='/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01/tests-signed.apk', bytes=2452353,
         sha256='f109c09bf924164f47f9d7cf0b431eae2977d730c78b12f9981358621f364cac'),
]


def require(ok, message):
    if not ok:
        raise ValueError(message)


def read_pin(row):
    path = Path(row['path'])
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read()
        after = os.fstat(stream.fileno())
    identity = lambda st: (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns)
    require(identity(before) == identity(after) == identity(path.stat()), 'Receipt changed while reading')
    require(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256'], 'Receipt pin differs')
    return raw


def pin(path):
    path = Path(path)
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        after = os.fstat(stream.fileno())
    identity = lambda st: (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns)
    require(identity(before) == identity(after) == identity(path.stat()), 'Input changed while hashing: ' + str(path))
    return dict(path=str(path), bytes=before.st_size, sha256=digest)


def emit(name, value):
    path = WORK / name
    with path.open('x') as stream:
        json.dump(value, stream, indent=2)
        stream.write('\n')
    return pin(path)


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--bindings-sha256', required=True)
    parser.add_argument('--acceptance', required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--resource-admission', required=True)
    parser.add_argument('--resource-admission-sha256', required=True)
    args = parser.parse_args()
    global WORK
    binding_pin = pin(HERE / 'BINDINGS.json')
    require(binding_pin['sha256'] == args.bindings_sha256, 'Exact current-cohort SDK binding source required')
    bound = json.loads(read_pin(binding_pin))
    council_pin = pin(args.acceptance)
    require(council_pin['sha256'] == args.acceptance_sha256, 'Exact signer code council required')
    council = json.loads(read_pin(council_pin))
    require(council['decision'] == 'ACCEPT' and council['scope'] == 'current-cohort-sign-carry-source' and council['bindings'] == binding_pin, 'Bound signer source not accepted')
    require({row['path'] for row in council['code']} == {str(HERE/name) for name in ('sign_pair.py','sign_with_custody.py','produce_signed_carry.py')}, 'Exact signer/guard/carry code set required')
    for row in council['code']:
        read_pin(row)
    WORK = Path(bound['signWorkDirectory'])
    BINDING_SHA = args.bindings_sha256
    SIGNER_SHA = bound['signerSource']['sha256']
    require(all(isinstance(bound.get(k), dict) for k in ('unsignedMetadata','sdkResult','sdkTerminal','sdkRelease','sdkGuards','sdkClosure','alignmentResult','alignmentRelease','selectors','sdkInspectorSource')), 'UNBOUND actual current-cohort SDK signing inputs')
    os.umask(0o077)
    with LOCK.open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        require(not os.path.lexists(WORK), 'Preserve the existing signing attempt')
        binding_pin = pin(HERE / 'BINDINGS.json')
        require(binding_pin['sha256'] == BINDING_SHA, 'Bound source changed')
        bound = json.loads(read_pin(binding_pin))
        out = Path(bound['outputDirectory'])
        require(not os.path.lexists(out), 'Preserve signed output; one new attempt only')
        signer_pin = pin(SIGNER)
        require(signer_pin['sha256'] == SIGNER_SHA, 'Exact maintained signer source changed')
        admission_pin = pin(args.resource_admission)
        require(admission_pin['sha256'] == args.resource_admission_sha256, 'Operator resource receipt changed')
        admission = json.loads(read_pin(admission_pin))
        require(admission['decision'] == 'ACCEPT' and admission['scope'] == 'current-cohort-pair-signing' and admission['bindingsSha256'] == BINDING_SHA and admission['phase'] == str(WORK), 'Fresh exact current-cohort SDK signing resource admission required')
        required = admission['additionalBytesRequired']
        require(set(required) == {'/workspace/alldoc','/dev/shm'} and all(type(x) is int and x >= 0 for x in required.values()), 'Exact two-filesystem costs required')
        require(all(shutil.disk_usage(path).free >= value for path,value in required.items()), 'Actual free bytes below complete signed-pair cost')
        memory_current = int(Path('/sys/fs/cgroup/memory.current').read_text())
        memory_max = int(Path('/sys/fs/cgroup/memory.max').read_text())
        require(admission['memoryMaxBytes'] == memory_max and type(admission['additionalMemoryBytesRequired']) is int and admission['additionalMemoryBytesRequired'] >= 0 and memory_current + admission['additionalMemoryBytesRequired'] <= memory_max, 'Actual signing memory plan does not fit')
        expected = [binding_pin, signer_pin, pin(__file__), admission_pin, bound['helper'], bound['donor'],
                    bound['unsignedMetadata'], bound['sdkResult'], bound['sdkTerminal'], bound['sdkRelease'],
                    bound['sdkGuards'], bound['sdkClosure'], bound['alignmentResult'], bound['alignmentRelease'],
                    bound['cohortProfile'], bound['cohortProfileHelper'], bound['compiledSource'], bound['selectors'], bound['schema'], bound['sdkInspectorSource'], council_pin, *bound['toolPins'].values(),
                    *bound['unsignedRoles'].values(), *CURRENT_BASES]
        protected = [ROOT / name for name in (
            '.git/HEAD', '.git/index', 'README.md', 'docs/STATE.md', 'docs/UI_REFERENCE.md',
            'app/src/main/assets/diagrams/viz-global.js', 'native/render/QUALIFICATION.md',
            'app/src/main/java/app/smallthingz/alldoc/ui/ReaderUiTrace.kt',
            'scripts/native-ui-compile-trace.init.gradle')]

        def guards(validate):
            rows = {row['path']: pin(row['path']) for row in expected}
            if validate:
                require(all(rows[row['path']] == row for row in expected), 'Fixed input/source pin differs')
            rows.update({str(path): pin(path) for path in protected})
            return rows

        before = guards(True)
        WORK.mkdir(mode=0o700, exist_ok=False)
        emit('SIGN-GUARDS-BEFORE.json', before)
        command = [sys.executable, '-B', str(SIGNER), str(out)]
        child_env = dict(os.environ, ALLDOC_CURRENT_COHORT_SIGN_BINDINGS_SHA256=BINDING_SHA)
        emit('SIGN-START.json', dict(pid=os.getpid(), command=command, signer=signer_pin,
             bindings=binding_pin, metadata=bound['unsignedMetadata'], unsignedRoles=bound['unsignedRoles'],
             resourceAdmission=admission_pin, resourceAdmissionOwnedByOperator=True,
             capacityGuaranteedBySource=False, freeBytes=dict(root=shutil.disk_usage(ROOT).free,
             shm=shutil.disk_usage('/dev/shm').free), sharedLock=str(LOCK), alignedCopy=False))
        outcome = dict(status='SIGN_FAILED', exitCode=None, signer=signer_pin, bindings=binding_pin,
                       unsignedMetadata=bound['unsignedMetadata'], unsignedRoles=bound['unsignedRoles'])
        launched, matches = False, False
        try:
            started = time.monotonic()
            with (WORK / 'sign-command.log').open('xb') as log:
                with subprocess.Popen(command, env=child_env, stdout=log, stderr=subprocess.STDOUT,
                                      start_new_session=True, pass_fds=(lock.fileno(),)) as child:
                    launched = True
                    emit('SIGN-PROCESS.json', dict(childPid=child.pid, parentPid=os.getpid(),
                         childSession=os.getsid(child.pid), javaSignerIdentityInferred=False))

                    def forward(signum, frame):
                        if child.poll() is None:
                            try:
                                os.killpg(child.pid, signum)
                            except ProcessLookupError:
                                pass

                    handlers = {sig: signal.signal(sig, forward) for sig in (signal.SIGINT, signal.SIGTERM)}
                    try:
                        code = child.wait()
                    finally:
                        for sig, handler in handlers.items():
                            signal.signal(sig, handler)
                    outcome['terminal'] = emit('SIGN-TERMINAL.json', dict(childPid=child.pid, exitCode=code,
                         seconds=time.monotonic() - started, javaSignerIdentityInferred=False))
                    outcome['exitCode'] = code
            require(code == 0, 'One maintained signer child failed: ' + str(code))
            pair_pin = pin(out / 'pair.json')
            pair = json.loads(read_pin(pair_pin))
            require([row['role'] for row in pair] == ['target', 'tests'], 'Require both signed roles in fixed order')
            for row in pair:
                role = row['role']
                require(row['sourceSha256'] == bound['unsignedRoles'][role]['sha256']
                        and row['unsigned'] == bound['unsignedRoles'][role]
                        and row['certificateSha256'] == bound['expectedCertificateSha256']
                        and row['payloadEquality'] is True and row['fullZipPayloadEquality'] is True
                        and row['unsignedMetadata'] == bound['unsignedMetadata']
                        and row['alignmentResult'] == bound['alignmentResult']
                        and row['apk']['path'] == str(out / (role + '-signed.apk')),
                        'Exact same-cert full-payload pair receipt differs')
                actual = pin(row['apk']['path'])
                require(all(actual[key] == row['apk'][key] for key in ('path', 'bytes', 'sha256')), 'Signed output pin differs')
            outcome.update(status='SIGN_CLOSED', signPair=pair_pin)
        except (Exception, KeyboardInterrupt) as error:
            outcome['error'] = type(error).__name__ + ': ' + str(error)
        finally:
            try:
                after = guards(False)
                matches = after == before
                outcome['guardsAfter'] = emit('SIGN-GUARDS-AFTER.json', dict(matches=matches, files=after))
                if not matches:
                    outcome['status'] = 'SIGN_GUARD_FAILURE'
            except Exception as error:
                outcome['status'] = 'SIGN_GUARD_FAILURE'
                outcome['guardError'] = type(error).__name__ + ': ' + str(error)
            outcome['signerLaunched'] = launched
            result_pin = emit('SIGN-RESULT.json', outcome)
            fcntl.flock(lock, fcntl.LOCK_UN)
    released = dict(released=True, freshNonblockingLockAcquired=False, guardsMatch=matches, result=result_pin)
    try:
        with LOCK.open('rb') as fresh:
            fcntl.flock(fresh, fcntl.LOCK_EX | fcntl.LOCK_NB)
            released['freshNonblockingLockAcquired'] = True
            fcntl.flock(fresh, fcntl.LOCK_UN)
    except OSError as error:
        released['error'] = type(error).__name__ + ': ' + str(error)
    release_pin = emit('SIGN-LOCK-RELEASED.json', released)
    print(json.dumps(dict(status=outcome['status'], result=result_pin, release=release_pin)))
    return 0 if outcome['status'] == 'SIGN_CLOSED' and released['freshNonblockingLockAcquired'] else 1


if __name__ == '__main__':
    sys.exit(run())
