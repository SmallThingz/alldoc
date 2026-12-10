"""Original Cargo selector/caller with local message emitters, not a PDF build."""
from contextlib import contextmanager
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import pdf_build_receipt as receipt
import prepare_pdf_source


class PdfCargoArtifact(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.manifest = self.root/'prepared/Cargo.toml'
        self.manifest.parent.mkdir()
        self.manifest.write_text('[package]\nname="allpdf"\nversion="0.1.0"\n')
        self.target_dir = self.root/'target'
        self.done = {'reason': 'build-finished', 'success': True}

    def artifact(self, target=None, features=(), fresh=False):
        path = self.target_dir/target/'release/allpdf' if target else self.target_dir/'release/allpdf'
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b'local non-executable artifact fixture')
        return {'reason': 'compiler-artifact', 'target': {'name': 'allpdf', 'kind': ['bin'], 'crate_types': ['bin']},
                'manifest_path': str(self.manifest), 'profile': {'test': False},
                'features': list(features), 'fresh': fresh, 'executable': str(path), 'filenames': [str(path)]}

    def select(self, rows, *, target=None, features=(), code=0, command=None):
        if command is None:
            text = '\n'.join(json.dumps(row) for row in rows)
            command = [sys.executable, '-c', f'print({text!r});raise SystemExit({code})']
        return receipt.cargo_executable(command, os.environ, self.manifest,
            target_dir=self.target_dir, target=target, features=features)

    def test_host_and_both_android_targets_keep_incremental_support(self):
        for target in (None, 'aarch64-linux-android', 'x86_64-linux-android'):
            for fresh in (False, True):
                with self.subTest(target=target, fresh=fresh):
                    row = self.artifact(target, fresh=fresh)
                    self.assertEqual(self.select([row, self.done], target=target), Path(row['executable']))

    def test_test_profile_or_non_binary_cannot_be_staged_as_the_worker(self):
        row = self.artifact()
        for change in ({'profile': {'test': True}}, {'profile': {}},
                       {'target': {'name': 'allpdf', 'kind': ['example'], 'crate_types': ['bin']}},
                       {'target': {'name': 'allpdf', 'kind': ['bin'], 'crate_types': ['lib']}}):
            with self.subTest(change=change), self.assertRaises(RuntimeError):
                self.select([dict(row, **change), self.done])

    def test_feature_identity_does_not_confuse_diagnostic_and_regular_workers(self):
        row = self.artifact(features=['cold-phase-trace'])
        self.assertEqual(self.select([row, self.done], features=['cold-phase-trace']), Path(row['executable']))
        for observed, requested in [(['cold-phase-trace'], []), ([], ['cold-phase-trace']),
                                    (None, []), ('cold-phase-trace', ['cold-phase-trace']),
                                    (['cold-phase-trace', 'cold-phase-trace'], ['cold-phase-trace'])]:
            with self.subTest(observed=observed, requested=requested), self.assertRaises(RuntimeError):
                self.select([dict(row, features=observed), self.done], features=requested)

    def test_wrong_target_location_and_unreported_file_are_rejected(self):
        row = self.artifact('x86_64-linux-android')
        with self.assertRaises(RuntimeError):
            self.select([row, self.done], target='aarch64-linux-android')
        host = self.artifact()
        foreign = self.root/'allpdf'
        foreign.write_bytes(b'another candidate, never executed')
        for changed in (dict(host, executable=str(foreign), filenames=[str(foreign)]),
                        dict(host, filenames=[]), dict(host, executable='release/allpdf'),
                        dict(host, manifest_path=str(self.root/'other/Cargo.toml'))):
            with self.subTest(row=changed), self.assertRaises(RuntimeError):
                self.select([changed, self.done])

    def test_exactly_one_completion_and_selected_artifact_are_required(self):
        row = self.artifact()
        for rows in ([row, self.done, self.done], [row, {'reason': 'build-finished', 'success': False}, self.done],
                     [row, self.done, {'reason': 'build-finished'}], [row, row, self.done], [row], [self.done]):
            with self.subTest(rows=rows), self.assertRaises(RuntimeError):
                self.select(rows)
        with self.assertRaises(subprocess.CalledProcessError):
            self.select([row, self.done], code=1)

    def test_malformed_nested_messages_are_drained_then_refused(self):
        row = self.artifact()
        malformed = [{'reason': 'compiler-artifact', 'target': []}, dict(row, profile=None),
                     {'reason': 'compiler-message', 'message': 7}, dict(row, executable=[])]
        for index, bad in enumerate(malformed):
            sentinel = self.root/f'drained-{index}'
            command = [sys.executable, '-c',
                'import json, pathlib\n'
                f'print({json.dumps(bad)!r}, flush=True)\n'
                '# bounded output exceeds one pipe buffer; consume, do not abandon the child\n'
                'for i in range(96): print(json.dumps({"reason":"fixture-progress","padding":"x"*1024}))\n'
                f'print({json.dumps(row)!r})\nprint({json.dumps(self.done)!r})\n'
                f'pathlib.Path({str(sentinel)!r}).write_text("drained")\n']
            with self.subTest(bad=bad), self.assertRaises(RuntimeError):
                self.select([], command=command)
            self.assertEqual(sentinel.read_text(), 'drained')

    def test_unsupported_selection_refuses_before_starting_any_child(self):
        with patch.object(receipt.subprocess, 'Popen', side_effect=AssertionError('child must not start')):
            for kwargs in ({'target': 'other'}, {'features': ['unreviewed']},
                           {'features': ['cold-phase-trace', 'cold-phase-trace']}):
                with self.subTest(kwargs=kwargs), self.assertRaises(ValueError):
                    self.select([], **kwargs)

    def test_unavailable_or_overlapping_work_directory_stops_before_preparation(self):
        script = Path(receipt.__file__).with_name('build_pdf.py')
        checkout = script.resolve().parents[1]
        missing = self.root/'not mounted'
        for path in (missing, self.manifest, Path('relative'), checkout, checkout/'native', checkout.parent):
            with self.subTest(path=path), patch.object(sys, 'argv', [str(script), 'host', '--work-dir', str(path)]), \
                 patch.object(subprocess, 'run') as guard, self.assertRaises(SystemExit) as error:
                runpy.run_path(str(script), run_name='__main__')
            self.assertEqual(error.exception.code, 2)
            guard.assert_not_called()
        self.assertFalse(missing.exists())

    def test_maintained_builder_passes_exact_target_and_features(self):
        script = Path(receipt.__file__).with_name('build_pdf.py')
        @contextmanager
        def prepared(root, cache, *, offline, work_dir=None):
            self.assertEqual(work_dir, scratch if "--work-dir" in args else None)
            self.assertEqual(offline, expected_offline)
            yield self.manifest.parent
        def finish(_root, _source, _before, _tools, _artifact, destination, abi, command, env, output, configs):
            path = Path(destination)
            cache = Path('build/native/pdf')
            self.assertEqual(Path(output), cache/'receipts'/(abi + '.json'))
            self.assertEqual(path, cache/'allpdf' if abi == 'host' else Path('app/src/main/jniLibs')/abi/'liballpdf.so')
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b'caller fixture only, not linked')
        scratch = self.root / "assigned volume"
        scratch.mkdir()
        ambient_build = self.root / 'ambient intermediates'
        profiles = [
            (['host'], None, [], 'false', False),
            (['x86_64'], 'x86_64-linux-android', [], 'false', False),
            (['arm64-v8a', '--offline'], 'aarch64-linux-android', [], 'false', True),
            (['arm64-v8a', '--offline', '--work-dir', str(scratch)], 'aarch64-linux-android', [], 'false', True),
            (['arm64-v8a'], 'aarch64-linux-android', [], 'true', True),
            (['arm64-v8a', '--cold-phase-trace'], 'aarch64-linux-android', ['cold-phase-trace'], 'false', True),
        ]
        for args, target, features, net_offline, expected_offline in profiles:
            previous = Path.cwd()
            try:
                os.chdir(self.root)
                with patch.dict(os.environ, {'CARGO_NET_OFFLINE': net_offline, 'CARGO_BUILD_BUILD_DIR': str(ambient_build)}), patch.object(sys, 'argv', [str(script), *args]), \
                     patch.object(prepare_pdf_source, 'prepared_pdf', prepared), \
                     patch.object(receipt, 'producer_configuration', return_value={}), \
                     patch.object(receipt, 'inputs', return_value={}), \
                     patch.object(receipt, 'tools', return_value={'cargo': {'path': '/fixture/cargo'}, 'rustc': {'path': '/fixture/rustc'}}), \
                     patch.object(receipt, 'finish', side_effect=finish), \
                     patch.object(receipt, 'cargo_executable', return_value=self.root/'unused') as selected, \
                     patch.object(subprocess, 'run') as command:
                    runpy.run_path(str(script), run_name='__main__')
                    self.assertEqual(selected.call_count, 1)
                    expected_work = scratch if '--work-dir' in args else self.root/'build/native/pdf'
                    self.assertEqual(Path(selected.call_args.kwargs['target_dir']), expected_work/'target')
                    argv, env, manifest = selected.call_args.args
                    self.assertEqual(Path(env['CARGO_BUILD_BUILD_DIR']),
                                     expected_work/'target' if '--work-dir' in args else ambient_build)
                    self.assertEqual(selected.call_args.kwargs, {
                        'target_dir': env['CARGO_TARGET_DIR'], 'target': target, 'features': features})
                    self.assertEqual(argv[argv.index('--bin')+1], 'allpdf')
                    self.assertIn('--no-default-features', argv)
                    self.assertEqual(manifest, self.manifest)
                    if target: self.assertEqual(argv[argv.index('--target')+1], target)
                    else: self.assertNotIn('--target', argv)
                    self.assertEqual(argv.count('--offline'), int(expected_offline))
                    self.assertEqual('--features' in argv, bool(features))
                    self.assertEqual(command.call_count, 1) # mocked existing storage check, not a build
            finally:
                os.chdir(previous)


if __name__ == '__main__':
    unittest.main()
