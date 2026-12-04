"""Synthetic receipt maps only; never call SDK, full byte qualifier, signer or phone code."""
import copy
import hashlib
import json
from pathlib import Path
import unittest

HERE = Path(__file__).resolve().parent


def require(ok, message):
    if not ok:
        raise ValueError(message)


def load_sources():
    contract = json.loads((HERE / 'TEST-SOURCE-PINS.json').read_bytes())
    modules = {}
    for name, row in contract.items():
        raw = Path(row['path']).read_bytes()
        require(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256'], 'Test source changed')
        ns = {'__name__': 'synthetic_' + name, '__file__': row['path']}
        exec(compile(raw, row['path'], 'exec'), ns)
        modules[name] = ns
    return modules


class ProfileContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.modules = load_sources()

    def setUp(self):
        self.raw = {}
        self.serial = 0
        self.selectors = ['app.smallthingz.alldoc.Alpha#a', 'app.smallthingz.alldoc.Alpha#b', 'smallthingz.Beta#c']
        self.owners = {'app.smallthingz.alldoc.Alpha': 2, 'smallthingz.Beta': 1}
        self.source_pin = self.fixed('/synthetic/SOURCE.json')
        rows = [self.put(b'Kotlin A', '/synthetic/A.kt'), self.put(b'Kotlin B', '/synthetic/B.kt')]
        self.source = dict(kotlinSources=rows, javaSources=[], sourceFileCount=2, sourceBytes=16,
            selectedCount=3, selectedAppCount=2, selectedUiCount=1, selectedOwnerCount=2,
            selectedOwnerMethods={'app.smallthingz.alldoc.Alpha': ['a', 'b'], 'smallthingz.Beta': ['c']},
            selectors=self.selectors, expectedOwnedTestAnnotations=4,
            expectedOwnedTestAnnotationsByClass={'app.smallthingz.alldoc.Alpha': 3, 'smallthingz.Beta': 1},
            manifest=self.put(b'Manifest'), serviceRegistration=self.put(b'Service'))
        self.selector_document = dict(sourcePins=self.source_pin, selectors=self.selectors, ownerCounts=self.owners)
        self.declarations = dict(sourcePins=self.source_pin, selected=self.selectors, sourceDeclarations=4,
            byOwner={'app.smallthingz.alldoc.Alpha': ['a', 'b', 'unselected'], 'smallthingz.Beta': ['c']})
        overlay_row = self.put(b'APP source')
        self.profile = dict(schemaVersion=1, kind='CURRENT_COHORT_PROFILE',
            sourceBasis='MIXED_PINNED_SOURCE_CLOSURE_NOT_SINGLE_GIT_SNAPSHOT', sourcePins=self.source_pin,
            selectors=None, sourceDeclarations=None, appSourceOverlay=self.put(dict(kotlinSourceCount=1, selectedSources=[overlay_row])),
            sourceAdoptions=[self.put(dict(kind='synthetic_adoption'))], classData=None,
            appOriginMode='CURRENT_CLOSED_MATCHING_COMMAND', uiAuthority=self.put(dict(kind='synthetic_UI')),
            metadataSchema=self.put(dict(type='object')), caseProfiles=None)
        self.cases = dict(sourcePins=self.source_pin, selectors=self.selectors,
            profiles={s: dict(route='external_unqualified', qualification='UNQUALIFIED_PER_CASE_NO_RUNTIME_PASS') for s in self.selectors})

    def fixed(self, path):
        return dict(path=path, bytes=1, sha256='1' * 64)

    def put(self, value, path=None):
        self.serial += 1
        raw = value if isinstance(value, bytes) else json.dumps(value, sort_keys=True).encode()
        path = path or '/synthetic/row-' + str(self.serial)
        self.raw[path] = raw
        return dict(path=path, bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())

    def read(self, row):
        raw = self.raw[row['path']]
        require(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256'], 'Synthetic pin changed')
        return raw

    def source_view(self, **kwargs):
        self.source_pin = self.put(self.source, '/synthetic/SOURCE.json')
        self.profile['sourcePins'] = self.source_pin
        self.selector_document['sourcePins'] = self.source_pin
        self.declarations['sourcePins'] = self.source_pin
        self.cases['sourcePins'] = self.source_pin
        self.profile['selectors'] = self.put(self.selector_document)
        self.profile['sourceDeclarations'] = self.put(self.declarations)
        self.profile['caseProfiles'] = self.put(self.cases)
        return self.modules['profile']['source_view'](self.put(self.profile), self.read, require, **kwargs)

    def closed(self, change=None):
        c = self.source_view()
        p, counts = c['profile'], c['counts']
        binding = dict(sourcePins=p['sourcePins'], appOriginMode=p['appOriginMode'], uiAuthority=p['uiAuthority'])
        for key in ('compileResult', 'compileTerminal', 'compileGuards', 'compileRelease', 'compileClosure', 'matchingClassContext', 'appProof'):
            binding[key] = self.fixed('/synthetic/phase/' + key)
        app = dict(kind='IN_GRAPH_APP_CLASSDATA', status='PROVISIONAL_PRODUCER_OUTPUT_NOT_COMMAND_TERMINAL',
            gradleCommandPassed=None, test=None, apk=None, runtime=None, sourceOverlay=p['appSourceOverlay'],
            actualAppCompileJar=self.fixed('/synthetic/fresh.jar'), phase='/synthetic/phase', bindingsSha256='b' * 64)
        result = dict(status='MATCHING_APP_TEST_CLASSES_COMPILED_NOT_APK_NOT_RUNTIME', exitCode=0, gradleExitCode=0, driverExitCode=0,
            terminal=binding['compileTerminal'], guardsAfter=binding['compileGuards'], apkProduced=False, runtimeVerified=False,
            selectedMethods=self.selectors, selectedMethodCount=counts['selectedTotal'], sourceExpectedTestDeclarations=counts['sourceTestDeclarations'],
            provisionalAppClassData=binding['appProof'], appCompileJar=app['actualAppCompileJar'], appOriginMode=p['appOriginMode'], freshAppProductionRequired=True,
            taskLines={t: ['> Task ' + t] for t in (':app:compileDebugKotlin', ':app:compileDebugJavaWithJavac', ':app:bundleDebugClassesToCompileJar')})
        context = dict(schema=1, status='ACTUAL_MATCHING_APP_TEST_CLASSDATA_NOT_APK_NOT_RUNTIME', sourcePins=p['sourcePins'],
            appOriginMode=p['appOriginMode'], rootResult=binding['compileResult'], rootTerminal=binding['compileTerminal'], rootGuardsAfter=binding['compileGuards'],
            rootRelease=binding['compileRelease'], APK=None, SDK=None, JUnit=None, device=None, runtime=None, signing=None, bindings={'sha256': 'b' * 64},
            APP=dict(appProof=binding['appProof'], wholeOriginCommandPassed=True, freshAppProductionCompleted=True))
        closure = dict(status='CURRENT_MATCHING_COMPILE_CLOSED_PHASE_FILES_CATALOGUED', exitCode=0, sourceOnlyQualification=False,
            sourcePins=p['sourcePins'], appOriginMode=p['appOriginMode'], excludedOwnFinalRecords=['CLOSURE.json', 'CLASSDATA.json'],
            phaseFiles=[self.fixed('/synthetic/phase/one')], phaseFileCount=1, result=binding['compileResult'], terminal=binding['compileTerminal'],
            guardsAfter=binding['compileGuards'], release=binding['compileRelease'], matchingClassContext=binding['matchingClassContext'])
        documents = dict(compileResult=result, compileTerminal={'exitCode': 0}, compileGuards={'matches': True},
            compileRelease={'released': True, 'result': binding['compileResult']}, compileClosure=closure, matchingClassContext=context, appProof=app)
        if change:
            change(c, binding, documents)
        by_path = {binding[k]['path']: value for k, value in documents.items()}
        def no_recipe(name):
            raise AssertionError('No partial qualifier or payload recipe in these current-mode tests: ' + name)
        return self.modules['view']['closed_view'](binding, lambda row: by_path[row['path']], no_recipe, require, c), documents

    def test_derived_counts_separate_selection_from_full_declarations(self):
        c = self.source_view()
        self.assertEqual((c['counts']['selectedTotal'], c['counts']['sourceTestDeclarations'], c['counts']['sourceFileCount']), (3, 4, 2))

    def test_wrong_source_bytes_refused(self):
        self.source['sourceBytes'] += 1
        with self.assertRaisesRegex(ValueError, 'metrics'):
            self.source_view()

    def test_foreign_selector_union_refused(self):
        self.selector_document['selectors'] = self.selectors[:-1]
        with self.assertRaisesRegex(ValueError, 'inventory'):
            self.source_view()

    def test_declaration_count_cannot_be_selected_count(self):
        self.declarations['sourceDeclarations'] = len(self.selectors)
        with self.assertRaisesRegex(ValueError, 'inventory'):
            self.source_view()

    def test_unknown_origin_refused(self):
        self.profile['appOriginMode'] = 'FALLBACK'
        with self.assertRaisesRegex(ValueError, 'origin'):
            self.source_view()

    def test_extra_profile_key_refused(self):
        self.profile['defaultSelectedCount'] = 73
        with self.assertRaisesRegex(ValueError, 'shape'):
            self.source_view()

    def test_unbound_compile_refused_only_when_requested(self):
        self.source_view()
        with self.assertRaisesRegex(ValueError, 'UNBOUND'):
            self.source_view(need_compile=True)

    def test_unknown_case_route_refused(self):
        self.cases['profiles'][self.selectors[0]]['route'] = 'generic_success'
        with self.assertRaisesRegex(ValueError, 'per-case'):
            self.source_view(need_cases=True)

    def test_unqualified_case_stays_explicit(self):
        c = self.source_view(need_cases=True)
        self.assertEqual({v['route'] for v in c['cases']['profiles'].values()}, {'external_unqualified'})
        self.assertNotIn('runtimePassed', c)

    def test_missing_case_refused(self):
        del self.cases['profiles'][self.selectors[-1]]
        with self.assertRaisesRegex(ValueError, 'per-case'):
            self.source_view(need_cases=True)

    def metadata(self, c):
        p, counts = c['profile'], c['counts']
        return dict(schemaVersion=1, status=self.modules['profile']['STATUS'], scope=self.modules['profile']['SCOPE'], errors=[],
            inputs={c['profilePin']['path']: c['profilePin']},
            source=dict(sourcePins=p['sourcePins'], selectorManifest=p['selectors'], supportProjections=p['sourcePins'], appSourceOverlay=p['appSourceOverlay']),
            selection=dict(selectedTotal=counts['selectedTotal'], appNamespace=counts['appNamespace'], uiComponent=counts['uiComponent'],
                ownerCounts=c['owners'], selectors=c['selectors'], ownerDefinitions={o: {} for o in c['owners']}),
            closure={k: counts[k] for k in ('sourceFileCount', 'kotlinSourceCount', 'javaSourceCount', 'sourceBytes', 'sourceTestDeclarations')},
            compiler=dict(originAppProducerWholeCommandPassed=True, matchingClassCommandPassed=True))

    def test_measured_metadata_joins_dynamic_source(self):
        c = self.source_view()
        m = self.metadata(c)
        self.assertIs(self.modules['profile']['metadata_view'](m, c, require), m)

    def test_foreign_measured_count_refused(self):
        c = self.source_view()
        m = self.metadata(c)
        m['selection']['selectedTotal'] += 1
        with self.assertRaisesRegex(ValueError, 'selection'):
            self.modules['profile']['metadata_view'](m, c, require)

    def test_old_failed_origin_cannot_label_current_metadata(self):
        c = self.source_view()
        m = self.metadata(c)
        m['compiler']['originAppProducerWholeCommandPassed'] = False
        with self.assertRaisesRegex(ValueError, 'origin'):
            self.modules['profile']['metadata_view'](m, c, require)

    def test_current_closed_origin_and_provisional_scope(self):
        view, documents = self.closed()
        self.assertTrue(view['originalAppCommandPassed'])
        self.assertFalse(view['currentBytesValidated'])
        self.assertIsNone(documents['appProof']['gradleCommandPassed'])

    def test_foreign_producer_phase_refused(self):
        with self.assertRaisesRegex(ValueError, 'belong'):
            self.closed(lambda c, b, d: d['appProof'].update(phase='/synthetic/foreign'))

    def test_provisional_relabelled_pass_refused(self):
        with self.assertRaisesRegex(ValueError, 'Provisional'):
            self.closed(lambda c, b, d: d['appProof'].update(gradleCommandPassed=True))

    def test_failed_current_command_refused(self):
        with self.assertRaisesRegex(ValueError, 'successful'):
            self.closed(lambda c, b, d: d['compileResult'].update(exitCode=1))

    def test_dynamic_catalogue_count_must_match(self):
        with self.assertRaisesRegex(ValueError, 'catalogue'):
            self.closed(lambda c, b, d: d['compileClosure'].update(phaseFileCount=37))

    def test_cached_app_producer_is_not_fresh_current(self):
        with self.assertRaisesRegex(ValueError, 'bare'):
            self.closed(lambda c, b, d: d['compileResult']['taskLines'].update({':app:compileDebugKotlin': ['> Task :app:compileDebugKotlin UP-TO-DATE']}))


if __name__ == '__main__':
    unittest.main(verbosity=2)
