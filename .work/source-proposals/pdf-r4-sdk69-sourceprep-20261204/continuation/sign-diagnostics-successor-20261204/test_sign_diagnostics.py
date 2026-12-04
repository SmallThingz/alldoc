"""SOURCE ONLY until council: injected results through exact signer function AST; never import the signer."""
import ast
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import types
import unittest

SIGNER_PIN = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/pdf-r4-sdk69-sourceprep-20261204/continuation/sign-diagnostics-successor-20261204/sign_pair.py', 'bytes': 12416, 'sha256': 'b5dde558d92fea134b50ccf18ca6d4e183d7e01c350fbe5b567b6f36c27eb94f'}
DATA_ROOT = Path(__file__).resolve().parent / 'capture-data-tests-01'


class ResultInjection(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        raw=Path(SIGNER_PIN['path']).read_bytes()
        assert len(raw)==SIGNER_PIN['bytes'] and hashlib.sha256(raw).hexdigest()==SIGNER_PIN['sha256'], 'Reviewed signer changed'
        tree=ast.parse(raw)
        names={'capture_checked','tool_text','check_badging','check_test_manifest','registrations'}
        cls.functions=[node for node in tree.body if isinstance(node,ast.FunctionDef)and node.name in names]
        assert len(cls.functions)==5
        cls.expected=ast.literal_eval(next(node.value for node in tree.body if isinstance(node,ast.Assign)
            and len(node.targets)==1 and isinstance(node.targets[0],ast.Name)and node.targets[0].id=='expected'))
        DATA_ROOT.mkdir(mode=0o700)  # Exclusive one-attempt DATA root, all diagnostics retained.

    def setUp(self):
        self.directory=DATA_ROOT/self._testMethodName
        self.directory.mkdir(mode=0o700)
        self.stdout=b'raw-output\r\n'
        self.stderr=b'raw-error\x00\xff'
        self.code=0
        self.calls=[]
        self.secret='owned-secret-password-value'
        self.env={'PRIVATE_PASSWORD':self.secret}
        def injected(argv,**kwargs):
            self.assertEqual(kwargs,dict(env=self.env,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=False))
            self.calls.append(list(argv))
            return subprocess.CompletedProcess(argv,self.code,self.stdout,self.stderr)
        namespace=dict(hashlib=hashlib,json=json,os=os,re=re,
            subprocess=types.SimpleNamespace(run=injected,PIPE=subprocess.PIPE),expected=self.expected)
        exec(compile(ast.Module(body=self.functions,type_ignores=[]),SIGNER_PIN['path'],'exec'),namespace)
        self.functions_under_test=namespace
        self.argv=['/owned/apksigner','verify','--verbose','--print-certs','/owned/signed.apk']

    def captured(self,label='target-v3',validate=None):
        return self.functions_under_test['capture_checked'](self.argv,env=self.env,directory=self.directory,label=label,validate=validate)

    def assert_retained(self,label='target-v3'):
        stdout=self.directory/(label+'.stdout');stderr=self.directory/(label+'.stderr')
        record=json.loads((self.directory/(label+'.command.json')).read_bytes())
        self.assertEqual(stdout.read_bytes(),self.stdout);self.assertEqual(stderr.read_bytes(),self.stderr)
        self.assertEqual(record['argv'],self.argv);self.assertEqual(record['exitCode'],self.code)
        self.assertEqual(set(record),{'argv','exitCode','stdout','stderr'})
        for name,path,raw in [('stdout',stdout,self.stdout),('stderr',stderr,self.stderr)]:
            self.assertEqual(record[name],dict(path=str(path),bytes=len(raw),sha256=hashlib.sha256(raw).hexdigest()))
        self.assertTrue(all(self.secret.encode()not in path.read_bytes() for path in self.directory.iterdir()))

    def test_success_raw_bytes_argv_pins_before_callback_no_env(self):
        seen=[]
        def validator(value):
            self.assert_retained();seen.append(value)
        result=self.captured(validate=validator)
        self.assertEqual(seen,[result]);self.assertEqual(len(self.calls),1);self.assert_retained()

    def test_nonzero_preserved_before_calledprocesserror(self):
        self.code=9;seen=[]
        with self.assertRaises(subprocess.CalledProcessError)as raised:
            self.captured(validate=lambda value:seen.append(value))
        self.assertEqual(raised.exception.returncode,9);self.assertEqual(raised.exception.cmd,self.argv)
        self.assertEqual(seen,[]);self.assert_retained();self.assertEqual(len(self.calls),1)

    def test_signal_returncode_preserved(self):
        self.code=-15
        with self.assertRaises(subprocess.CalledProcessError)as raised:self.captured()
        self.assertEqual(raised.exception.returncode,-15);self.assert_retained();self.assertEqual(len(self.calls),1)

    def test_signature_predicate_failure_keeps_raw_before_exception(self):
        def reject_signature(value):
            self.assert_retained()
            raise ValueError('injected signature refusal')
        with self.assertRaisesRegex(ValueError,'injected signature refusal'):self.captured(validate=reject_signature)
        self.assert_retained();self.assertEqual(len(self.calls),1)

    def test_actual_aapt_package_predicate_failure_keeps_raw(self):
        self.stdout=b"package: name='foreign.package'\n";self.stderr=b'warning\n'
        def validate(value):
            self.assert_retained('target-badging')
            self.functions_under_test['check_badging'](self.functions_under_test['tool_text'](value.stdout),'app.smallthingz.alldoc','target')
        with self.assertRaisesRegex(AssertionError,'Package identity'):self.captured('target-badging',validate)
        self.assert_retained('target-badging')

    def test_actual_target_profile_predicate_keeps_raw(self):
        self.stdout=b"package: name='app.smallthingz.alldoc' versionCode='2'\napplication-debuggable\n";self.stderr=b''
        def validate(value):
            self.assert_retained('target-badging')
            self.functions_under_test['check_badging'](self.functions_under_test['tool_text'](value.stdout),'app.smallthingz.alldoc','target')
        with self.assertRaises(AssertionError):self.captured('target-badging',validate)
        self.assert_retained('target-badging')

    def test_invalid_text_keeps_raw_before_decode_exception(self):
        self.stdout=b'\xff\xfe\x00';self.stderr=b'UTF8-failure-context\n'
        def validate(value):
            self.assert_retained('tests-badging')
            self.functions_under_test['check_badging'](self.functions_under_test['tool_text'](value.stdout),'app.smallthingz.alldoc.test','tests')
        with self.assertRaises(UnicodeDecodeError):self.captured('tests-badging',validate)
        self.assert_retained('tests-badging')

    def test_manifest_registration_refusal_keeps_raw(self):
        self.stdout=b'    E: application\n';self.stderr=b''
        def validate(value):
            self.assert_retained('tests-manifest')
            self.functions_under_test['check_test_manifest'](self.functions_under_test['tool_text'](value.stdout))
        with self.assertRaisesRegex(AssertionError,'Exact three instrumentation'):self.captured('tests-manifest',validate)
        self.assert_retained('tests-manifest')

    def test_text_normalization_after_exact_raw_preservation(self):
        self.stdout=b'first\r\nsecond\rthird\n';self.stderr=b'last\r\n'
        def validate(value):
            self.assert_retained()
            self.assertEqual(self.functions_under_test['tool_text'](value.stdout),'first\nsecond\nthird\n')
            self.assertEqual(self.functions_under_test['tool_text'](value.stderr),'last\n')
        self.captured(validate=validate);self.assert_retained()

    def test_existing_label_refuses_before_another_transport_call(self):
        self.captured();self.assert_retained()
        with self.assertRaisesRegex(AssertionError,'no retry'):self.captured()
        self.assertEqual(len(self.calls),1);self.assert_retained()

    def test_exact_three_registrations_still_accept(self):
        self.stdout=''.join('    E: instrumentation (line=1)\n      A: android:name(0x01010003)="'+name+'"\n      A: android:targetPackage(0x01010021)="'+target+'"\n' for name,target in self.expected).encode();self.stderr=b''
        def validate(value):
            self.assert_retained('tests-manifest')
            self.functions_under_test['check_test_manifest'](self.functions_under_test['tool_text'](value.stdout))
        self.captured('tests-manifest',validate);self.assert_retained('tests-manifest')


if __name__ == '__main__':
    unittest.main(verbosity=2)
