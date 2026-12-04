"""Pure shared-carrier DATA cases from retained JSON only; no APK/DEX parser/SDK import."""
import copy
import hashlib
import importlib.util
import json
from pathlib import Path
import unittest

HERE = Path(__file__).resolve().parent
HELPER_SHA = '189c805919a264dd6d4b88f01e8c56a627e7edceaab632f18bfe74b2f1956be5'


def need(ok, message):
    if not ok:
        raise RuntimeError(message)


class SharedCarrierDataTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        path = HERE / 'shared_carrier.py'
        need(hashlib.sha256(path.read_bytes()).hexdigest() == HELPER_SHA, 'reviewed helper differs')
        spec = importlib.util.spec_from_file_location('reviewed_shared_carrier_data', path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        cls.qualify = staticmethod(module.qualify_common_carrier)
        cls.evidence_pin = module.EVIDENCE_PIN
        cls.evidence = json.loads(Path(cls.evidence_pin['path']).read_bytes())
        cls.diag = json.loads(Path(cls.evidence['diagnostic']['path']).read_bytes())
        cls.roots = json.loads(Path(cls.evidence['qualifiedByteProof']['path']).read_bytes())
        cls.r_roots = json.loads(Path(cls.evidence['ownedRRoots']['path']).read_bytes())
        cls.names = [row['binaryName'] for row in cls.diag['overlap']]
        # Actual complete carrier ClassDefs. Unit classification needs only the intersecting subset;
        # full APK inventories remain supplied by the unchanged maintained parser in SDK/fixture code.
        cls.record = {'kind':'EXACT_COMMON_GENERATED_CARRIER_RECORD_V1', 'evidence':cls.evidence_pin,
            'unsignedRoles':cls.evidence['unsignedRoles'], 'sharedTypes':cls.names, 'ownedRRoots':cls.r_roots,
            'classDefinitions': {role:{row['binaryName']:row[key] for row in cls.diag['overlap']}
                                  for role,key in [('target','appDEX'),('tests','testDEX')]},
            'carriers': {role:{'name':member,'bytes':104840,'sha256':'783102c9c2a13db908ad376ac228665fb444764dc7159bdf41ed137e9bab00d4','class_count':654}
                         for role,member in [('target','classes26.dex'),('tests','classes9.dex')]}}
        cls.owners = {'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest',
                      'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest',
                      'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest',
                      'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest',
                      'app.smallthingz.alldoc.ui.PdfCrossPageScanPinchTest'}

    def reader(self, overrides=None):
        overrides = overrides or {}
        def read(row):
            path = Path(row['path'])
            need(path.suffix in ('.json', '.log'), 'DATA reader forbids payload/tool files')
            raw = path.read_bytes()
            need(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256'], 'pin differs')
            value = overrides.get(row['path'], raw)
            return json.dumps(value).encode() if isinstance(value, (dict,list)) else value
        return read

    def call(self, record=None, app=None, tests=None, overrides=None, evidence=None):
        record = copy.deepcopy(self.record) if record is None else record
        inventories = {role:[copy.deepcopy(self.record['carriers'][role])] for role in ('target','tests')}
        return self.qualify(self.evidence if evidence is None else evidence, record,
            self.names if app is None else app, self.names if tests is None else tests,
            inventories, self.owners, self.reader(overrides), need)

    def test_actual_complete_carrier_qualifies_exact654_only(self):
        self.assertEqual(set(self.names), self.call())
        self.assertEqual(654, len(self.names))

    def test_unrecorded_android_family_overlap_is_rejected(self):
        extra = self.names + ['android.not_in_record.ExtraSynthetic']
        with self.assertRaisesRegex(RuntimeError, 'Unqualified additional'):
            self.call(app=extra, tests=extra)

    def test_wrong_whole_carrier_hash_member_and_count_rejected(self):
        for key,value in [('sha256','0'*64),('name','classes25.dex'),('class_count',653)]:
            with self.subTest(key=key):
                wrong = copy.deepcopy(self.record);wrong['carriers']['target'][key]=value
                with self.assertRaisesRegex(RuntimeError, 'whole-carrier identity differs'):
                    self.call(record=wrong)

    def test_nonsynthetic_member_is_rejected(self):
        wrong=copy.deepcopy(self.record);wrong['classDefinitions']['tests'][self.names[0]]['access_flags'] &= ~0x1000
        with self.assertRaisesRegex(RuntimeError, 'ClassDefs, indices or synthetic flags differ'):
            self.call(record=wrong)

    def test_missing_definition_and_index_hole_rejected(self):
        for mode in ('missing','index'):
            with self.subTest(mode=mode):
                wrong=copy.deepcopy(self.record)
                if mode=='missing':del wrong['classDefinitions']['target'][self.names[0]]
                else:wrong['classDefinitions']['target'][self.names[0]]['class_def_index']=999
                with self.assertRaisesRegex(RuntimeError, 'ClassDefs, indices or synthetic flags differ'):
                    self.call(record=wrong)

    def test_foreign_normal_producer_path_is_rejected(self):
        row=self.evidence['ordinaryProducers'];value=json.loads(Path(row['path']).read_bytes())
        value['producers'][0]['artifact']['path']='/foreign/generateDebugGlobalSynthetics/classes.dex'
        with self.assertRaisesRegex(RuntimeError, 'output/task join differs'):
            self.call(overrides={row['path']:value})

    def test_skipped_instead_of_bare_producer_log_is_rejected(self):
        producers=json.loads(Path(self.evidence['ordinaryProducers']['path']).read_bytes())
        log=producers['producers'][0]['logs'][0];raw=Path(log['path']).read_bytes()
        raw=raw.replace(b'> Task :app:generateDebugGlobalSynthetics\n',b'> Task :app:generateDebugGlobalSynthetics SKIPPED\n')
        with self.assertRaisesRegex(RuntimeError, 'not executed bare'):
            self.call(overrides={log['path']:raw})

    def test_bare_plus_uptodate_same_producer_is_rejected(self):
        producers=json.loads(Path(self.evidence['ordinaryProducers']['path']).read_bytes())
        log=producers['producers'][0]['logs'][0];raw=Path(log['path']).read_bytes()
        raw += b'\n> Task :app:generateDebugGlobalSynthetics UP-TO-DATE\n'
        with self.assertRaisesRegex(RuntimeError, 'not executed bare'):
            self.call(overrides={log['path']:raw})

    def test_owned_app_java_ui_r_and_selected_owner_always_rejected(self):
        def first_class(names):return next(name[:-6].replace('/','.') for name in names if name.endswith('.class'))
        cases=[('APP',first_class(self.roots['appFiles']),'APP or normal Java'),
               ('Java',first_class(self.roots['appJavaFiles']),'APP or normal Java'),
               ('UI',first_class(self.roots['uiFiles']),'UI production'),
               ('R',first_class(row['name'] for row in self.r_roots[0]['files']),'owned R')]
        for label,name,reason in cases:
            with self.subTest(kind=label):
                with self.assertRaisesRegex(RuntimeError, reason):self.call(tests=self.names+[name])
        with self.assertRaisesRegex(RuntimeError, 'selected test owner'):
            self.call(app=self.names+[next(iter(self.owners))])

    def test_wrong_unsigned_pair_is_rejected(self):
        wrong=copy.deepcopy(self.record);wrong['unsignedRoles']['target']['sha256']='1'*64
        with self.assertRaisesRegex(RuntimeError, 'unsigned pair differs'):self.call(record=wrong)

    def test_changed_owned_r_inventory_is_rejected(self):
        wrong=copy.deepcopy(self.record);wrong['ownedRRoots'][0]['files'].pop()
        with self.assertRaisesRegex(RuntimeError, 'owned R roots differ'):self.call(record=wrong)

    def test_unknown_evidence_mapping_is_rejected(self):
        wrong=copy.deepcopy(self.evidence);wrong['kind']='GENERIC_SYNTHETIC_WAIVER'
        with self.assertRaisesRegex(RuntimeError, 'evidence anchor differs'):self.call(evidence=wrong)

    def test_reported_production_overlap_is_rejected(self):
        row=self.evidence['carrierComparison'];value=json.loads(Path(row['path']).read_bytes());value['actualProductionOverlap']=['some.OwnedClass']
        with self.assertRaisesRegex(RuntimeError, 'comparison context differs'):self.call(overrides={row['path']:value})


if __name__ == '__main__':
    unittest.main(verbosity=2)
