"""Bounded production-resolver DATA tests; no SDK/main/fixture/tool import."""
import copy
import hashlib
import importlib.util
import json
from pathlib import Path
import unittest

HERE = Path(__file__).resolve().parent
HELPER_SHA256 = '43e29669e0fa75c0f0a83e5f2759b80c2c6bed75b2f683e866ccae026b42a6c2'


def need(condition, message):
    if not condition:
        raise RuntimeError(message)


class CanonicalAssociationDataTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        helper = HERE / 'canonical_association.py'
        need(hashlib.sha256(helper.read_bytes()).hexdigest() == HELPER_SHA256, 'reviewed helper source differs')
        spec = importlib.util.spec_from_file_location('reviewed_canonical_data_helper', helper)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        cls.resolve = staticmethod(module.resolve_history_canonical)
        cls.descriptor = json.loads((HERE / 'CANONICAL-ASSOCIATION.json').read_text())
        cls.source_pin = cls.descriptor['compiledSource']
        cls.source = json.loads(Path(cls.source_pin['path']).read_bytes())

    def reader(self, overrides=None, corrupt=False):
        overrides = overrides or {}
        def read(row):
            path = Path(row['path'])
            need(path.suffix not in ('.apk', '.jar', '.class', '.so'), 'forbidden artifact data read')
            raw = path.read_bytes()
            checked = raw + b'x' if corrupt else raw
            need(len(checked) == row['bytes'] and hashlib.sha256(checked).hexdigest() == row['sha256'], 'data pin differs')
            # Semantic negatives mutate only in-memory values AFTER their original receipt pin is verified.
            value = overrides.get(row['path'], raw)
            return json.dumps(value).encode() if isinstance(value, (dict, list)) else value
        return read

    def call(self, descriptor=None, source=None, overrides=None, source_pin=None, corrupt=False):
        return self.resolve(descriptor or copy.deepcopy(self.descriptor),
                            source_pin or self.source_pin, source or copy.deepcopy(self.source),
                            self.reader(overrides, corrupt), need)

    def receipt(self, key):
        return json.loads(Path(self.descriptor[key]['path']).read_bytes())

    def changed_source(self, value):
        return {self.source_pin['path']: value}

    def test_actual_receipts_resolve_only_one_exact_history_role(self):
        resolved = self.call()
        self.assertEqual(self.descriptor['historicalCanonical'], resolved['historical'])
        self.assertEqual(self.descriptor['currentCanonical'], resolved['current'])
        self.assertEqual(4, len(self.source['requiredCanonicalPostimages']))
        self.assertEqual(20, self.source['sourceFileCount'])

    def test_wrong_source_pin_is_refused(self):
        wrong = dict(self.source_pin, sha256='0' * 64)
        with self.assertRaisesRegex(RuntimeError, 'Compiled source pin differs'):
            self.call(source_pin=wrong)

    def test_foreign_descriptor_path_is_refused(self):
        wrong = copy.deepcopy(self.descriptor)
        wrong['currentCanonical']['path'] += '.foreign'
        with self.assertRaisesRegex(RuntimeError, 'association anchors differ'):
            self.call(descriptor=wrong)

    def test_duplicate_history_canonical_row_is_refused(self):
        wrong = copy.deepcopy(self.source)
        wrong['requiredCanonicalPostimages'].append(self.descriptor['historicalCanonical'])
        with self.assertRaisesRegex(RuntimeError, 'row must occur once'):
            self.call(source=wrong, overrides=self.changed_source(wrong))

    def test_changed_other_canonical_row_is_refused(self):
        wrong = copy.deepcopy(self.source)
        wrong['requiredCanonicalPostimages'][0]['sha256'] = 'f' * 64
        with self.assertRaisesRegex(RuntimeError, 'Other historical canonical rows differ'):
            self.call(source=wrong, overrides=self.changed_source(wrong))

    def test_duplicate_private_selected_history_is_refused(self):
        wrong = copy.deepcopy(self.source)
        history = next(row for row in wrong['selectedSources'] if row['owner'].endswith('.MarkdownHistoryTextFieldTest'))
        wrong['selectedSources'].append(copy.deepcopy(history))
        with self.assertRaisesRegex(RuntimeError, 'Selected private History postimage differs'):
            self.call(source=wrong, overrides=self.changed_source(wrong))

    def test_third_text_edit_is_refused(self):
        path = self.descriptor['compiledPrivatePostimage']['path']
        wrong = Path(path).read_bytes() + b'\n'
        with self.assertRaisesRegex(RuntimeError, 'exact two-receiver transformation'):
            self.call(overrides={path: wrong})

    def test_false_adoption_guard_is_refused(self):
        wrong = self.receipt('adoption')
        wrong['guardsPreserved'] = False
        with self.assertRaisesRegex(RuntimeError, 'adoption guards or scope differ'):
            self.call(overrides={self.descriptor['adoption']['path']: wrong})

    def test_changed_bookend_guard_value_same_keys_is_refused(self):
        wrong = self.receipt('bookends')
        key = next(key for key, row in wrong['guardsAfter'].items() if 'sha256' in row)
        wrong['guardsAfter'][key]['sha256'] = 'e' * 64
        self.assertEqual(set(wrong['guardsBefore']), set(wrong['guardsAfter']))
        self.assertEqual([], wrong['unexpectedGuardChanges'])
        with self.assertRaisesRegex(RuntimeError, 'bookend closure differs'):
            self.call(overrides={self.descriptor['bookends']['path']: wrong})

    def test_failed_terminal_is_refused(self):
        wrong = self.receipt('terminal')
        wrong['exitCode'] = 1
        with self.assertRaisesRegex(RuntimeError, 'terminal/release join differs'):
            self.call(overrides={self.descriptor['terminal']['path']: wrong})

    def test_wrong_release_join_is_refused(self):
        wrong = self.receipt('release')
        wrong['adoption']['sha256'] = 'a' * 64
        with self.assertRaisesRegex(RuntimeError, 'terminal/release join differs'):
            self.call(overrides={self.descriptor['release']['path']: wrong})

    def test_bad_read_pin_is_refused(self):
        with self.assertRaisesRegex(RuntimeError, 'data pin differs'):
            self.call(corrupt=True)


if __name__ == '__main__':
    unittest.main(verbosity=2)
