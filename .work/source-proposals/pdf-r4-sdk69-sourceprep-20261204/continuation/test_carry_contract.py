"""Synthetic receipt-only DATA tests. Run only after exact source/test council; no SDK/APK/tool/device reads."""
import hashlib
import json
from pathlib import Path
import sys
import unittest

HERE = Path(__file__).resolve().parent
CARRY_SHA256 = 'a3e80d11726b7ceff6b4bd5b36a8f03d6538ce695d7ba0bbbe27c1bc69375086'  # Filled from the source freeze, never an actual SDK/signing pin.
INSTALLER_SHA256 = 'b52f322a3a0f000dfe415fe751284edd3fe3192f3277bc5de9e0e86a074fff39'
WORK = HERE / 'carry-data-tests-01'


def put(path, value):
    raw = (json.dumps(value, indent=2) + '\n').encode()
    path.write_bytes(raw)
    return dict(path=str(path), bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())


def fixture(name, change=None):
    root = WORK / name
    root.mkdir()
    cert = '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
    identity = lambda role: dict(path='/synthetic/' + role, bytes=11, sha256=hashlib.sha256(role.encode()).hexdigest())
    unsigned = {r:identity(r+'-unsigned') for r in ('target','tests')}
    signed = {r:identity(r+'-signed') for r in ('target','tests')}
    schema = put(root/'schema.json', dict(synthetic=True))
    signer = put(root/'signer.json', dict(synthetic=True))
    wrapper = put(root/'wrapper.json', dict(synthetic=True))
    council = put(root/'council.json', dict(synthetic=True))
    m = dict(status='PASS_UNSIGNED_PDF_R4_MATCHING69_METADATA', errors=[],
        artifacts=dict(unsignedRoles=unsigned,signedRoles=None),
        signing=dict(state='PENDING_ACTUAL_SIGNING',verifiedCertificateSha256=None,expectedCertificateSha256=cert))
    if change:
        change('metadata',m)
    metadata=put(root/'metadata.json',m)
    sdk=dict(status=m['status'],errors=[],exitCode=0,metadata=metadata)
    if change:
        change('sdk',sdk)
    sdk_pin=put(root/'sdk.json',sdk)
    sdk_release=put(root/'sdk-release.json',dict(released=True,result=sdk_pin))
    alignment=identity('alignment')
    binding=put(root/'bindings.json',dict(unsignedRoles=unsigned,expectedCertificateSha256=cert,alignmentResult=alignment))
    terminal=dict(exitCode=0)
    if change:
        change('terminal',terminal)
    terminal_pin=put(root/'terminal.json',terminal)
    before={'synthetic-input':identity('source')}
    before_pin=put(root/'before.json',before)
    after=dict(matches=True,files=before)
    if change:
        change('guards',after)
    after_pin=put(root/'after.json',after)
    pair=[]
    for role in ('target','tests'):
        row=dict(role=role,unsigned=unsigned[role],apk=signed[role],sourceSha256=unsigned[role]['sha256'],
            certificateSha256=cert,payloadEquality=True,fullZipPayloadEquality=True,
            unsignedMetadata=metadata,alignmentResult=alignment)
        if change:
            change(role,row)
        pair.append(row)
    pair_pin=put(root/'pair.json',pair)
    result=dict(status='SIGN_CLOSED',exitCode=0,signerLaunched=True,terminal=terminal_pin,signPair=pair_pin,
        bindings=binding,signer=signer,unsignedMetadata=metadata,unsignedRoles=unsigned,guardsAfter=after_pin)
    if change:
        change('result',result)
    result_pin=put(root/'result.json',result)
    release=dict(released=True,freshNonblockingLockAcquired=True,guardsMatch=True,result=result_pin)
    if change:
        change('release',release)
    release_pin=put(root/'release.json',release)
    return dict(schema=schema,unsignedMetadata=metadata,signResult=result_pin,signTerminal=terminal_pin,
        signRelease=release_pin,signPair=pair_pin,signerBindings=binding,signGuardsBefore=before_pin,
        signGuardsAfter=after_pin,sdkResult=sdk_pin,sdkRelease=sdk_release,
        signerSource=signer,signerWrapper=wrapper,signerCouncil=council,
        unsignedRoles=unsigned,signedRoles=signed,certificateSha256=cert)


class CarryContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        raw=(HERE/'produce_signed_carry.py').read_bytes()
        if not isinstance(CARRY_SHA256,str) or hashlib.sha256(raw).hexdigest()!=CARRY_SHA256:
            raise ValueError('Exact reviewed receipt-only carry source required')
        namespace=dict(__name__='reviewed_receipt_data_only',__file__=str(HERE/'produce_signed_carry.py'))
        exec(compile(raw,namespace['__file__'],'exec'),namespace)
        cls.produce=staticmethod(namespace['produce'])

    def rejects(self, name, change):
        with self.assertRaises(ValueError):
            self.produce(fixture(name,change))

    def test_matching_receipts(self):
        value=self.produce(fixture('positive'))
        self.assertEqual(value['status'],'PASS_ACTUAL_SIGNED_ROLE_PAYLOAD_CARRY')
        self.assertEqual(set(value['roles']),{'target','tests'})
        self.assertEqual(value['runtime'],'PENDING')

    def test_old39_status_refuses(self):
        self.rejects('old39',lambda k,d:d.update(status='PASS_UNSIGNED_R7_COMBINED39_METADATA') if k=='metadata' else None)

    def test_sdk_exit_refuses(self):
        self.rejects('sdk-fail',lambda k,d:d.update(exitCode=1) if k=='sdk' else None)

    def test_sign_terminal_fail_refuses(self):
        self.rejects('terminal-fail',lambda k,d:d.update(exitCode=1) if k=='terminal' else None)

    def test_release_not_closed_refuses(self):
        self.rejects('release-fail',lambda k,d:d.update(released=False) if k=='release' else None)

    def test_guard_drift_refuses(self):
        self.rejects('guard-drift',lambda k,d:d.update(files={}) if k=='guards' else None)

    def test_full_zip_false_refuses(self):
        self.rejects('zip-fail',lambda k,d:d.update(fullZipPayloadEquality=False) if k=='tests' else None)

    def test_certificate_mismatch_refuses(self):
        self.rejects('cert-mismatch',lambda k,d:d.update(certificateSha256='f'*64) if k=='target' else None)

    def test_wrong_unsigned_role_refuses(self):
        self.rejects('role-mismatch',lambda k,d:d.update(unsigned=dict(path='/foreign',bytes=1,sha256='f'*64)) if k=='tests' else None)

    def test_changed_pinned_receipt_refuses(self):
        d=fixture('pin-drift')
        Path(d['signTerminal']['path']).write_bytes(b'{}\n')
        with self.assertRaises(ValueError):
            self.produce(d)


class InstallerHeaderContract(unittest.TestCase):
    def setUp(self):
        raw=(HERE/'install_pair.py').read_bytes()
        if hashlib.sha256(raw).hexdigest()!=INSTALLER_SHA256:
            raise ValueError('Exact reviewed installer source required')
        self.ns=dict(__name__='reviewed_installer_header_data_only',__file__=str(HERE/'install_pair.py'))
        exec(compile(raw,self.ns['__file__'],'exec'),self.ns)

    def bind(self):
        self.ns['PACKAGES']={name:(1000+i,hashlib.sha256(name.encode()).hexdigest())
            for i,name in enumerate((self.ns['APP'],self.ns['TESTS'],self.ns['UIQA']))}
        self.ns['COHERENT_PAIR_JOIN']=dict(path='/synthetic/current-join.json',sha256='c'*64)
        self.ns['NEXT_SIGNED_PAIR']={r:dict(bytes=11,sha256=hashlib.sha256(r.encode()).hexdigest()) for r in ('target','tests')}

    def test_unbound_header_refuses_before_device(self):
        with self.assertRaisesRegex(RuntimeError,'UNBOUND'):
            self.ns['require_bound_pair']()

    def test_bound_synthetic_header(self):
        self.bind();self.ns['require_bound_pair'](self.ns['NEXT_SIGNED_PAIR'])

    def test_missing_uid_refuses(self):
        self.bind();self.ns['PACKAGES'][self.ns['UIQA']]=(None,'a'*64)
        with self.assertRaisesRegex(RuntimeError,'installed predecessors'):
            self.ns['require_bound_pair']()

    def test_same_pair_artifact_refuses(self):
        self.bind();self.ns['NEXT_SIGNED_PAIR']['tests']=self.ns['NEXT_SIGNED_PAIR']['target']
        with self.assertRaisesRegex(RuntimeError,'same artifact'):
            self.ns['require_bound_pair']()


if __name__=='__main__':
    WORK.mkdir(mode=0o700)  # Exclusive, retained including every negative fixture/result.
    with (WORK/'unittest.log').open('x') as stream:
        suite=unittest.TestSuite([unittest.defaultTestLoader.loadTestsFromTestCase(CarryContract), unittest.defaultTestLoader.loadTestsFromTestCase(InstallerHeaderContract)])
        result=unittest.TextTestRunner(stream=stream,verbosity=2).run(suite)
    value=dict(scope='SYNTHETIC_RECEIPT_DATA_ONLY',testsRun=result.testsRun,failures=len(result.failures),errors=len(result.errors),
        sdkToolsRun=False,signingExecuted=False,apkReads=False,adbCommands=False,deviceExecution=False)
    (WORK/'RESULT.json').write_text(json.dumps(value,indent=2)+'\n')
    print(json.dumps(value))
    sys.exit(0 if result.wasSuccessful() else 1)
