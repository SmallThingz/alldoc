"""Owned synthetic inventory data only: never call SDK inspect/main or load CONFIG."""
import hashlib
import importlib.util
from pathlib import Path
import sys
import tempfile
import unittest
import warnings
import zipfile

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('sdk39_inventory_production', HERE / 'verify_combined39.py')
production = importlib.util.module_from_spec(spec)
spec.loader.exec_module(production)

MODULE = 'META-INF/native-ui.kotlin_module'
BUTTON = 'smallthingz/ui/components/NativeMaterialButtonView.class'
MODULE_BYTES = b'owned synthetic kotlin module\x00\x01'
BUTTON_BYTES = b'\xca\xfe\xba\xbeowned synthetic button class'
RESOURCE_BYTES = b'owned resource\n'


def expected_entry(name, data):
    return dict(name=name, bytes=len(data), sha256=hashlib.sha256(data).hexdigest())


class JarInventoryDataTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.root = Path(tempfile.mkdtemp(prefix='jar-inventory-data-', dir=HERE))
        cls.serial = 0

    def archive(self, entries, suffix='.jar'):
        type(self).serial += 1
        path = self.root / (str(self.serial) + suffix)
        with warnings.catch_warnings():
            warnings.simplefilter('ignore', UserWarning)
            with zipfile.ZipFile(path, 'w') as archive:
                for name, data in entries:
                    archive.writestr(name, data)
        return dict(kind='jar', **production.artifact_pin(path))

    def test_complete_sorted_inventory_and_required_class_module_union(self):
        module = expected_entry(MODULE, MODULE_BYTES)
        button = expected_entry(BUTTON, BUTTON_BYTES)
        resource = expected_entry('assets/owned.txt', RESOURCE_BYTES)
        standalone = self.root / 'standalone.kotlin_module'
        standalone.write_bytes(MODULE_BYTES)
        standalone_pin = production.artifact_pin(standalone)
        self.assertEqual({key: standalone_pin[key] for key in ('bytes', 'sha256')},
                         {key: module[key] for key in ('bytes', 'sha256')})
        for suffix in ('.jar', '.zip'):
            with self.subTest(suffix=suffix):
                row = self.archive([(BUTTON, BUTTON_BYTES), ('assets/', b''),
                                    ('assets/owned.txt', RESOURCE_BYTES), (MODULE, MODULE_BYTES)], suffix)
                actual = production.normalized_root(row, [module, button])
                self.assertEqual(actual, dict(path=row['path'], kind='jar',
                    artifact={key: row[key] for key in ('path', 'bytes', 'sha256')},
                    files=[module, resource, button]))

    def test_whole_artifact_pin_mismatch_refused(self):
        row = self.archive([(MODULE, MODULE_BYTES)])
        row['sha256'] = '0' * 64
        with self.assertRaisesRegex(ValueError, 'JAR artifact pin differs'):
            production.normalized_root(row)

    def test_duplicate_member_names_refused(self):
        row = self.archive([(MODULE, MODULE_BYTES), (MODULE, b'different module')])
        with self.assertRaisesRegex(ValueError, 'Duplicate JAR entry'):
            production.normalized_root(row)

    def test_unsafe_and_noncanonical_names_refused(self):
        for name in ('/absolute.class', '../escape.class', 'a/../escape.class',
                     'a//shadow.class', './shadow.class', 'a\\shadow.class', 'C:/shadow.class', '.', './'):
            with self.subTest(name=name):
                row = self.archive([(name, b'owned unsafe path')])
                with self.assertRaisesRegex(ValueError, 'Unsafe or noncanonical JAR entry'):
                    production.normalized_root(row)

    def test_empty_and_directory_only_archives_refused(self):
        for entries in ([], [('META-INF/', b'')]):
            with self.subTest(entries=entries):
                row = self.archive(entries)
                with self.assertRaisesRegex(ValueError, 'Empty JAR inventory'):
                    production.normalized_root(row)

    def test_required_standalone_module_or_output_class_mismatch_refused(self):
        row = self.archive([(MODULE, MODULE_BYTES), (BUTTON, BUTTON_BYTES)])
        for name, data in ((MODULE, b'wrong standalone module'), (BUTTON, b'wrong compiled class'),
                           ('missing.class', BUTTON_BYTES)):
            with self.subTest(name=name):
                with self.assertRaisesRegex(ValueError, 'Required class/module inventory row differs'):
                    production.normalized_root(row, [expected_entry(name, data)])

    def test_directory_behavior_and_stale_child_refusal_preserved(self):
        directory = self.root / 'directory'
        (directory / 'META-INF').mkdir(parents=True)
        child = directory / MODULE
        child.write_bytes(MODULE_BYTES)
        module = expected_entry(MODULE, MODULE_BYTES)
        row = dict(path=str(directory), kind='directory',
                   files=[dict(relativePath=MODULE, bytes=module['bytes'], sha256=module['sha256'])])
        self.assertEqual(production.normalized_root(row, [module]),
                         dict(path=str(directory), kind='directory', artifact=None, files=[module]))
        child.write_bytes(b'changed owned module')
        with self.assertRaisesRegex(ValueError, 'Output file differs'):
            production.normalized_root(row)


if __name__ == '__main__':
    unittest.main(verbosity=2)
