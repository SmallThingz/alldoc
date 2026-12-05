"""Ten focused metadata controls; never call qualify, class walks or SDK recipes."""
from pathlib import Path, PurePosixPath
import copy
import hashlib
import json
import sys
import unittest

ROOT = Path(__file__).resolve().parent
INPUTS = json.loads((ROOT / 'TEST-INPUTS.json').read_bytes())
for row in INPUTS['implementationSources']:
    raw = Path(row['path']).read_bytes()
    if len(raw) != row['bytes'] or hashlib.sha256(raw).hexdigest() != row['sha256']:
        raise ValueError('Reviewed implementation Source changed')
sys.path.insert(0, str(ROOT))
import qa_host_k2_binding as qa
import ordinary_k2_binding as baseline


def need(value, message):
    if not value:
        raise ValueError(message)


def identity(row):
    return {key: row[key] for key in ('path', 'bytes', 'sha256')}


def safe_name(name):
    p = PurePosixPath(name)
    need(p.parts and not p.is_absolute() and '..' not in p.parts and p.as_posix() == name, 'Unsafe name')
    return name


class Fixture:
    def __init__(self):
        self.documents = {}
        for row in INPUTS['metadataPins']:
            raw = Path(row['path']).read_bytes()
            need(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256'], 'Closed fixture pin changed')
            self.documents[row['path']] = json.loads(raw)
        self.b = copy.deepcopy(self.documents[INPUTS['binding']['path']])

    def read(self, row):
        return copy.deepcopy(self.documents[row['path']])

    def chain(self):
        d = qa.capture(self.b, self.read, need)
        delta, old = qa.source_generation(self.b, d, self.read, need, identity)
        generated = self.read(d['sourceInputs']['testJavaProfile'])['file']
        counts, selected, declared, owners = qa.counts(d['sourceInputs'], d['actualSourceGeneration'], delta, generated, need, identity)
        app = self.read(self.b['fullAppBinding'])
        qa.argv(self.b, d, delta, old, app, self.read, need, baseline.ordinary_argv)
        java_root = Path(d['sourceInputs']['reusedTestJavaOnlyClassesRoot'])
        item = {'destination': self.b['classesRoot'], 'files': self.b['outputFiles'],
                'module': {'name': d['sourceInputs']['expectedModule'], 'file': self.b['module']},
                'javaFiles': {Path(r['path']).relative_to(java_root).as_posix(): r for r in d['sourceInputs']['reusedTestJavaOnlyClasses']}}
        qa.output_inventory(self.b, item, d['sourceInputs'], d, owners, need, safe_name)
        return d, delta, old, counts, item


class QaHostMetadataControls(unittest.TestCase):
    def setUp(self):
        self.f = Fixture()

    def test_positive_literal_capture_source_counts_argv_and_flat_output(self):
        d, delta, old, counts, item = self.f.chain()
        self.assertEqual(counts, self.f.b['counts'])
        self.assertEqual(len(item['files']), d['result']['outputCount'])
        self.assertEqual(d['actualSourceGeneration']['physicalSourceBytes'], delta['derivedCounts']['sourceBytes'])

    def test_wrong_legacy_kind_refused(self):
        self.f.b['kind'] = 'ORDINARY_FULL_CANONICAL_K2_TEST_ACTUAL_BINDING'
        with self.assertRaises(ValueError):
            self.f.chain()

    def test_foreign_compiler_pid_refused(self):
        self.f.documents[self.f.b['actualProcess']['path']]['compilerPid'] += 1
        with self.assertRaises(ValueError):
            self.f.chain()

    def test_foreign_source_council_manifest_pin_refused(self):
        self.f.documents[self.f.b['featureSourceCouncil']['path']]['sourceManifest'] = self.f.b['oldOutputBindingKeep']
        with self.assertRaises(ValueError):
            self.f.chain()

    def test_foreign_source_argv_and_self_consistent_ledger_refused(self):
        actual = self.f.documents[self.f.b['actualCommand']['path']]
        entry = actual['twoWholeSourceAndFourPrivatePathChangesOnly'][-1]
        foreign = entry['new'] + '.foreign'
        actual['argv'][entry['index']] = foreign
        self.f.documents[self.f.b['actualProcess']['path']]['argv'][entry['index']] = foreign
        entry['new'] = foreign
        with self.assertRaises(ValueError):
            self.f.chain()

    def test_reversed_actual_friend_order_refused(self):
        actual = self.f.documents[self.f.b['actualCommand']['path']]
        index = next(i for i, value in enumerate(actual['argv']) if value.startswith('-Xfriend-paths='))
        value = actual['argv'][index]
        actual['argv'][index] = '-Xfriend-paths=' + ','.join(reversed(value.split('=', 1)[1].split(',')))
        self.f.documents[self.f.b['actualProcess']['path']]['argv'][index] = actual['argv'][index]
        with self.assertRaises(ValueError):
            self.f.chain()

    def test_generated_java_bytes_not_physical_source_bytes(self):
        generation = self.f.documents[self.f.b['actualSourceGeneration']['path']]
        generation['physicalSourceBytes'] = generation['inclusiveK2SourceBytes']
        with self.assertRaises(ValueError):
            self.f.chain()

    def test_third_unreviewed_source_replacement_refused(self):
        generation = self.f.documents[self.f.b['actualSourceGeneration']['path']]
        delta = self.f.documents[generation['privateTwoWholeSourceDelta']['path']]
        delta['replacements'].append(copy.deepcopy(delta['replacements'][0]))
        with self.assertRaises(ValueError):
            self.f.chain()

    def test_foreign_output_module_pin_refused(self):
        self.f.b['module'] = copy.deepcopy(self.f.b['module'])
        self.f.b['module']['sha256'] = '0' * 64
        with self.assertRaises(ValueError):
            self.f.chain()

    def test_original_after_bookend_source_mismatch_refused(self):
        generation = self.f.documents[self.f.b['actualSourceGeneration']['path']]
        after = self.f.documents[generation['after']['path']]
        source = generation['testKotlinSources'][0]['path']
        after['files'][source] = copy.deepcopy(after['files'][source])
        after['files'][source]['sha256'] = '0' * 64
        with self.assertRaises(ValueError):
            self.f.chain()


if __name__ == '__main__':
    unittest.main(verbosity=2)
