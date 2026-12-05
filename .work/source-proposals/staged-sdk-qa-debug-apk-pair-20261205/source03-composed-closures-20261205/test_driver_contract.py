"""Unrun Source controls for the direct SDK driver. Run only after Source review."""

import ast
import errno
import hashlib
import json
import unittest
from copy import deepcopy
from functools import lru_cache
from itertools import count
from pathlib import Path, PurePosixPath
from types import SimpleNamespace


_DRIVER_DEFINITIONS = (
    'require_unsigned_pair', 'require_signed_pair', 'require_external_consumer_cli',
    'Commands', 'preflight_root_records', 'publish_root_summaries', 'publish_root_release',
)
_DRIVER_CONSTANTS = ('SLOTS', 'MAX_CHILDREN', 'ROOT_ERROR_CODES')
_COHORT = 'shared-synthetic-cohort'


def _json(value):
    return json.dumps(value, sort_keys=True, separators=(',', ':')).encode()


def _pin(path, raw):
    return dict(path=str(path), bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())


@lru_cache(maxsize=1)
def _source_pins():
    directory = Path(__file__).resolve().parent
    return json.loads((directory / 'TEST-SOURCE-PINS.json').read_bytes())['code']


def _verified_tree(filename, pin_key):
    path = Path(__file__).resolve().with_name(filename)
    raw = path.read_bytes()
    if _source_pins()[pin_key] != _pin(path, raw):
        raise ValueError('Source bytes differ from TEST-SOURCE-PINS.json code.' + pin_key)
    return ast.parse(raw, filename=str(path))


@lru_cache(maxsize=1)
def _verified_driver_code():
    tree = _verified_tree('run_direct_sdk.py', 'driver')
    constants = {}
    definitions = {}
    for node in tree.body:
        if isinstance(node, ast.Assign) and len(node.targets) == 1:
            target = node.targets[0]
            if isinstance(target, ast.Name) and target.id in _DRIVER_CONSTANTS:
                constants[target.id] = ast.literal_eval(node.value)
        if isinstance(node, (ast.FunctionDef, ast.ClassDef)) and node.name in _DRIVER_DEFINITIONS:
            if node.name in definitions:
                raise ValueError('Duplicate driver definition: ' + node.name)
            definitions[node.name] = node
    selected = ast.Module(body=[definitions[name] for name in _DRIVER_DEFINITIONS], type_ignores=[])
    return compile(selected, 'run_direct_sdk.py', 'exec'), {name: constants[name] for name in _DRIVER_CONSTANTS}


def _pinned_functions(filename, pin_key, names, **scope):
    tree = _verified_tree(filename, pin_key)
    selected = [node for node in tree.body if isinstance(node, ast.FunctionDef) and node.name in names]
    if len(selected) != len(names) or {node.name for node in selected} != set(names):
        raise ValueError('Missing or duplicate selected definitions in ' + filename)
    scope['__builtins__'] = dict(int=int, set=set, type=type, ValueError=ValueError)
    exec(compile(ast.Module(body=selected, type_ignores=[]), filename, 'exec'), scope)
    return SimpleNamespace(**{name: scope[name] for name in names})


@lru_cache(maxsize=1)
def _consumer_validator():
    recipe = _pinned_functions('sdk_recipes.py', 'recipes', ('need', 'require_last_consumer'))
    lifecycle = _pinned_functions('derived_lifecycle.py', 'lifecycle', ('_require_consumer',), r=recipe)
    return lifecycle._require_consumer


def _need(condition, message):
    if not condition:
        raise ValueError(message)


def _driver(**overrides):
    code, constants = _verified_driver_code()
    scope = dict(deepcopy(constants), __name__='reviewed_driver_fragments', Path=PurePosixPath,
                 hashlib=hashlib, json=json,
                 r=SimpleNamespace(need=_need, KIND='INDEPENDENT_STAGED_SDK_QA_DEBUG'))
    scope['__builtins__'] = dict(__build_class__=__build_class__, BaseException=BaseException,
                                 ProcessLookupError=ProcessLookupError, bool=bool, dict=dict,
                                 int=int, isinstance=isinstance, len=len, list=list, max=max,
                                 range=range, str=str, tuple=tuple, type=type, ValueError=ValueError)
    scope.update(overrides)
    exec(code, scope)
    return SimpleNamespace(**{key: scope[key] for key in _DRIVER_DEFINITIONS + _DRIVER_CONSTANTS})


def _receipt(stage, branch, **fields):
    directory = PurePosixPath('/fixture', branch, stage)
    context = dict(stage=stage, cohort=_COHORT, **fields)
    terminal = _pin(directory / 'terminal', _json(dict(stage=stage, exitCode=0)))
    result = _pin(directory / 'result', _json(dict(stage=stage, exitCode=0, terminal=terminal,
                                                   context=_pin(directory / 'context', _json(context)))))
    release = _pin(directory / 'release', _json(dict(result=result, terminal=terminal, released=True)))
    return SimpleNamespace(context=context, branch=branch,
                           ref=dict(result=result, terminal=terminal, release=release,
                                    collection=_pin(directory / 'collection', _json(dict(result=result))),
                                    mapping=_pin(directory / 'mapping', b'synthetic mapping')))


def _updated(receipt, **fields):
    context = dict(receipt.context)
    stage = context.pop('stage')
    context.pop('cohort')
    context.update(fields)
    return _receipt(stage, receipt.branch, **context)


def _pair(branch):
    app = _receipt('APP', branch,
                   programmeCheckpoint=_receipt('PROGRAM_APP', branch).ref,
                   program=dict(file=_pin('/fixture/' + branch + '/program.jar', b'app programme')),
                   unsigned=dict(file=_pin('/fixture/' + branch + '/app.apk', b'app')))
    test = _receipt('TEST', branch, appCheckpoint=app.ref,
                    appProgrammeCheckpoint=app.context['programmeCheckpoint'],
                    appProgrammeFile=app.context['program']['file'],
                    unsigned=dict(file=_pin('/fixture/' + branch + '/test.apk', b'test')))
    checkpoints = dict(APP=app.ref, TEST=test.ref)
    unsigned = {role: receipt.context['unsigned']['file'] for role, receipt in
                (('APP', app), ('TEST', test))}
    inspection = _receipt('INSPECT_UNSIGNED', branch, pairCheckpoints=checkpoints, roles=unsigned)
    sign = {}
    for role in ('APP', 'TEST'):
        output = _pin('/fixture/' + branch + '/' + role + '.signed', b'signed ' + role.encode())
        sign[role] = _receipt(
            'SIGN_' + role, branch, inspectionCheckpoint=inspection.ref, pairCheckpoints=checkpoints,
            signedRoles={role: output}, fullZipPayloadCarry={role: dict(unsigned=unsigned[role], signed=output)},
            predecessorReceipts={} if role == 'APP' else {'SIGN_APP': sign['APP'].ref},
        )
    return SimpleNamespace(app=app, test=test, checkpoints=checkpoints, unsigned=unsigned,
                           inspection=inspection, sign_app=sign['APP'], sign_test=sign['TEST'])


class PairContract(unittest.TestCase):
    def setUp(self):
        self.driver = _driver()
        self.pair = _pair('selected')
        self.foreign = _pair('foreign')

    def unsigned(self, app, test):
        return self.driver.require_unsigned_pair(app.ref, test.ref, app.context, test.context)

    def signed(self, *, inspection=None, sign_app=None, sign_test=None):
        inspection = self.pair.inspection if inspection is None else inspection
        sign_app = self.pair.sign_app if sign_app is None else sign_app
        sign_test = self.pair.sign_test if sign_test is None else sign_test
        self.driver.require_signed_pair(self.pair.checkpoints, self.pair.unsigned,
                                        inspection.ref, inspection.context, sign_app.ref,
                                        sign_app.context, sign_test.context)

    def test_selected_pair_and_signing_chain(self):
        self.assertEqual(self.unsigned(self.pair.app, self.pair.test), self.pair.checkpoints)
        self.signed()

    def test_foreign_app_checkpoint_even_when_programme_and_apk_match(self):
        app = _receipt('APP', 'alternate-app', programmeCheckpoint=self.pair.app.context['programmeCheckpoint'],
                       program=self.pair.app.context['program'],
                       unsigned=self.pair.app.context['unsigned'])
        with self.assertRaisesRegex(ValueError, 'different APP checkpoint/programme'):
            self.unsigned(app, self.pair.test)

    def test_test_programme_checkpoint_with_selected_app_checkpoint(self):
        test = _updated(self.pair.test, appProgrammeCheckpoint=self.foreign.app.context['programmeCheckpoint'])
        self.assertNotEqual(test.ref['result']['sha256'], self.pair.test.ref['result']['sha256'])
        with self.assertRaisesRegex(ValueError, 'different APP checkpoint/programme'):
            self.unsigned(self.pair.app, test)

    def test_programme_file_pin_with_selected_app_and_programme_checkpoints(self):
        original = self.pair.test.context['appProgrammeFile']
        test = _updated(self.pair.test, appProgrammeFile=_pin(original['path'], b'other programme generation'))
        self.assertNotEqual(test.ref['result']['sha256'], self.pair.test.ref['result']['sha256'])
        with self.assertRaisesRegex(ValueError, 'different APP checkpoint/programme'):
            self.unsigned(self.pair.app, test)

    def test_foreign_test_with_valid_same_cohort_lineage(self):
        self.assertEqual(self.unsigned(self.foreign.app, self.foreign.test), self.foreign.checkpoints)
        with self.assertRaisesRegex(ValueError, 'different APP checkpoint/programme'):
            self.unsigned(self.pair.app, self.foreign.test)

    def test_inspection_cannot_substitute_pair_or_roles(self):
        for change in (dict(pairCheckpoints=self.foreign.checkpoints), dict(roles=self.foreign.unsigned)):
            with self.subTest(fields=tuple(change)):
                inspection = _updated(self.pair.inspection, **change)
                app = _updated(self.pair.sign_app, inspectionCheckpoint=inspection.ref)
                test = _updated(self.pair.sign_test, inspectionCheckpoint=inspection.ref,
                                predecessorReceipts={'SIGN_APP': app.ref})
                with self.assertRaisesRegex(ValueError, 'foreign unsigned inspection chain'):
                    self.signed(inspection=inspection, sign_app=app, sign_test=test)

    def test_signers_must_bind_selected_inspection_and_pair(self):
        for role in ('APP', 'TEST'):
            for field, replacement in (('inspectionCheckpoint', self.foreign.inspection.ref),
                                       ('pairCheckpoints', self.foreign.checkpoints)):
                with self.subTest(role=role, field=field):
                    self.reject_sign(role, **{field: replacement})

    def test_zip_carry_must_name_selected_role_pins(self):
        for role in ('APP', 'TEST'):
            current = getattr(self.pair, 'sign_' + role.lower())
            for field in ('unsigned', 'signed'):
                with self.subTest(role=role, field=field):
                    carry = deepcopy(current.context['fullZipPayloadCarry'])
                    carry[role][field] = _pin(carry[role][field]['path'], b'same-path other generation')
                    self.reject_sign(role, fullZipPayloadCarry=carry)

    def reject_sign(self, role, **change):
        app, test = self.pair.sign_app, self.pair.sign_test
        if role == 'APP':
            app = _updated(app, **change)
            test = _updated(test, predecessorReceipts={'SIGN_APP': app.ref})
        else:
            test = _updated(test, **change)
        with self.assertRaisesRegex(ValueError, 'different unsigned pair/inspection'):
            self.signed(sign_app=app, sign_test=test)

    def test_test_signing_must_select_exact_app_signing_checkpoint(self):
        app = _receipt('SIGN_APP', 'alternate-sign-app',
                       **{key: value for key, value in self.pair.sign_app.context.items()
                          if key not in ('stage', 'cohort')})
        self.assertEqual(app.context, self.pair.sign_app.context)
        with self.assertRaisesRegex(ValueError, 'foreign APP signing checkpoint'):
            self.signed(sign_app=app)


class _FakeFile:
    def __init__(self, attempt, suffix, fd):
        self.attempt, self.suffix, self.fd = attempt, suffix, fd

    def __enter__(self):
        return self

    def __exit__(self, *_):
        return False

    def flush(self):
        self.attempt(self.suffix + '-flush')

    def fileno(self):
        return self.fd


class _FakePath:
    def __init__(self, files, attempt, path):
        self.files, self.attempt, self.path = files, attempt, path

    def __truediv__(self, name):
        return _FakePath(self.files, self.attempt, self.path / name)

    def __str__(self):
        return str(self.path)

    def open(self, mode):
        if mode != 'xb':
            raise AssertionError(mode)
        self.attempt('open-' + self.path.suffix[1:])
        return self.files[self.path.suffix]

    def read_text(self, *, errors):
        if errors != 'replace' or self.path.suffix != '.stdout':
            raise AssertionError((self.path, errors))
        self.attempt('read-stdout')
        return 'fake command output'


class _Process:
    pid = 5143
    parent = 5142
    operator = 5141
    argv = ['/fixture/fake-tool', 'argument']

    def __init__(self, exit_code=0, fault=None):
        self.events = []
        self.frames = []
        self.returncode = None
        self.exit_code = exit_code
        self.fault = fault
        self.error = OSError(errno.ENOSPC, 'fake SHM operation failed')
        files = {'.stdout': _FakeFile(self.attempt, 'stdout', 10),
                 '.stderr': _FakeFile(self.attempt, 'stderr', 11)}
        phase = _FakePath(files, self.attempt, PurePosixPath('/fixture/phase'))
        self.frame_path = PurePosixPath('/fixture/root/PROCESS.frame')
        clock = count(100, 0.25)
        driver = _driver(
            os=SimpleNamespace(getpid=lambda: self.parent, getppid=lambda: self.operator,
                               fsync=lambda fd: self.attempt({10: 'stdout-fsync', 11: 'stderr-fsync'}[fd])),
            subprocess=SimpleNamespace(Popen=self.popen, TimeoutExpired=TimeoutError),
            time=SimpleNamespace(monotonic=lambda: next(clock)),
            r=SimpleNamespace(need=_need, pin=self.pin, emit=self.emit), frame=self.frame,
        )
        self.capacity = driver.MAX_CHILDREN
        self.slots = driver.SLOTS
        self.commands = driver.Commands(phase, 101, {'FAKE': '1'}, self.frame_path,
                                        lambda: self.attempt('lock'))

    def attempt(self, event):
        self.events.append(event)
        if event == self.fault:
            raise self.error

    def popen(self, argv, **kwargs):
        self.attempt('Popen')
        if argv != self.argv or kwargs['start_new_session'] is not True:
            raise AssertionError((argv, kwargs))
        return self

    def poll(self):
        return self.returncode

    def wait(self, timeout=None):
        self.attempt('wait')
        self.returncode = self.exit_code
        return self.returncode

    def pin(self, path):
        self.attempt(path.path.suffix[1:] + '-pin')
        return _pin(path, b'fake log')

    def emit(self, path, row):
        self.attempt('emit')

    def frame(self, path, value, size):
        self.attempt(value['status'])
        raw = _json(value)
        if path != self.frame_path or size != self.slots['PROCESS'] or len(raw) > size - 40:
            raise AssertionError((path, size, len(raw)))
        self.frames.append(json.loads(raw))

    def observation(self, argv, sequence=1):
        return dict(sequence=sequence, pid=self.pid, parentPid=self.parent, exitCode=self.exit_code,
                    seconds=0.5, argvSha256=hashlib.sha256(json.dumps(argv, separators=(',', ':')).encode()).hexdigest())


class ProcessContract(unittest.TestCase):
    def assert_observed(self, process):
        observed = process.observation(process.argv)
        self.assertEqual(process.commands.observed, [observed])
        self.assertEqual(len(process.commands.rows), 1)
        self.assertEqual({key: process.commands.rows[0][key] for key in observed}, observed)
        started, exited = process.frames
        self.assertEqual(started['status'], 'ACTUAL_DIRECT_TOOL_STARTED')
        self.assertEqual(started['pid'], process.pid)
        self.assertEqual(started['observedChildren'], [])
        self.assertEqual(exited, dict(status='ACTUAL_DIRECT_CHILD_EXIT_OBSERVED', observedChildren=[observed],
                                     driverPid=process.parent, operatorPid=process.operator))
        self.assertLess(process.events.index('wait'), process.events.index(exited['status']))
        self.assertLess(process.events.index(exited['status']), process.events.index('stdout-flush'))

    def test_successful_fake_child(self):
        process = _Process()
        self.assertEqual(process.commands.run(process.argv), 'fake command output')
        self.assert_observed(process)
        self.assertEqual(process.commands.rows[0]['logFinalization'], 'COMPLETE')

    def test_negative_child_exit_with_complete_logs(self):
        process = _Process(exit_code=-9)
        with self.assertRaisesRegex(ValueError, 'Actual tool failed'):
            process.commands.run(process.argv)
        self.assert_observed(process)
        self.assertEqual(process.commands.rows[0]['logFinalization'], 'COMPLETE')

    def test_child_exit_survives_late_shm_failures(self):
        for exit_code in (0, -9):
            for fault in ('stdout-flush', 'stderr-fsync', 'stderr-pin', 'emit'):
                with self.subTest(exit_code=exit_code, fault=fault):
                    process = _Process(exit_code, fault)
                    with self.assertRaises(OSError) as raised:
                        process.commands.run(process.argv)
                    self.assertIs(raised.exception, process.error)
                    self.assert_observed(process)
                    row = process.commands.rows[0]
                    if fault != 'emit':
                        self.assertIsNone(row['stdout'])
                        self.assertIsNone(row['stderr'])
                        self.assertEqual(row['logFinalization'], 'NOT_COMPLETED')
                    self.assertEqual(process.events[-1], fault)

    def test_process_argv_overflow_rejected_before_popen(self):
        process = _Process()
        with self.assertRaisesRegex(ValueError, 'PROCESS argv exceeds reserved frame BEFORE Popen'):
            process.commands.run(['a' * process.slots['PROCESS']])
        self.assertEqual(process.events, [])

    def test_process_child_capacity_rejected_before_popen(self):
        process = _Process()
        process.commands.observed.extend(process.observation(process.argv, sequence)
                                         for sequence in range(1, process.capacity + 1))
        with self.assertRaisesRegex(ValueError, 'child count capacity before any Popen'):
            process.commands.run(process.argv)
        self.assertEqual(process.events, [])


class RootPublicationContract(unittest.TestCase):
    critical = PurePosixPath('/fixture/root')

    def setUp(self):
        fake_os = SimpleNamespace(getpid=lambda: 5142, getppid=lambda: 5141)
        self.driver = _driver(os=fake_os)

    def test_bounded_root_record_preflight(self):
        stage = dict(stage='SIGN_APP', cohort=_COHORT)
        pin = _pin('/fixture/input', b'input')
        phase = PurePosixPath('/fixture/phase')
        sizes = self.driver.preflight_root_records(stage, pin, pin, phase, self.critical)
        self.assertEqual(set(sizes), {'TERMINAL', 'RESULT', 'RELEASE'})
        for name, size in sizes.items():
            self.assertLessEqual(size, self.driver.SLOTS[name] - 40)
        too_long = PurePosixPath('/fixture', 'a' * self.driver.SLOTS['TERMINAL'])
        with self.assertRaisesRegex(ValueError, 'Root serialization budget: TERMINAL'):
            self.driver.preflight_root_records(stage, pin, pin, too_long, self.critical)

    def test_summary_and_release_have_independent_bounded_write_attempts(self):
        for failures in ((), ('TERMINAL',), ('RESULT',), ('RELEASE',), ('TERMINAL', 'RESULT', 'RELEASE')):
            with self.subTest(failures=failures):
                writes = {}

                def writer(path, value, size):
                    name = path.stem
                    self.assertEqual(path, self.critical / (name + '.frame'))
                    self.assertEqual(size, self.driver.SLOTS[name])
                    raw = _json(value)
                    self.assertLessEqual(len(raw), size - 40)
                    writes[name] = json.loads(raw)
                    if name in failures:
                        raise OSError(errno.ENOSPC, 'fake reserved frame failure')
                    return _pin(path, raw)

                terminal = dict(status='OBSERVED_DIRECT_BODY_TERMINAL', exitCode=0, errors=[])
                summary = self.driver.publish_root_summaries(self.critical, terminal, {}, writer)
                release = self.driver.publish_root_release(
                    self.critical, dict(terminal=summary['terminal'], result=summary['result'],
                                        errors=summary['errors']), writer)
                self.assertEqual(list(writes), ['TERMINAL', 'RESULT', 'RELEASE'])
                terminal_failed = 'TERMINAL' in failures
                result_failed = 'RESULT' in failures
                release_failed = 'RELEASE' in failures
                result_value = writes['RESULT']
                self.assertEqual(result_value['terminal'], summary['terminal'])
                self.assertEqual(result_value['exitCode'], int(terminal_failed))
                self.assertEqual(result_value['status'], 'DIRECT_SDK_STAGE_FAILED' if terminal_failed
                                 else 'DIRECT_SDK_STAGE_CLOSED0')
                expected_errors = [name + '_FRAME_FAILED' for name in failures if name != 'RELEASE']
                self.assertEqual(summary['errors'], expected_errors)
                self.assertEqual(summary['exitCode'], int(terminal_failed or result_failed))
                self.assertEqual(writes['RELEASE']['errors'], expected_errors)
                self.assertEqual(writes['RELEASE']['result'], summary['result'])
                self.assertEqual(summary['terminal'] is None, terminal_failed)
                self.assertEqual(summary['result'] is None, result_failed)
                self.assertEqual(release['failed'], release_failed)
                self.assertEqual(release['pin'] is None, release_failed)


class ConsumerCliContract(unittest.TestCase):
    def setUp(self):
        self.require_cli = _driver().require_external_consumer_cli
        self.path = '/fixture/consumer.json'

    def read_document(self, documents, pin):
        raw = documents[pin['path']]
        self.assertEqual(_pin(pin['path'], raw), pin)
        return json.loads(raw)

    def consumer_chain(self, stage):
        documents = {}

        def write(path, value):
            self.assertNotIn(path, documents)
            documents[path] = _json(value)
            return _pin(path, documents[path])

        code = _source_pins()
        inspection = _receipt('INSPECT_UNSIGNED', 'selected').ref
        producers = [_receipt('APP', 'selected').ref]
        targets = [_pin('/fixture/derived/output', b'synthetic derived bytes')]
        bp = write('/fixture/B.json', dict(kind='INDEPENDENT_STAGED_SDK_QA_DEBUG', stage=stage,
                                          cohort=_COHORT, actual={'fixture': True}, sourceFiles=code,
                                          predecessors={'INSPECT_UNSIGNED': inspection}))
        command_path = '/fixture/C.json'
        operator_path = '/fixture/operator-start.json'
        argv = ['/fixture/bin/python', '-B', code['driver']['path'], '--stage', stage,
                '--bindings', bp['path'], '--bindings-sha256', bp['sha256'], '--command', command_path,
                '--resource-admission', '/fixture/admission.json', '--operator-start', operator_path,
                '--operator-mapping', '/fixture/operator-mapping.json', '--council', '/fixture/council.json',
                '--consumer-closure', self.path]
        cp = write(command_path, dict(argv=argv))
        binding = self.read_document(documents, bp)
        literal_argv = self.read_document(documents, cp)['argv']
        declared_path = literal_argv[literal_argv.index('--consumer-closure') + 1]
        resolved_path = self.require_cli(stage, declared_path, binding)
        self.assertEqual(resolved_path, self.path)
        witness = write(resolved_path, dict(
            kind='OWN_SUCCESSFUL_DERIVED_ROLE_LAST_CONSUMER_RECORD',
            bindings=bp, command=cp, operatorPid=71, stage=stage, targets=targets,
            producerClosures=producers, inspectionClosure=inspection, code=code,
            knownExternalRawReaders=[], wholeKnownReaderSetReconciled=True,
            futureRawReadPolicy='NEW_PRODUCER_REQUIRED_NO_SILENT_MISSING_PIN',
        ))
        launch = dict(stage=stage, bindings=bp, command=cp, operatorPid=71,
                      consumerClosure=witness, literalArgv=literal_argv)
        operator = write(operator_path, launch)
        manifest = write('/fixture/ENTRY-INPUTS.json', dict(launch, operatorStart=operator))
        return SimpleNamespace(documents=documents, bindings=bp, command=cp, witness=witness,
                               operator=operator, manifest=manifest, targets=targets, producers=producers)

    def require_witness(self, chain, witness, command):
        binding = self.read_document(chain.documents, chain.bindings)
        operator = self.read_document(chain.documents, chain.operator)
        _consumer_validator()(witness, chain.bindings, command, operator['operatorPid'], binding['stage'],
                              chain.targets, chain.producers, binding['predecessors']['INSPECT_UNSIGNED'],
                              binding['sourceFiles'])

    def test_retirement_consumer_is_constructible_after_bindings_and_command(self):
        for stage in ('RETIRE_INPUTS', 'RETIRE_ALIGNED_APP', 'RETIRE_ALIGNED_TEST'):
            with self.subTest(stage=stage):
                chain = self.consumer_chain(stage)
                binding = self.read_document(chain.documents, chain.bindings)
                argv = self.read_document(chain.documents, chain.command)['argv']
                witness = self.read_document(chain.documents, chain.witness)
                operator = self.read_document(chain.documents, chain.operator)
                manifest = self.read_document(chain.documents, chain.manifest)
                self.assertEqual(list(chain.documents),
                                 [row['path'] for row in (chain.bindings, chain.command, chain.witness,
                                                          chain.operator, chain.manifest)])
                self.assertTrue({'consumerClosure', 'consumerClosureSha256'}.isdisjoint(binding))
                self.assertEqual(argv[argv.index('--bindings-sha256') + 1], chain.bindings['sha256'])
                self.assertEqual(argv[-2:], ['--consumer-closure', chain.witness['path']])
                for prior in (chain.bindings, chain.command):
                    self.assertNotIn(chain.witness['sha256'].encode(), chain.documents[prior['path']])
                for entry in (operator, manifest):
                    self.assertEqual(entry['bindings'], chain.bindings)
                    self.assertEqual(entry['command'], chain.command)
                    self.assertEqual(entry['consumerClosure'], chain.witness)
                    self.assertEqual(entry['literalArgv'], argv)
                self.assertEqual(manifest['operatorStart'], chain.operator)
                self.require_witness(chain, witness, chain.command)

    def test_witness_rejects_refreshed_same_path_foreign_command(self):
        chain = self.consumer_chain('RETIRE_INPUTS')
        foreign_documents = dict(chain.documents)
        argv = self.read_document(chain.documents, chain.command)['argv']
        argv[argv.index('--resource-admission') + 1] = '/fixture/foreign-admission.json'
        command_path = chain.command['path']
        foreign_documents[command_path] = _json(dict(argv=argv))
        foreign_command = _pin(command_path, foreign_documents[command_path])
        self.assertNotEqual(foreign_command['sha256'], chain.command['sha256'])
        self.assertEqual(self.read_document(foreign_documents, foreign_command)['argv'], argv)
        witness = self.read_document(chain.documents, chain.witness)
        witness_path = chain.witness['path']
        foreign_documents[witness_path] = _json(dict(witness, command=foreign_command))
        foreign_pin = _pin(witness_path, foreign_documents[witness_path])
        self.assertNotEqual(foreign_pin['sha256'], chain.witness['sha256'])
        foreign_witness = self.read_document(foreign_documents, foreign_pin)
        self.require_witness(chain, foreign_witness, foreign_command)
        with self.assertRaisesRegex(ValueError, 'Different command'):
            self.require_witness(chain, foreign_witness, chain.command)

    def test_bindings_reject_embedded_consumer_field(self):
        chain = self.consumer_chain('RETIRE_INPUTS')
        binding = self.read_document(chain.documents, chain.bindings)
        for stage, path in (('RETIRE_INPUTS', self.path), ('APP', None)):
            for field, value in (('consumerClosure', chain.witness),
                                 ('consumerClosureSha256', chain.witness['sha256'])):
                for embedded in (None, value):
                    with self.subTest(stage=stage, field=field, embedded=embedded):
                        backedge = _json(dict(binding, stage=stage, **{field: embedded}))
                        self.assertNotEqual(_pin(chain.bindings['path'], backedge), chain.bindings)
                        with self.assertRaisesRegex(ValueError, 'cannot be pinned by the B'):
                            self.require_cli(stage, path, json.loads(backedge))

    def test_retirement_requires_absolute_external_path(self):
        stage = 'RETIRE_INPUTS'
        for invalid in (None, '', 'relative/consumer.json'):
            with self.subTest(path=invalid):
                with self.assertRaisesRegex(ValueError, 'explicit external consumer-record path'):
                    self.require_cli(stage, invalid, dict(stage=stage, cohort=_COHORT))

    def test_non_retirement_forbids_external_path(self):
        bindings = dict(stage='APP', cohort=_COHORT)
        self.assertIsNone(self.require_cli('APP', None, bindings))
        with self.assertRaisesRegex(ValueError, 'only applies to explicit retirement entry'):
            self.require_cli('APP', self.path, bindings)
