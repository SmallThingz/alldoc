"""Ordinary custody for one frozen TEST signer; no SDK metadata or APK parsing."""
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

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
ROOT = Path('/workspace/alldoc')
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
WORK = HERE / 'onepass-actual'
SIGNER = HERE / 'effective-focused11-test-signer.py'
METADATA = HERE / 'UNSIGNED-TEST-METADATA.json'
BINDINGS = ROOT / '.work/source-proposals/focused11-doubletap-test-consumer-20261203/BINDINGS.json'
SIGNER_SHA = '07d9775e947bc7efd53755d2ce836be0486c09fb542029808e2d461182fdd62c'
METADATA_SHA = 'b7261f89ac596768986fbca0a98b45c66fb9b627fb382feb1fe7928c58db6410'


def require(ok, message):
    if not ok:
        raise ValueError(message)


def pin(path):
    path = Path(path)
    with path.open('rb') as stream:
        info = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    live = path.stat()
    require((info.st_dev, info.st_ino, info.st_size, info.st_ctime_ns) ==
            (live.st_dev, live.st_ino, live.st_size, live.st_ctime_ns), f'Guard changed while hashing: {path}')
    return dict(path=str(path), bytes=info.st_size, sha256=digest)


def emit(name, value):
    with (HERE / name).open('x') as stream:
        json.dump(value, stream, indent=2)
        stream.write('\n')


def run():
    require(len(sys.argv) == 1, 'Use the one fixed TEST-only custody invocation')
    os.umask(0o077)
    with LOCK.open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        require(not any((HERE / name).exists() for name in
                        ('SIGN-START.json', 'SIGN-TERMINAL.json', 'SIGN-RESULT.json',
                         'SIGN-GUARDS-BEFORE.json', 'SIGN-GUARDS-AFTER.json', 'SIGN-LOCK-RELEASED.json'))
                and not (WORK / 'signed').exists() and not (WORK / 'sign-command.log').exists(),
                'Preserve the existing signing attempt; never rerun or overwrite it')
        signer_pin, metadata_pin, bindings_pin = pin(SIGNER), pin(METADATA), pin(BINDINGS)
        require(signer_pin['sha256'] == SIGNER_SHA and metadata_pin['sha256'] == METADATA_SHA
                and bindings_pin['sha256'] == '821d1b076128d1195d1326b4d04e20e915c05d9fab6954d30045cf68ff38e051',
                'Frozen signer, PASS metadata or current bindings changed')
        metadata, bindings = json.loads(METADATA.read_bytes()), json.loads(BINDINGS.read_bytes())
        require(metadata['status'] == 'PASS_FOCUSED11_UNSIGNED_TEST_METADATA'
                and metadata['actualNamespaceJUnitTests'] == 11
                and metadata['unsignedTest']['sha256'] == 'dca7e1b9e2b7b2bc29ce54be643aa86e67964a7aed85c9bd8a0187ab3b6cda68'
                and metadata['sourceCheckpoint'] == 'ed8e56dad9487e65b08fb040fa7b51fd7ea72eca'
                and metadata['retainedSignedApp'] == bindings['signedApp']
                and metadata['keepersAfter'] == bindings['signedKeepers']
                and metadata['custodyGuardPins'] == bindings['custodyGuards']
                and len(bindings['signedKeepers']) == 7 and len(bindings['archivedSignedKeepers']) == 2,
                'Require the accepted actual TEST PASS and current seven raw/two archive custody')
        expected = list(bindings['signedKeepers']) + list(bindings['custodyGuards'])
        # APP_SOURCE uses filesystem JNI rows; archive entries have a separate lib/ prefix.
        app_source_path = Path(bindings['appSourcePins']['path'])
        app_source_pin = pin(app_source_path)
        require(app_source_pin == bindings['appSourcePins'], 'APP source pin changed')
        app_source = json.loads(app_source_path.read_bytes())
        prefix = 'app/src/main/jniLibs/'
        native_rows = [row for row in app_source['files'] if row['relativePath'].startswith(prefix)]
        require(len(native_rows) == 4 and len({row['relativePath'] for row in native_rows}) == 4
                and len({row['target'] for row in native_rows}) == 4,
                'Require four unique APP_SOURCE JNI rows')
        archive_names = set()
        for row in native_rows:
            relative = row['relativePath'][len(prefix):]
            require(len(Path(relative).parts) == 2 and Path(relative).parts[0] == 'arm64-v8a',
                    'Require the retained arm64 JNI layout')
            archive_name = 'lib/' + relative
            expected_native = {key: row['expected'][key] for key in ('bytes', 'sha256')}
            require(archive_name in bindings['archiveNativePins']
                    and expected_native == bindings['archiveNativePins'][archive_name]
                    and row['target'] == str(Path(bindings['checkout']) / row['relativePath']),
                    'APP_SOURCE JNI target or archive/native4 identity differs')
            archive_names.add(archive_name)
            expected.append(dict(expected_native, path=row['target']))
        require(archive_names == set(bindings['archiveNativePins']), 'Exact native4 association differs')
        expected.append(app_source_pin)
        expected += [signer_pin, metadata_pin, bindings_pin, metadata['unsignedTest'], metadata['reserveRelease']]
        require(len(bindings['archiveNativePins']) == 4, 'Require the unchanged native4 hash guards')
        protected = [ROOT / name for name in (
            '.git/HEAD', '.git/index', 'README.md', 'docs/STATE.md', 'docs/UI_REFERENCE.md',
            'app/src/main/assets/diagrams/viz-global.js', 'native/render/QUALIFICATION.md',
            'app/src/main/java/app/smallthingz/alldoc/ui/ReaderUiTrace.kt',
            'scripts/native-ui-compile-trace.init.gradle')]

        def guards(validate):
            require(not any(os.path.lexists(path) for path in bindings['expectedAbsent']),
                    'Retired historical loose paths must remain absent')
            rows = {row['path']: pin(row['path']) for row in expected}
            if validate:
                require(all(rows[row['path']] == row for row in expected), 'Current guard pin differs')
            rows.update({str(path): pin(path) for path in protected})
            return rows

        before = guards(True)
        emit('SIGN-GUARDS-BEFORE.json', before)
        WORK.mkdir(mode=0o700, exist_ok=True)
        command = [sys.executable, '-B', str(SIGNER), str(WORK / 'signed')]
        emit('SIGN-START.json', dict(wrapperPid=os.getpid(), command=command, signer=signer_pin,
             metadata=metadata_pin, unsignedTest=metadata['unsignedTest'], sharedLock=str(LOCK),
             testOnly=True, appUnchanged=True, signedKeeperCount=7, archivedKeeperCount=2,
             guardCount=len(before), capacity=dict(rootFreeBytes=shutil.disk_usage(ROOT).free,
             ramFreeBytes=shutil.disk_usage(Path(bindings['checkout'])).free), capacityGuaranteed=False))
        outcome = dict(status='SIGN_FAILED', exitCode=None, signer=signer_pin, metadata=metadata_pin)
        launched = False
        matches = False
        try:
            started = time.monotonic()
            with (WORK / 'sign-command.log').open('xb') as log:
                with subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT,
                                      start_new_session=True, pass_fds=(lock.fileno(),)) as child:
                    launched = True
                    emit('SIGN-PROCESS.json', dict(launcherChildPid=child.pid,
                         launcherChildSession=os.getsid(child.pid), parentPid=os.getpid(),
                         javaSignerPidSampleRetained=False, processIdentityInferred=False))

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
                    emit('SIGN-TERMINAL.json', dict(launcherChildPid=child.pid, exitCode=code,
                         seconds=time.monotonic() - started, javaSignerPidSampleRetained=False,
                         processIdentityInferred=False))
                    outcome['exitCode'] = code
            require(code == 0, f'One signer invocation exited {code}')
            pair_path = WORK / 'signed/pair.json'
            pair = json.loads(pair_path.read_bytes())
            require(len(pair) == 1 and pair[0]['role'] == 'tests' and pair[0]['payloadEquality'] is True
                    and pair[0]['certificateSha256'] == metadata['certificateSha256']
                    and pair[0]['sourceSha256'] == metadata['unsignedTest']['sha256']
                    and pair[0]['apk']['path'] == str(WORK / 'signed/tests-signed.apk'),
                    'One successful TEST-only same-cert payload receipt required')
            outcome.update(status='SIGN_CLOSED', signPair=pin(pair_path))
        except (Exception, KeyboardInterrupt) as error:
            outcome['error'] = f'{type(error).__name__}: {error}'
        finally:
            try:
                after = guards(False)
                matches = after == before
                emit('SIGN-GUARDS-AFTER.json', dict(matches=matches, files=after))
                if not matches:
                    outcome['status'] = 'SIGN_GUARD_FAILURE'
            except Exception as error:
                outcome['status'] = 'SIGN_GUARD_FAILURE'
                outcome['guardError'] = f'{type(error).__name__}: {error}'
            outcome['signerLaunched'] = launched
            emit('SIGN-RESULT.json', outcome)
            fcntl.flock(lock, fcntl.LOCK_UN)
    # Fresh nonblocking readback is separate from releasing the original lock.
    released = dict(released=True, freshNonblockingLockAcquired=False,
                    guardMatches=matches)
    try:
        with LOCK.open('rb') as fresh:
            fcntl.flock(fresh, fcntl.LOCK_EX | fcntl.LOCK_NB)
            released['freshNonblockingLockAcquired'] = True
            fcntl.flock(fresh, fcntl.LOCK_UN)
    except OSError as error:
        released['error'] = f'{type(error).__name__}: {error}'
    emit('SIGN-LOCK-RELEASED.json', released)
    print(json.dumps(dict(status=outcome['status'], pair=str(WORK / 'signed/pair.json'), release=released)))
    return 0 if outcome['status'] == 'SIGN_CLOSED' and released['freshNonblockingLockAcquired'] else 1


if __name__ == '__main__':
    sys.exit(run())
