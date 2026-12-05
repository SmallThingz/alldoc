#!/usr/bin/env python3
"""Independent direct SDK producer; no operation occurs without exact actual bindings."""
from pathlib import Path
import argparse
import fcntl
import hashlib
import json
import os
import runpy
import signal
import stat
import subprocess
import sys
import time
import types
import zipfile

import sdk_recipes as r

SLOTS = {'PROCESS': 16384, 'TERMINAL': 16384, 'RESULT': 65536, 'RELEASE': 16384}
STAGES = ('APP', 'TEST', 'INSPECT_UNSIGNED', 'SIGN', 'INSPECT_SIGNED')
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
require = r.need


def lock_guard(fd, spec):
    for node in (LOCK.lstat(), os.fstat(fd)):
        require(stat.S_ISREG(node.st_mode)
                and dict(dev=node.st_dev, ino=node.st_ino, mode=stat.S_IMODE(node.st_mode),
                         nlink=node.st_nlink, uid=node.st_uid, gid=node.st_gid) == spec,
                "Existing EXNB lock generation drifted")


def java_prefix(binding, phase):
    caps = binding['bill']['jvm']
    return [binding['tools']['java']['path'], '-XX:-UsePerfData',
            '-Xmx' + str(caps['heapBytes']),
            '-XX:MaxMetaspaceSize=' + str(caps['metaspaceBytes']),
            '-XX:ReservedCodeCacheSize=' + str(caps['codeCacheBytes']),
            '-XX:MaxDirectMemorySize=' + str(caps['directBytes']),
            '-Djava.io.tmpdir=' + str(phase / 'tmp')]


def frame(path, value, size):
    data = json.dumps(value, sort_keys=True, separators=(',', ':')).encode()
    r.need(0 < len(data) <= size - 40, 'Critical frame overflow')
    raw = len(data).to_bytes(8, 'big') + hashlib.sha256(data).digest() + data
    raw += b'\0' * (size - len(raw))
    with Path(path).open('r+b', buffering=0) as f:
        r.need(os.fstat(f.fileno()).st_size == size, 'Reserved frame size changed')
        f.write(raw)
        f.flush()
        os.fsync(f.fileno())
    return r.pin(path)


def read_frame(row):
    data = r.read_bytes(row, 65536)
    r.need(len(data) in SLOTS.values(), 'Critical slot size')
    size = int.from_bytes(data[:8], 'big')
    r.need(0 < size <= len(data) - 40 and hashlib.sha256(data[40:40+size]).digest() == data[8:40]
           and data[40+size:] == b'\0' * (len(data)-40-size), 'Torn/invalid critical frame')
    value = json.loads(data[40:40+size])
    r.need(isinstance(value, dict) and value.get('status') != 'RESERVED_NOT_AN_EVENT',
           'Reserved/nonobject critical record')
    return value


def reserve(directory):
    directory.mkdir(mode=0o700)
    for name, size in SLOTS.items():
        fd = os.open(directory / (name + '.frame'), os.O_CREAT | os.O_EXCL | os.O_RDWR, 0o600)
        try:
            os.posix_fallocate(fd, 0, size)
            os.fsync(fd)
        finally:
            os.close(fd)
        frame(directory / (name + '.frame'), {'status': 'RESERVED_NOT_AN_EVENT'}, size)


def closed_stage(binding, expected_stage, cohort):
    result = read_frame(binding['result'])
    terminal = read_frame(binding['terminal'])
    release = read_frame(binding['release'])
    r.need(result['kind'] == r.KIND and result['stage'] == expected_stage and result['exitCode'] == 0
           and result['cohort'] == cohort and result['terminal'] == binding['terminal']
           and result['normalGradleProducer'] is False, 'Direct predecessor stage mismatch')
    r.need(terminal['status'] == 'OBSERVED_DIRECT_DRIVER_TERMINAL' and terminal['exitCode'] == 0
           and terminal['driverPid'] == result['driverPid'] and terminal['stage'] == expected_stage,
           'Direct predecessor terminal mismatch')
    r.need(release['released'] is True and release['result'] == binding['result']
           and release['terminal'] == binding['terminal'] and release['errors'] == [],
           'Direct predecessor release mismatch')
    r.need(terminal['bindings'] == result['bindings'] and terminal['command'] == result['command']
           and release['stage'] == expected_stage and release['driverPid'] == result['driverPid'],
           'Direct predecessor lifecycle identity differs')
    r.collection(binding['collection'], binding['mapping'],
                 dict(driverPid=result['driverPid'], driverExitCode=0, stage=expected_stage,
                      bindings=result['bindings'], command=result['command'],
                      terminalParentPid=terminal['operatorPid']))
    context = r.read(result['context'])
    r.need(context['cohort'] == cohort and context['stage'] == expected_stage, 'Stage context differs')
    return result, context


def load_recipe(row):
    raw = r.read_bytes(row)
    namespace = {'__name__': 'direct_sdk_pinned_recipe', '__file__': row['path']}
    exec(compile(raw, row['path'], 'exec'), namespace)
    r.verify(row)
    return namespace


class Commands:
    def __init__(self, phase, deadline, environment, process_frame, lock_check):
        self.phase = phase
        self.deadline = deadline
        self.environment = environment
        self.process_frame = process_frame
        self.rows = []
        self.lock_check = lock_check

    def run(self, argv):
        stem = 'command-' + str(len(self.rows)+1).zfill(2)
        stdout = self.phase / (stem + '.stdout')
        stderr = self.phase / (stem + '.stderr')
        start = time.monotonic()
        r.need(start < self.deadline, 'Whole direct stage deadline already elapsed')
        child = None
        code = None
        with stdout.open('xb') as out, stderr.open('xb') as err:
            self.lock_check()
            child = subprocess.Popen(argv, cwd=self.phase, env=self.environment,
                                     stdout=out, stderr=err, start_new_session=True)
            try:
                # The child is already covered by finally before this fallible emit.
                frame(self.process_frame, dict(status='ACTUAL_DIRECT_TOOL_STARTED', pid=child.pid,
                      session=child.pid, parentPid=os.getpid(), operatorPid=os.getppid(),
                      argv=argv, startedMonotonic=start), SLOTS['PROCESS'])
                code = child.wait(timeout=max(0, self.deadline-time.monotonic()))
            except subprocess.TimeoutExpired:
                if child.poll() is None:
                    try:
                        os.killpg(child.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                code = child.wait()
                raise
            finally:
                if child.poll() is None:
                    try:
                        os.killpg(child.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                code = child.wait()
                out.flush(); err.flush()
                os.fsync(out.fileno()); os.fsync(err.fileno())
                row = dict(argv=argv, pid=child.pid, parentPid=os.getpid(), exitCode=code,
                           seconds=time.monotonic()-start, stdout=r.pin(stdout), stderr=r.pin(stderr))
                self.rows.append(row)
                r.emit(self.phase / (stem + '.json'), row)
                self.lock_check()
        r.need(code == 0, 'Actual tool failed; raw diagnostics retained: ' + stem)
        return stdout.read_text(errors='replace')


def resource_role(binding, role, cohort):
    item = binding['resources'][role]
    r.need(item['mode'] == 'QUALIFIED_CURRENT_LINKED_PACKAGE',
           'Only reviewed exact resource-package reuse is implemented; no inferred AAPT rebuild')
    proof = r.read(item['currentOriginAssociation'])
    role_r = binding['program']['runtimeR' if role == 'APP' else 'testOwnR']
    r.need(proof['kind'] == 'CURRENT_LINKED_RESOURCE_ASSET_JAVARES_ASSOCIATION'
           and proof['cohort'] == binding['cohort'] and proof['role'] == role
           and proof['package'] == item['package'] and proof['runtimeR'] == role_r
           and proof['manifest'] == item['manifest'] and proof['assets'] == item['assets']
           and proof['javaResources'] == item['javaResources'], 'Resource/source/R/member association differs')
    r.source_rows(proof['currentInputRows'])
    r.need(proof['completeRuntimeGraph'] == binding['runtime'][role]['graph'],
           'Resource runtime graph closure differs')
    r.need(proof['runtimeOriginManifest'] == binding['runtime'][role][
        'externalJoin' if role == 'APP' else 'externalDelta'], 'Resource external origin manifest differs')
    inventory = r.zip_inventory(item['package'], binding['program']['maxContainerBytes'])
    r.need({n:{k:v[k] for k in ('bytes','sha256')} for n,v in inventory.items()} == proof['packageMembers'],
           'Complete resource package member identity differs')
    r.verify(item['package']); r.verify(item['manifest'])
    return item


def unsigned(binding, role, c, phase, commands):
    if role == 'TEST':
        _, app = closed_stage(binding['predecessors']['APP'], 'APP', binding['cohort'])
        r.need(app['role'] == 'APP', 'Actual APP checkpoint required')
    origins, shared = r.runtime_origins(binding['runtime'], role)
    # Both actual graph collections use explicit genuine record mappings, never an assumed platform schema.
    graph = binding['runtime'][role]
    r.collection(graph['collection'], graph['collectionMapping'], graph['collectedExpected'])
    r.need(graph['collectedExpected']['graph'] == graph['graph']
           and graph['collectedExpected']['driverExitCode'] == 0, 'Actual graph closure exit/identity required')
    program = r.program_jar(phase / 'program.jar', c, role, origins, binding['program'])
    dex = phase / 'dex'
    dex.mkdir()
    tools = binding['tools']
    argv = java_prefix(binding, phase) + ['-cp', tools['d8Jar']['path'],
            'com.android.tools.r8.D8', '--debug', '--min-api', '28', '--output', str(dex),
            '--lib', tools['androidJar']['path']]
    r.need(binding['program']['coreLibraryDesugaring'] == 'DISABLED_BY_PINNED_CURRENT_SOURCE',
           'Core-library desugaring/L8 requires a separate exact reviewed recipe')
    if role == 'TEST':
        # The entire exact APP program, including its retained shared runtime, is classpath not TEST program.
        r.verify(app['program']['file'])
        argv += ['--classpath', app['program']['file']['path']]
        r.need({(x['container']['sha256'], x.get('member')) for x in shared} <=
               set(tuple(x) for x in app['runtimeOriginKeys']), 'TEST shared origins absent from APP')
    argv += [program['file']['path']]
    commands.run(argv)
    r.need(sum(p.stat().st_size for p in dex.glob('*.dex')) <= binding['program']['maxDexBytes'][role],
           'Actual DEX exceeds candidate bound; retain failed outputs and reprice, no retry')
    resources = resource_role(binding, role, c)
    native = binding['native4'] if role == 'APP' else []
    apk = r.assemble(phase / (role.lower() + '-unsigned.apk'), resources['package'], dex,
                     resources['assets'], resources['javaResources'], native,
                     binding['program']['maxContainerBytes'], binding['program']['maxApkUncompressedBytes'][role],
                     binding['program']['maxApkFileBytes'][role], binding['program']['zipMetadataReserveBytes'])
    return dict(role=role, program=program, unsigned=apk, resources=resources,
                runtimeOriginKeys=sorted(([x['container']['sha256'], x.get('member')] for x in origins),
                                        key=lambda x:(x[0], x[1] or '')),
                sharedAPPOrigins=shared, directD8Commands=commands.rows,
                coreLibraryDesugaring=False, normalGradleProducer=False)


def inspect_pair(binding, c, phase, commands, signed=False):
    _, app = closed_stage(binding['predecessors']['APP'], 'APP', binding['cohort'])
    _, test = closed_stage(binding['predecessors']['TEST'], 'TEST', binding['cohort'])
    if signed:
        _, sign = closed_stage(binding['predecessors']['SIGN'], 'SIGN', binding['cohort'])
        roles = sign['signedRoles']
    else:
        roles = {'APP': app['unsigned']['file'], 'TEST': test['unsigned']['file']}
    dex = load_recipe(binding['recipes']['dex'])
    app_types = dex['inspect_apk'](Path(roles['APP']['path']), app['program']['classNames'], [])
    test_types = dex['inspect_apk'](Path(roles['TEST']['path']), test['program']['classNames'], c['selectors'])
    overlap = set(app_types['defined_classes']) & set(test_types['defined_classes'])
    r.need(not overlap, 'Direct APP/TEST overlap; exact producer-specific qualification required: ' +
           ','.join(sorted(overlap)[:16]))
    r.need(not (set(s.split('#')[0] for s in c['selectors']) & set(app_types['defined_classes'])),
           'Selected TEST owner in APP')
    # Reuse the exact maintained JUnit inspectors with only namespace selection configured.
    dex_module = types.ModuleType('dex_checks'); dex_module.__dict__.update(dex)
    old_module = sys.modules.get('dex_checks'); sys.modules['dex_checks'] = dex_module
    try:
        junit = load_recipe(binding['recipes']['junit'])['inspect']
    finally:
        if old_module is None:
            sys.modules.pop('dex_checks', None)
        else:
            sys.modules['dex_checks'] = old_module
    inventories = {}
    for prefix, all_methods in c['namespaceDeclarations'].items():
        junit.__globals__['APP_PREFIX'] = 'L' + prefix.replace('.', '/') + '/'
        result = junit(Path(roles['TEST']['path']), set(all_methods))
        r.need(result['status'] == 'PASS' and result['runtimeAnnotationCounts'].get('Test') == len(all_methods),
               'Actual complete namespace JUnit inventory differs')
        inventories[prefix] = result
    entries = r.zip_inventory(roles['APP'], binding['program']['maxContainerBytes'])
    native_proof = r.native_identity_reuse(entries, binding['native4'], binding['nativeProofAssociation'])
    test_entries = r.zip_inventory(roles['TEST'], binding['program']['maxContainerBytes'])
    r.need(not any(n.startswith('lib/') for n in test_entries), 'Unexpected TEST native payload')
    for role, package in [('APP', 'app.smallthingz.alldoc'), ('TEST', 'app.smallthingz.alldoc.test')]:
        badging = commands.run([binding['tools']['aapt']['path'], 'dump', 'badging', roles[role]['path']])
        r.need("package: name='" + package + "'" in badging and "sdkVersion:'28'" in badging
               and "targetSdkVersion:'37'" in badging, 'Actual package/SDK roles differ')
        if role == 'APP':
            r.need('application-debuggable' in badging, 'Actual QA APP must be debuggable')
        if signed:
            commands.run([binding['tools']['zipalign']['path'], '-c', '-P', '16', '4', roles[role]['path']])
    manifest = commands.run([binding['tools']['aapt']['path'], 'dump', 'xmltree',
                             roles['TEST']['path'], 'AndroidManifest.xml'])
    for literal in ('androidx.test.runner.AndroidJUnitRunner', 'app.smallthingz.alldoc'):
        r.need(literal in manifest, 'Actual TEST registration/target absent')
    return dict(roles=roles, app=app_types, test=test_types, completeNamespaceJUnit=inventories,
                productionShadowOverlap=[], native4=list(r.NATIVE), nativeHelpersUnchanged=True,
                nativeStaticIdentityReuse=native_proof, apkAlignmentQualified=signed,
                unsignedAlignmentPending=not signed,
                normalGradleProducer=False, runtimeQualified=False, signed=signed)


def sign_pair(binding, phase, commands):
    _, inspected = closed_stage(binding['predecessors']['INSPECT_UNSIGNED'], 'INSPECT_UNSIGNED', binding['cohort'])
    config = binding['signing']
    # Custody is an input witness; keys are read only by actual apksigner, never by this reader/author.
    custody = r.read(config['custody'])
    r.need(r.pointer(custody, config['custodyMapping']['identity']) == config['identity']
           and r.pointer(custody, config['custodyMapping']['certificateSha256']) == config['certificateSha256'],
           'Existing signing custody/identity mismatch')
    r.need(config['certificateSha256'] == '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd',
           'Maintained certificate identity required')
    output = {}; carry = {}
    for role, original in inspected['roles'].items():
        aligned = phase / (role.lower() + '-aligned.apk')
        commands.run([binding['tools']['zipalign']['path'], '-P', '16', '4', original['path'], str(aligned)])
        r.need(aligned.stat().st_size <= binding['program']['maxAlignedFileBytes'][role],
               'Actual aligned APK exceeds priced cap; output KEEP')
        commands.run([binding['tools']['zipalign']['path'], '-c', '-P', '16', '4', str(aligned)])
        target = phase / (role.lower() + '-signed.apk')
        argv = java_prefix(binding, phase) + ['-jar', binding['tools']['apksignerJar']['path'],
                'sign', '--ks', config['keystorePath'],
                '--ks-key-alias', config['alias'], '--ks-pass', 'env:' + config['storePasswordEnvironment'],
                '--key-pass', 'env:' + config['keyPasswordEnvironment'], '--v1-signing-enabled', 'false',
                '--v2-signing-enabled', 'true', '--v3-signing-enabled', 'true', '--v4-signing-enabled', 'false',
                '--out', str(target), str(aligned)]
        commands.run(argv)
        r.need(target.stat().st_size <= binding['program']['maxSignedFileBytes'][role],
               'Actual signed APK exceeds priced cap; output KEEP')
        report = commands.run(java_prefix(binding, phase) +
                              ['-jar', binding['tools']['apksignerJar']['path'],
                               'verify', '--verbose', '--print-certs', str(target)])
        r.need('Verified using v2 scheme (APK Signature Scheme v2): true' in report
               and 'Verified using v3 scheme (APK Signature Scheme v3): true' in report
               and config['certificateSha256'] in report.lower().replace(':', ''), 'Signature/certificate differs')
        signed_pin = r.pin(target)
        before = r.zip_inventory(original, binding['program']['maxContainerBytes'])
        after = r.zip_inventory(signed_pin, binding['program']['maxContainerBytes'])
        r.need(before == after, 'Full ALL-entry unsigned/signed payload carry differs')
        output[role] = signed_pin
        carry[role] = dict(unsigned=original, aligned=r.pin(aligned), signed=signed_pin,
                           allZipEntries=after, v2=True, v3=True, certificateSha256=config['certificateSha256'])
    return dict(signedRoles=output, fullZipPayloadCarry=carry, runtimeQualified=False)


def main():
    entry_started = time.monotonic()
    parser = argparse.ArgumentParser()
    parser.add_argument('--bindings', required=True)
    parser.add_argument('--bindings-sha256', required=True)
    parser.add_argument('--stage', choices=STAGES, required=True)
    # Paths, not mutually self-hashing records: COMMAND -> fixed paths; admission/operator -> COMMAND/B.
    parser.add_argument('--command', required=True)
    parser.add_argument('--resource-admission', required=True)
    parser.add_argument('--operator-start', required=True)
    parser.add_argument('--operator-mapping', required=True)
    parser.add_argument('--council', required=True)
    args = parser.parse_args()
    path = Path(args.bindings).resolve(strict=True)
    bp = r.pin(path); r.need(bp['sha256'] == args.bindings_sha256, 'Exact bindings SHA')
    b = r.read(bp)
    r.need(b['kind'] == r.KIND and b['stage'] == args.stage and b['actual'] is not None,
           'Source template/unbound stage is not executable')
    for name, source in b['sourceFiles'].items():
        r.verify(source)
    r.need(b['sourceFiles']['driver'] == r.pin(Path(__file__).resolve())
           and b['sourceFiles']['recipes'] == r.pin(Path(r.__file__).resolve()), 'Exact implementation source pins')
    command_pin = r.pin(args.command)
    command = r.read(command_pin)
    r.need(command['argv'] == [sys.executable, '-B', str(Path(__file__).resolve())] + sys.argv[1:],
           'Actual literal command differs')
    council_pin = r.pin(args.council)
    council = r.read(council_pin)
    r.need(council['decision'] == 'ACCEPT' and council['scope'] == 'independent-direct-sdk-qa-debug-source'
           and council['code'] == b['sourceFiles'], 'Exact independent Source council required')
    operator_pin = r.pin(args.operator_start)
    mapping_pin = r.pin(args.operator_mapping)
    operator_mapping = r.read(mapping_pin)
    r.collection(operator_pin, operator_mapping,
                 dict(operatorPid=os.getppid(), stage=args.stage, bindings=bp, command=command_pin))
    admission_pin = r.pin(args.resource_admission)
    lock = Path(b['lock']['path'])
    r.need(lock == LOCK and LOCK.resolve(strict=True) == LOCK
           and b['lock']['identity'] == dict(dev=26, ino=952175, mode=0o600,
                                            uid=1000, gid=1000, nlink=1), 'Exact physical named lock contract')
    fd = os.open(lock, os.O_RDWR | os.O_NOFOLLOW)
    locked = False
    release_record = None
    critical = None
    try:
        lock_guard(fd, b['lock']['identity'])
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = True
        lock_guard(fd, b['lock']['identity'])
        bill = b['bill']; admission = r.read(admission_pin)
        r.need(admission['bindings'] == bp and admission['stage'] == args.stage
               and admission['command'] == command_pin and admission['phase'] == b['phase']
               and admission['bill'] == bill and admission['fit'] is True
               and admission['operatorPid'] == os.getppid(), 'Exact fresh operator admission/bill')
        r.need(all(type(bill[k]) is int and bill[k] > 0 for k in ('fullRssBytes','RootBytes','SHMBytes','seconds')),
               'Unpriced full stage bill')
        vm = bill['jvm']
        r.need(bill['fullRssBytes'] >= bill['pythonRssBytes'] + sum(vm[k] for k in
               ('heapBytes','metaspaceBytes','codeCacheBytes','directBytes','vmStackAndNativeBytes')),
               'Full simultaneous Python/JVM RSS components underpriced')
        r.need(bill['RootBytes'] >= sum(SLOTS.values()) + bill['rootClosureAndReserveBytes']
               and bill['SHMBytes'] >= sum(bill['simultaneousNewSHMComponents'].values())
               and bill['retirementCreditBytes'] == 0, 'Full two-FS overlap/reserves/KEEP bill required')
        for root, key in [(Path('/workspace/alldoc'), 'RootBytes'), (Path('/dev/shm'), 'SHMBytes')]:
            space = os.statvfs(root)
            r.need(space.f_bavail * space.f_frsize >= bill[key], 'Fresh two-FS fit differs')
        # Full memory algorithm and no-active-JVM/current-consumer checks are in the exact Source-bound operator admission.
        r.need(admission['freshMemoryQualified'] is True and admission['knownConsumersReconciled'] is True,
               'Full actual memory/current-use admission absent')
        c = r.qualify_cohort(b['cohort'])
        for row in b['tools'].values():
            r.verify(row)
        protected = b['guards'] + [x['file'] for x in b['native4']]
        before = [r.verify(x) for x in protected]
        lock_guard(fd, b['lock']['identity'])
        for key in ('JDK_JAVA_OPTIONS','JAVA_TOOL_OPTIONS','_JAVA_OPTIONS'):
            r.need(os.environ.get(key, '') == '' and b['environment'].get(key, '') == '',
                   'Inherited JVM flags require explicit repriced Source; not silently removed: ' + key)
        phase = Path(b['phase']); phase.mkdir(mode=0o700)
        critical = Path(b['criticalDirectory']); reserve(critical)
        environment = dict(os.environ)
        environment.update(b['environment'])
        environment['TMPDIR'] = str(phase / 'tmp'); Path(environment['TMPDIR']).mkdir()
        commands = Commands(phase, entry_started + bill['seconds'], environment, critical/'PROCESS.frame',
                            lambda: lock_guard(fd, b['lock']['identity']))
        r.emit(phase/'ENTRY-INPUTS.json', dict(bindings=bp, command=command_pin, council=council_pin,
               operatorStart=operator_pin, operatorMapping=mapping_pin, admission=admission_pin,
               driverPid=os.getpid(), operatorPid=os.getppid(), stage=args.stage))
        result = None; terminal_pin = None; errors = []; code = 1
        try:
            if args.stage in ('APP', 'TEST'):
                context = unsigned(b, args.stage, c, phase, commands)
            elif args.stage == 'SIGN':
                context = sign_pair(b, phase, commands)
            else:
                context = inspect_pair(b, c, phase, commands, args.stage == 'INSPECT_SIGNED')
            context.update(kind=r.KIND, stage=args.stage, cohort=b['cohort'], normalGradleProducer=False,
                           current71Qualified=False, runtimeQualified=False)
            context_pin = r.emit(phase/'DIRECT-CONTEXT.json', context)
            r.need([r.verify(x) for x in protected] == before, 'Protected Source/native/classes changed')
            code = 0
        except BaseException as exc:
            errors.append(type(exc).__name__ + ': ' + str(exc))
            context_pin = None
        finally:
            try:
                lock_guard(fd, b['lock']['identity'])
                guard_after = [r.verify(x) for x in protected]
                r.need(guard_after == before, 'Post-stage guard mismatch')
            except BaseException as exc:
                code = 1; errors.append('postguard: '+str(exc)); guard_after = None
            terminal_pin = frame(critical/'TERMINAL.frame', dict(status='OBSERVED_DIRECT_DRIVER_TERMINAL',
                stage=args.stage, exitCode=code, driverPid=os.getpid(), operatorPid=os.getppid(),
                bindings=bp, command=command_pin, children=commands.rows, errors=errors), SLOTS['TERMINAL'])
            result = dict(kind=r.KIND, status='DIRECT_SDK_STAGE_CLOSED0' if code == 0 else 'DIRECT_SDK_STAGE_FAILED',
                stage=args.stage, exitCode=code, driverPid=os.getpid(), operatorPid=os.getppid(),
                bindings=bp, command=command_pin, cohort=b['cohort'], context=context_pin,
                terminal=terminal_pin, guardsMatch=guard_after == before, errors=errors,
                normalGradleProducer=False, combinedGradlePass=False, runtimeQualified=False,
                externallyCollectedDriverExitNotInferred=True)
            result_pin = frame(critical/'RESULT.frame', result, SLOTS['RESULT'])
            release_record = dict(status='ACTUAL_DIRECT_STAGE_UNLOCK_RECORDED',
                released=True, result=result_pin, terminal=terminal_pin, stage=args.stage,
                errors=errors, driverPid=os.getpid(), operatorPid=os.getppid())
        return code
    finally:
        try:
            if locked:
                try:
                    lock_guard(fd, b['lock']['identity'])
                finally:
                    fcntl.flock(fd, fcntl.LOCK_UN)
                    locked = False
            if release_record is not None:
                frame(critical/'RELEASE.frame', release_record, SLOTS['RELEASE'])
        finally:
            os.close(fd)


if __name__ == '__main__':
    raise SystemExit(main())
