"""One bounded adopted-helper contract suite; receipts and source text only."""
import hashlib
import importlib.util
import json
from pathlib import Path
import sys
import unittest

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
PROPOSAL = HERE.parent
COMBINED = PROPOSAL.parent
CUSTODY = Path('/workspace/alldoc/.work/qualification/r6-needed-capacity-proposal-20261203')
CODE = {
    COMBINED / 'sdk-metadata/verify_combined39.py': '406c139d071921e4540b454d9728546a2fdff0c5bd0c9ae58070271eda342635',
    COMBINED / 'source-set.init.gradle': '3c09d7c3586002f74209aecdfca25d5cd8d760676f91e4d58b9126c8a13ad00d',
    PROPOSAL / 'recovered_classdata.py': '6b6efa37774b47beb20d2d5155d3a74c823c8f44f40a21f03e9284ab195f59a2',
}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def pinned_json(row):
    path = Path(row['path'])
    require(path.suffix == '.json' and path.is_file() and path.stat().st_size <= 2097152,
            'Only bounded JSON receipts allowed')
    raw = path.read_bytes()
    require(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256'], 'Receipt pin differs')
    return json.loads(raw)


class RecoveredContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        for path, digest in CODE.items():
            require(hashlib.sha256(path.read_bytes()).hexdigest() == digest, 'Adopted source pin differs')
        spec = importlib.util.spec_from_file_location('adopted_recovered_classdata', PROPOSAL / 'recovered_classdata.py')
        cls.production = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.production)
        raw = (PROPOSAL / 'RECOVERED-CLASSDATA.json').read_bytes()
        require(hashlib.sha256(raw).hexdigest() == 'ab06b8b4216fa4ad0ed884fa994ca4a893e90de4a0248f375fe6329e600c7111',
                'Reviewed descriptor differs')
        cls.data = json.loads(raw)
        cls.consumer = json.loads((PROPOSAL / 'CONSUMER-DATA.json').read_bytes())

    def view(self, overrides=None, descriptor=None):
        def read(row):
            actual = pinned_json(row)
            return (overrides or {}).get(row['path'], actual)
        return self.production.recovered_view(descriptor or self.data, read, require)

    def changed_receipt(self, key, **values):
        row = self.data[key]
        altered = dict(pinned_json(row), **values)
        return {row['path']: altered}

    def test_actual_root_preserves_failure_and_eight_roles(self):
        actual = self.view()
        self.assertEqual(actual['state'], 'RECOVERED_CLASSDATA')
        self.assertEqual(actual['qualification'], self.data['qualification'])
        self.assertFalse(actual['qualification']['sourceBuildPassed'])
        self.assertEqual(actual['qualification']['gradleExitCode'], 1)
        self.assertEqual(actual['qualification']['originalClosure'],
                         'UNKNOWN_ZERO_RESULT_ZERO_RELEASE_PARTIAL_GUARDS_AFTER')
        self.assertEqual(actual['inheritedOutputScope'], 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK')
        self.assertEqual(len(self.data['outputRoleFields']), 8)
        for field in self.data['outputRoleFields']:
            self.assertIsNotNone(actual['outputs'][field])
        self.assertIn('actualAppRuntimeR', self.data['outputRoleFields'])
        self.assertEqual(actual['outputByteProof'], self.data['outputByteProof'])

    def test_contradictory_gradle_and_status_refused(self):
        for values in ({'gradlePassed': True}, {'gradleExitCode': 0}, {'sourceBuildPassed': True},
                       {'status': 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK'}):
            with self.subTest(values=values):
                with self.assertRaisesRegex(ValueError, 'Recovered failure facts differ'):
                    self.view(self.changed_receipt('rootResult', **values))

    def test_wrong_pin_refused_before_json_override(self):
        descriptor = dict(self.data, rootResult=dict(self.data['rootResult'], sha256='0' * 64))
        with self.assertRaisesRegex(ValueError, 'Receipt pin differs'):
            self.view(descriptor=descriptor)

    def test_contradictory_fresh_guard_flags_refused(self):
        for field in ('matchesFreshBefore', 'noParentPhaseWrites', 'originalCompileClosureStillUnknown'):
            with self.subTest(field=field):
                with self.assertRaisesRegex(ValueError, 'Recovered fresh data closure differs'):
                    self.view(self.changed_receipt('freshGuardClosure', **{field: False}))

    def test_wrong_release_scope_refused(self):
        with self.assertRaisesRegex(ValueError, 'Proof-only terminal/release cannot replace'):
            self.view(self.changed_receipt('release', scope='ORIGINAL_GRADLE_RELEASE'))

    def test_original_terminal_cannot_be_zero(self):
        provenance = pinned_json(self.data['classProvenance'])
        row = provenance['actualTerminal']
        overrides = {row['path']: dict(pinned_json(row), exitCode=0)}
        with self.assertRaisesRegex(ValueError, 'Original execution facts differ'):
            self.view(overrides)

    def test_changed_compiled_cohort_refused(self):
        descriptor = dict(self.data, compiledCohort=dict(self.data['compiledCohort'], uiCommit='0c89035943edd2177c7bbef1669957468fec11bc'))
        with self.assertRaisesRegex(ValueError, 'Compiled source cohort differs'):
            self.view(descriptor=descriptor)

    def test_source_set_text_and_actual_raw_ui_resolution(self):
        actual = self.view()
        raw = pinned_json(self.data['compilerEvidence']['uiOutputs'])
        self.assertEqual(actual['uiOutputs'], raw)
        self.assertEqual(raw['physicalPath'], actual['outputs']['uiDestination'])
        for selected in ('buttonClass', 'moduleMetadata'):
            row = self.consumer['ui420'][selected]
            self.assertEqual([r for r in raw['files'] if r['relativePath'] == row['relativePath']], [row])
        self.assertIsNone(self.consumer['targetApp']['normalFriends'])
        self.assertFalse(self.consumer['targetApp']['normalFriendsObserved'])
        source = (COMBINED / 'source-set.init.gradle').read_text()
        self.assertIn("produced = [destination: raw]", source)
        self.assertIn("produced.destination?.files instanceof List", source)
        self.assertIn("kotlinTask.friendPaths.from(ui.classpathRoot.path)", source)
        self.assertIn("baselineFiles == baselineProvider", source)

    def test_operative_recipe_separates_selection_and_cache_transition(self):
        config = json.loads((COMBINED / 'sdk-metadata/CONFIG.json').read_bytes())
        recipe = config['recipes']['recoveredClassData']
        self.assertEqual(recipe['path'], str(PROPOSAL / 'recovered_classdata.py'))
        self.assertEqual(recipe['sha256'], CODE[PROPOSAL / 'recovered_classdata.py'])
        self.assertIsNone(config['actual'])
        self.assertEqual(config['sourcePins']['sha256'], '3973d666a8bd3fb60eb25f980858fc63496fc242e4bafdc0e31c6ef4fb648c61')
        source = pinned_json(config['sourcePins'])
        self.assertEqual((source['sourceFileCount'], source['expectedOwnedTestAnnotations']), (19, 39))
        for path, digest in [(COMBINED / 'compiler-graph.init.gradle', '9387b7b6371cdd4b9a4e313e2c2b07da6af1ac8877c641578a275130c6767b9d'),
                             (COMBINED / 'sdk-metadata/METADATA-SCHEMA.json', '82abd0aa735ffd5271d7bbc05a3dfeccfe7ff601a9354c980c3565f07c4e4959')]:
            self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(), digest)
        custody_path = CUSTODY / 'PHASE03-NEW-APP-KOTLIN-CACHE-CUSTODY-20261204-01.json'
        final_path = CUSTODY / 'PHASE03-NEW-APP-KOTLIN-CACHE-FINAL-READBACK-20261204-01.json'
        custody = pinned_json(dict(path=str(custody_path), bytes=3672, sha256='d9d037f7586b6bcc6663b2fae40a2a5c5d804a1b46d0a73526d92dc3c408c72d'))
        final = pinned_json(dict(path=str(final_path), bytes=2132, sha256='593beae2241eabe0108c80d6ad5f27d84818ece43eb10b189e6b46efd877543d'))
        self.assertEqual(custody['rootProofResultHistorical'], self.data['rootResult'])
        self.assertEqual(final['historicalRootProofNotRewritten'], self.data['rootResult'])
        self.assertEqual((custody['removedLeaves'], custody['removedEmptyDirectories']), (139, 8))
        self.assertEqual(final['newAppOutputTreeBaseline'], custody['newAppOutputTreeBaseline'])
        self.assertEqual(custody['newAppOutputTreeBaseline']['items'], 2410)
        self.assertEqual(custody['unchangedUiOutputTreeBaseline']['items'], 1830)
        self.assertEqual(custody['rootProofWholeOutputTreeSummaryRemainsHistorical']['appOutput']['items'], 2549)


if __name__ == '__main__':
    unittest.main(verbosity=2)
