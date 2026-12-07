"""Real projected license inputs with synthetic Cargo graphs; no Cargo/build or notice writes."""
import copy
import json
import os
from pathlib import Path
import tempfile
import tomllib
import unittest
from unittest.mock import patch

import collect_pdf_notices as notices
from prepare_pdf_source import prepared_pdf

ROOT = Path(__file__).resolve().parents[1]


class ProjectedPdfNotices(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        cache = Path(temp.name)
        context = prepared_pdf(ROOT, cache,
            archive=Path(os.environ['PDF_EXTRACT_CRATE']),
            lopdf_archive=Path(os.environ['LOPDF_CRATE']), offline=True)
        self.source = context.__enter__()
        self.addCleanup(context.__exit__, None, None, None)
        self.root = {'id': 'app', 'name': 'allpdf', 'version': '0.1.0', 'source': None,
                     'manifest_path': str(self.source/'Cargo.toml')}
        self.packages = []
        for name in ('pdf-extract', 'lopdf'):
            path = self.source/'vendor'/name/'Cargo.toml'
            data = tomllib.loads(path.read_text())['package']
            self.packages.append(dict(data, id='projected-'+name, source=None, manifest_path=str(path)))

    def gather(self, packages=None):
        packages = self.packages if packages is None else packages
        graph = {'packages': [self.root, *packages], 'resolve': {'root': 'app', 'nodes': [
            {'id': 'app', 'dependencies': [p['id'] for p in packages]},
            *[{'id': p['id'], 'dependencies': []} for p in packages]]}}
        with patch.object(notices.subprocess, 'check_output', return_value=json.dumps(graph).encode()) as cargo:
            result = notices.gather(self.source)
            self.assertEqual(cargo.call_count, 2)
            for args in cargo.call_args_list:
                self.assertIn('--locked', args.args[0])
                self.assertIn('--offline', args.args[0])
            return result

    def test_both_projected_dependencies_keep_separate_provenance_and_original_license(self):
        output, inventory = self.gather()
        self.assertEqual({p['name'] for p in inventory}, {'pdf-extract', 'lopdf'})
        by_name = {p['name']: p for p in inventory}
        for name in by_name:
            config = json.loads((ROOT/'third_party'/(name+'.json')).read_text())
            provenance = by_name[name]['projection']
            self.assertEqual(provenance['file'], 'third_party/'+name+'.json')
            self.assertEqual(provenance['patchSha256'], config['patchSha256'])
            self.assertEqual(provenance['crateSha256'], config['crateSha256'])
        self.assertEqual(by_name['lopdf']['notices'], [{'file': 'lopdf-0.47.0-LICENSE',
            'sha256': notices.digest((self.source/'vendor/lopdf/LICENSE').read_bytes())}])
        self.assertEqual(output['lopdf-0.47.0-LICENSE'], (ROOT/'native/pdf/notices/lopdf-0.47.0-LICENSE').read_bytes())
        self.assertNotIn('lopdf-0.47.0-LICENSE-MIT-DECLARATION.txt', output)
        original = json.loads((ROOT/'third_party/pdf-extract.json').read_text())
        self.assertEqual(output['pdf-extract-0.12.1-MIT-DECLARATION.txt'], (ROOT/original['notice']).read_bytes())

    def test_unknown_path_dependency_is_not_silently_omitted(self):
        foreign = dict(self.packages[0], id='foreign', name='foreign', manifest_path=str(self.source/'foreign/Cargo.toml'))
        with self.assertRaisesRegex(RuntimeError, 'Unrecognized path'):
            self.gather([*self.packages, foreign])

    def test_wrong_projected_identity_and_mixed_sources_refuse(self):
        wrong = copy.deepcopy(self.packages)
        wrong[1]['version'] = '0.0.0'
        with self.assertRaisesRegex(RuntimeError, 'Unrecognized path'):
            self.gather(wrong)
        foreign = dict(self.packages[1], id='registry-lopdf', source='registry+fixture')
        with self.assertRaisesRegex(RuntimeError, 'Mixed dependency sources'):
            self.gather([*self.packages, foreign])

    def test_check_mode_detects_stale_bundle_without_rewriting(self):
        output, inventory = self.gather()
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            base = root/'native/pdf'
            base.mkdir(parents=True)
            (root/'app/src/main/assets').mkdir(parents=True)
            with patch.object(notices, 'ROOT', root), patch.object(notices, 'BASE', base), \
                    patch.object(notices, 'gather', return_value=(output, inventory)):
                notices.collect(self.source)
                notices.collect(self.source, check=True)
                bundle = root/'app/src/main/assets/pdf-notices.txt'
                bundle.write_bytes(b'stale versioned notices')
                before = {p: p.read_bytes() for p in root.rglob('*') if p.is_file()}
                with self.assertRaisesRegex(RuntimeError, 'Stale PDF dependency notice'):
                    notices.collect(self.source, check=True)
                self.assertEqual({p: p.read_bytes() for p in before}, before)

    def test_changed_projected_manifest_refuses(self):
        path = self.source/'vendor/lopdf/Cargo.toml'
        path.write_bytes(path.read_bytes()+b'\n#changed\n')
        with self.assertRaisesRegex(RuntimeError, 'authenticated source'):
            self.gather()


if __name__ == '__main__':
    unittest.main()
