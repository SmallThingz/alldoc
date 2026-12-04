"""Proposed synthetic DATA controls; production identity function only, no SDK/frame/process execution."""
import ast
import copy
import hashlib
import json
from pathlib import Path
import unittest


HELPER_BYTES = 13122
HELPER_SHA256 = '0bf521f9ec828dea8abfc5e786e58d9ad0ffd7dc08bb0de25ce5fd263a5cfc69'


def load_production_identity_function():
    path = Path(__file__).with_name('staged_pair.py')
    raw = path.read_bytes()
    if len(raw) != HELPER_BYTES or hashlib.sha256(raw).hexdigest() != HELPER_SHA256:
        raise AssertionError('Exact reviewed helper source required')
    module = ast.parse(raw, filename=str(path))
    names = {'require', 'qualify_collected_driver'}
    nodes = [node for node in module.body if isinstance(node, ast.FunctionDef) and node.name in names]
    if {node.name for node in nodes} != names or len(nodes) != 2:
        raise AssertionError('Exact production identity definitions required')
    namespace = {}
    exec(compile(ast.Module(body=nodes, type_ignores=[]), str(path), 'exec'), namespace)
    return namespace['qualify_collected_driver']


class OriginalDriverIdentityTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.qualify = staticmethod(load_production_identity_function())

    def setUp(self):
        self.records = {}

    def save(self, record, stage):
        raw = json.dumps(record, sort_keys=True).encode('utf-8')
        row = dict(path='/synthetic-in-memory-only/'+stage+'.json', bytes=len(raw),
                   sha256=hashlib.sha256(raw).hexdigest())
        self.records[row['path']] = raw
        return row

    def receipt(self, row):
        raw = self.records[row['path']]
        if len(raw) != row['bytes'] or hashlib.sha256(raw).hexdigest() != row['sha256']:
            raise AssertionError('Synthetic original record pin differs')
        return json.loads(raw)

    def case(self, stage='APP', mutate=None):
        binding = dict(path='/synthetic-bindings/'+stage+'.json', bytes=11, sha256='a'*64)
        command = dict(path='/synthetic-commands/'+stage+'.json', bytes=17, sha256='b'*64)
        pid = 24001 if stage == 'APP' else 24002
        record = dict(observed=dict(exit=0, driver=pid),
                      identity=dict(stage=stage, B=copy.deepcopy(binding), C=copy.deepcopy(command)))
        if mutate is not None:
            mutate(record)
        item = dict(record=self.save(record, stage), driverExitCode=0)
        fields = dict(driverExitCode=['observed', 'exit'], driverPid=['observed', 'driver'],
                      stage=['identity', 'stage'], bindings=['identity', 'B'], command=['identity', 'C'])
        return item, fields, stage, binding, command, pid

    def call(self, args):
        return self.qualify(*args, self.receipt)

    def test_exact_app_and_test_original_identity(self):
        for stage in ('APP', 'TEST'):
            with self.subTest(stage=stage):
                self.assertIsNone(self.call(self.case(stage)))

    def test_unrelated_zero_record_rejected(self):
        args = list(self.case())
        args[0]['record'] = self.save(dict(exit=0), 'APP')
        args[1] = dict(driverExitCode=['exit'], driverPid=['driver'], stage=['stage'],
                       bindings=['bindings'], command=['command'])
        with self.assertRaises(RuntimeError):
            self.call(args)

    def test_wrong_driver_pid_with_fresh_record_pin_rejected(self):
        args = self.case(mutate=lambda record: record['observed'].update(driver=24099))
        with self.assertRaisesRegex(RuntimeError, 'PID differs'):
            self.call(args)

    def test_foreign_stage_with_fresh_record_pin_rejected(self):
        args = self.case(mutate=lambda record: record['identity'].update(stage='TEST'))
        with self.assertRaisesRegex(RuntimeError, 'stage/bindings/command differs'):
            self.call(args)

    def test_foreign_binding_with_fresh_record_pin_rejected(self):
        for key, value in [('path', '/foreign/B.json'), ('bytes', 12), ('sha256', 'c'*64)]:
            with self.subTest(key=key):
                args = self.case(mutate=lambda record: record['identity']['B'].update({key: value}))
                with self.assertRaisesRegex(RuntimeError, 'stage/bindings/command differs'):
                    self.call(args)

    def test_foreign_command_with_fresh_record_pin_rejected(self):
        for key, value in [('path', '/foreign/C.json'), ('bytes', 18), ('sha256', 'd'*64)]:
            with self.subTest(key=key):
                args = self.case(mutate=lambda record: record['identity']['C'].update({key: value}))
                with self.assertRaisesRegex(RuntimeError, 'stage/bindings/command differs'):
                    self.call(args)

    def test_nonzero_or_bool_collected_exit_rejected(self):
        for value in (1, False):
            with self.subTest(value=value):
                args = self.case(mutate=lambda record: record['observed'].update(exit=value))
                with self.assertRaisesRegex(RuntimeError, 'exit differs'):
                    self.call(args)

    def test_missing_or_unsupported_mapping_rejected(self):
        for change in ('null', 'old-exit-only-list', 'missing-role', 'empty-path', 'absent-field', 'extra-role'):
            with self.subTest(change=change):
                args = list(self.case())
                if change == 'null':
                    args[1] = None
                elif change == 'old-exit-only-list':
                    args[1] = ['observed', 'exit']
                elif change == 'missing-role':
                    del args[1]['command']
                elif change == 'empty-path':
                    args[1]['driverPid'] = []
                elif change == 'absent-field':
                    args[1]['driverPid'] = ['unavailable']
                else:
                    args[1]['other'] = ['unavailable']
                with self.assertRaises(RuntimeError):
                    self.call(args)

    def test_bool_driver_or_invalid_framed_parent_pid_rejected(self):
        args = self.case(mutate=lambda record: record['observed'].update(driver=True))
        with self.assertRaisesRegex(RuntimeError, 'PID differs'):
            self.call(args)
        for value in (True, 0, None):
            with self.subTest(parentPid=value):
                args = list(self.case())
                args[-1] = value
                with self.assertRaisesRegex(RuntimeError, 'parentPid'):
                    self.call(args)


if __name__ == '__main__':
    unittest.main(verbosity=2)
