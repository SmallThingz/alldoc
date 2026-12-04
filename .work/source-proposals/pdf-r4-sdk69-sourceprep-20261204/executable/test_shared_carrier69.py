"""Reviewed synthetic DATA scope only: actual pure carrier helper; no SDK/parser/artifact/retained qualifier."""
import copy
import hashlib
import json
from pathlib import Path
import unittest

HELPER_PIN = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/pdf-r4-sdk69-sourceprep-20261204/executable/shared_carrier69.py', 'bytes': 7535, 'sha256': '0809909fe430b142a12e10c3078d6b1b77485666b39726ab5b8f480901ae2221'}
CONTEXT_PIN = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/pdf-r4-test69-operator-20261204-02/MATCHING-CLASS-CONTEXT.json', 'bytes':15792, 'sha256':'8fa39dab04dd1691ad6b135267106348d3a166bf0b6ca401d970398af8befb60'}


def need(ok, reason):
    if not ok:
        raise ValueError(reason)


def fixture():
    # Literal-owned receipt transport fixture, not an asserted actual receipt or crypto proof.
    def row(name):
        return dict(path='/owned/'+name,bytes=1,sha256='a'*64)
    app_jar = row('app/intermediates/compile_app_classes_jar/debug/bundleDebugClassesToCompileJar/classes.jar')
    app_r, runtime_r = row('app/ownR.jar'),row('app/runtimeR.jar')
    evidence_pin = row('new-role-evidence.json')
    context = dict(APP=dict(originalProvisionalProof=row('app-proof.json'),actualCompileJar=app_jar,
        actualOwnR=app_r,actualRuntimeR=runtime_r),UI=dict(originalUIOnlyClassData=row('ui-authority.json')))
    evidence = dict(matchingClassContext=CONTEXT_PIN,unsignedRoles=dict(target=row('NEW-app.apk'),tests=row('NEW-test.apk')),
        diagnostic=row('diagnostic.json'),carrierComparison=row('comparison.json'),ordinaryProducers=row('producers.json'),
        qualifiedByteProof=row('cohort.json'),ownedRRoots=row('r-roots.json'))
    names = ['synthetic.ApiA','synthetic.ApiB','synthetic.ApiC']  # Non654 complete carrier; no namespace waiver.
    defs_app = {name:dict(dex='classes17.dex',class_def_index=i,access_flags=4096) for i,name in enumerate(names)}
    defs_test = {name:dict(dex='classes23.dex',class_def_index=i,access_flags=4096) for i,name in enumerate(names)}
    overlap = [dict(binaryName=name,appDEX=defs_app[name],testDEX=defs_test[name])for name in names]
    diagnostic = dict(artifactBookendsMatch=True,sdkToolsRun=False,signing=False,
        maintainedDEXRecipe=dict(sha256='73d342bc6679c079680fa6b8b02043895a738f406699d86adabbb2c943043982'),
        qualifiedAPPClassOverlap=[],qualifiedUIClassOverlap=[],selectedOwnersInAPP=[],overlapCount=3,overlap=overlap,
        unsignedRoles={x['path']:x for x in evidence['unsignedRoles'].values()})
    comparison = dict(allOverlapsACC_SYNTHETIC=True,actualProductionOverlap=[],diagnosticSha256='a'*64,
        carrierPairs=[dict(appMember='classes17.dex',testMember='classes23.dex',overlapTypes=3,appBytes=99,testBytes=99,
            appSha256='b'*64,testSha256='b'*64,fullRawEqual=True)])
    roots = [dict(role=role,artifact=artifact,kind='jar',files=[dict(name=name,bytes=1,sha256='c'*64)]) for role,artifact,name in
        [('actualAppOwnR',app_r,'app/OwnR.class'),('actualAppRuntimeR',runtime_r,'app/RuntimeR.class')]]
    producers = dict(status='ACTUAL_NORMAL_AGP_OUTPUT_TO_APK_CARRIER_JOIN_NOT_SDK_PASS',producers=[
        dict(role='target',ordinaryAGPTask=':app:generateDebugGlobalSynthetics',taskLines=['> Task :app:generateDebugGlobalSynthetics'],
            APKMember='classes17.dex',fullRawComparisonToAPKMember=True,logs=[row('app.log')],
            artifact=dict(path='/owned/app/intermediates/global_synthetics_dex/debug/generateDebugGlobalSynthetics/classes.dex',bytes=99,sha256='b'*64)),
        dict(role='tests',ordinaryAGPTask=':app:generateDebugAndroidTestGlobalSynthetics',taskLines=['> Task :app:generateDebugAndroidTestGlobalSynthetics'],
            APKMember='classes23.dex',fullRawComparisonToAPKMember=True,logs=[row('test.log')],
            artifact=dict(path='/owned/app/intermediates/global_synthetics_dex/debugAndroidTest/generateDebugAndroidTestGlobalSynthetics/classes.dex',bytes=99,sha256='b'*64))])
    documents={CONTEXT_PIN['path']:context,evidence_pin['path']:evidence,
        '/owned/app-proof.json':dict(appFiles={'app/Production.class':{}},appJavaFiles={'app/Generated.class':{}}),
        '/owned/ui-authority.json':dict(outputByteProof=row('ui-proof.json')),
        '/owned/ui-proof.json':dict(uiFiles={'ui/Production.class':{}}),
        '/owned/cohort.json':dict(matchingClassContext=CONTEXT_PIN,appProof=row('app-proof.json'),uiAuthority=row('ui-authority.json')),
        '/owned/diagnostic.json':diagnostic,'/owned/comparison.json':comparison,'/owned/producers.json':producers,'/owned/r-roots.json':roots}
    record = dict(kind='EXACT_COMMON_GENERATED_CARRIER_RECORD_V1',evidence=evidence_pin,unsignedRoles=evidence['unsignedRoles'],
        ownedRRoots=roots,sharedTypes=names,classDefinitions=dict(target=defs_app,tests=defs_test),
        carriers=dict(target=dict(name='classes17.dex',bytes=99,sha256='b'*64,class_count=3),
                      tests=dict(name='classes23.dex',bytes=99,sha256='b'*64,class_count=3)))
    return dict(evidence=evidence,record=record,documents=documents,
        logs={'/owned/app.log':b'> Task :app:generateDebugGlobalSynthetics\n',
              '/owned/test.log':b'> Task :app:generateDebugAndroidTestGlobalSynthetics\n'},
        appTypes=names+['app.Production','app.Generated'],testTypes=names+['tests.Selected'],owners=['tests.Selected'],
        inventories=dict(target=[dict(name='classes17.dex',bytes=99,sha256='b'*64)],tests=[dict(name='classes23.dex',bytes=99,sha256='b'*64)]))


class CarrierContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        raw=Path(HELPER_PIN['path']).read_bytes()
        need(len(raw)==HELPER_PIN['bytes'] and hashlib.sha256(raw).hexdigest()==HELPER_PIN['sha256'],'Reviewed helper changed')
        namespace=dict(__name__='reviewed_carrier_data_only',__file__=HELPER_PIN['path'])
        exec(compile(raw,HELPER_PIN['path'],'exec'),namespace)
        cls.qualifier=staticmethod(namespace['qualify_common_carrier'])

    def call(self, data):
        def read(pin):
            return data['logs'][pin['path']] if pin['path'] in data['logs'] else json.dumps(data['documents'][pin['path']]).encode()
        return self.qualifier(data['evidence'],data['record'],data['appTypes'],data['testTypes'],data['inventories'],data['owners'],read,need)

    def rejects(self, data, predicate):
        with self.assertRaisesRegex(ValueError,predicate):
            self.call(data)

    def test_current_non654_whole_carrier(self):
        self.assertEqual(self.call(fixture()),{'synthetic.ApiA','synthetic.ApiB','synthetic.ApiC'})

    def test_foreign_cohort(self):
        d=fixture();d['evidence']['matchingClassContext']={'path':'/foreign'};self.rejects(d,'Foreign matching class cohort')

    def test_foreign_role(self):
        d=fixture();d['record']['unsignedRoles']=copy.deepcopy(d['record']['unsignedRoles']);d['record']['unsignedRoles']['target']['sha256']='f'*64
        self.rejects(d,'unsigned pair differs')

    def test_extra_class_definition(self):
        d=fixture();d['record']['classDefinitions']['tests']['synthetic.Extra']={'dex':'classes23.dex','class_def_index':3,'access_flags':4096}
        self.rejects(d,'ClassDefs')

    def test_missing_class_definition(self):
        d=fixture();del d['record']['classDefinitions']['tests']['synthetic.ApiC'];self.rejects(d,'ClassDefs')

    def test_nonsynthetic_even_when_diagnostic_agrees(self):
        d=fixture();d['record']['classDefinitions']['tests']['synthetic.ApiA']['access_flags']=1;self.rejects(d,'ClassDefs')

    def test_app_production_collision(self):
        d=fixture();d['testTypes'].append('app.Production');self.rejects(d,'APP or normal Java')

    def test_normal_java_collision(self):
        d=fixture();d['testTypes'].append('app.Generated');self.rejects(d,'APP or normal Java')

    def test_ui_production_collision(self):
        d=fixture();d['testTypes'].append('ui.Production');self.rejects(d,'UI production')

    def test_runtime_r_collision(self):
        d=fixture();d['testTypes'].append('app.RuntimeR');self.rejects(d,'owned R')

    def test_selected_owner_in_app(self):
        d=fixture();d['appTypes'].append('tests.Selected');self.rejects(d,'APP contains a selected test owner')

    def test_carrier_byte_mismatch(self):
        d=fixture();d['record']['carriers']['tests']['sha256']='f'*64;self.rejects(d,'whole-carrier identity')

    def test_full_carrier_membership_required(self):
        d=fixture();d['record']['carriers']['tests']['class_count']=4;self.rejects(d,'whole-carrier identity')

    def test_bare_plus_uptodate_is_not_one_execution(self):
        d=fixture();d['logs']['/owned/app.log']+=b'> Task :app:generateDebugGlobalSynthetics UP-TO-DATE\n';self.rejects(d,'not executed bare exactly once')

    def test_wrong_ordinary_producer_path(self):
        d=fixture();d['documents']['/owned/producers.json']['producers'][0]['artifact']['path']='/owned/foreign/classes.dex';self.rejects(d,'output/task join')

    def test_other_overlap_refuses(self):
        d=fixture();d['appTypes'].append('other.Overlap');d['testTypes'].append('other.Overlap');self.rejects(d,'Unqualified additional')


if __name__ == '__main__':
    unittest.main(verbosity=2)
