"""Build-input and Cargo stream controls; never invokes Cargo, NDK or Android."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import contextlib
from test_verify_elf import shared_elf, shared_refusals

import app_build_receipt as app


class AppLinkControls(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.target = self.root / 'target'
        self.library = self.target / app.TARGET / 'release/liballdoc_app.so'
        self.library.parent.mkdir(parents=True)
        self.library.write_bytes(b'fixture only; not an ELF or accepted build receipt')
        self.manifest = self.root / 'Cargo.toml'
        self.manifest.write_text('[features]\nexternal-document-picker=[]\n'
                                 'external-pdf-reader=["external-document-picker","dep:jni"]\n'
                                 'external-pdf-page=["external-pdf-reader","sdk/appearance"]\n')
        self.row = {'reason': 'compiler-artifact', 'manifest_path': str(self.manifest),
                    'target': {'name': 'alldoc_app', 'crate_types': ['cdylib', 'rlib']},
                    'profile': {'test': False}, 'features': ['external-document-picker'],
                    'filenames': [str(self.library)], 'fresh': False}
        self.finish = {'reason': 'build-finished', 'success': True}

    def receive(self, rows, rc=0):
        # Real subprocess/stream, synthetic Cargo observations. Output is never executed.
        script = self.root / 'stream.py'
        script.write_text('import sys\n' + ''.join(
            'print(' + repr(json.dumps(row) if not isinstance(row, str) else row) + ')\n' for row in rows)
            + f'sys.exit({rc})\n')
        return app.cargo_library([sys.executable, str(script)], dict(os.environ), self.manifest,
                                 ['external-document-picker'], self.target)

    def test_exact_single_fresh_artifact_from_this_manifest_and_target(self):
        self.assertEqual(self.receive([self.row, self.finish]), self.library)
        self.assertFalse((self.root / 'app-link.json').exists())

    def test_cargo_deps_location_is_also_inside_the_private_target(self):
        path = self.library.parent / 'deps/liballdoc_app.so'
        path.parent.mkdir(); path.write_bytes(self.library.read_bytes())
        self.row['filenames'] = [str(path)]
        self.assertEqual(self.receive([self.row, self.finish]), path)

    def test_wrong_manifest_features_target_test_or_cached_artifact_refuses(self):
        changes = [
            {'manifest_path': str(self.root / 'other.toml')}, {'features': []},
            {'features': ['external-document-picker', 'external-pdf-owned-input']},
            {'profile': {'test': True}}, {'profile': {}}, {'fresh': True},
            {'fresh': None}, {'target': {'name': 'alldoc_app', 'crate_types': ['bin']}},
            {'filenames': [str(self.root / 'liballdoc_app.so')]},
            {'filenames': [str(self.library), str(self.library)]},
        ]
        for change in changes:
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.receive([dict(self.row, **change), self.finish])

    def test_non_app_artifact_does_not_qualify_a_same_name_file(self):
        row = dict(self.row, target={'name': 'not_alldoc', 'crate_types': ['cdylib']})
        with self.assertRaises(ValueError):
            self.receive([row, self.finish])

    def test_missing_duplicate_or_failed_completion_refuses(self):
        for rows in [[self.row], [self.finish], [self.row, self.row, self.finish],
                     [self.row, dict(self.finish, success=False)],
                     [self.row, self.finish, self.finish]]:
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                self.receive(rows)

    def test_bad_json_and_wrong_nested_types_are_drained_and_refused(self):
        for bad in ['not json', '[]', dict(self.row, target=[]), dict(self.row, filenames=[None])]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                self.receive([bad, self.row, self.finish])

    def test_failed_process_cannot_supply_a_success_message(self):
        with self.assertRaises(subprocess.CalledProcessError):
            self.receive([self.row, self.finish], rc=7)

    def test_missing_artifact_refuses_even_after_success(self):
        self.library.unlink()
        with self.assertRaises(FileNotFoundError):
            self.receive([self.row, self.finish])

    def test_only_requested_app_feature_closure(self):
        self.assertEqual(app.features(self.manifest, ['external-pdf-page']),
                         ['external-document-picker', 'external-pdf-page', 'external-pdf-reader'])
        self.assertEqual(app.features(self.manifest, []), [])
        for requested in [['terminal'], ['external-pdf-page', 'external-pdf-page'], ['external-pdf-zoom']]:
            with self.subTest(requested=requested), self.assertRaises(ValueError):
                app.features(self.manifest, requested)

    def test_inherited_unpaired_editor_profile_refuses(self):
        # A permitted requested root must not smuggle an unpaired editor through
        # its own dependency list. Refuse before any Cargo/NDK tool is consulted.
        self.manifest.write_text(self.manifest.read_text().replace(
            'external-document-picker=[]',
            'external-document-picker=["managed-document-editor"]') +
            'managed-document-editor=[]\n')
        with self.assertRaisesRegex(ValueError, 'unsupported.*feature'):
            app.features(self.manifest, ['external-pdf-page'])

    def test_inherited_non_android_profile_refuses(self):
        original = self.manifest.read_text()
        for forbidden in ['terminal', 'desktop-qt']:
            self.manifest.write_text(original.replace('external-document-picker=[]',
                f'external-document-picker=["{forbidden}"]') + f'{forbidden}=[]\n')
            with self.subTest(forbidden=forbidden), self.assertRaisesRegex(ValueError, 'unsupported.*feature'):
                app.features(self.manifest, ['external-pdf-page'])

    def test_supported_cycle_and_dependency_edges_preserve_only_app_features(self):
        self.manifest.write_text(self.manifest.read_text().replace(
            'external-document-picker=[]',
            'external-document-picker=["external-pdf-reader","native-ui/paragraph-declaration","sdk?/optional"]'))
        self.assertEqual(app.features(self.manifest, ['external-pdf-page']),
            ['external-document-picker', 'external-pdf-page', 'external-pdf-reader'])

    def test_actual_selected_manifest_admits_only_explicit_editor_native_link(self):
        selected = app.ROOT / 'native/alldoc-app/Cargo.toml'
        # This is the maintained manifest, not the stream fixture above.
        self.assertIn('managed-document-editor', selected.read_text())
        self.assertEqual(app.features(selected, ['managed-document-editor']),
                         ['external-document-picker', 'managed-document-editor'])
        self.assertEqual(app.features(selected, ['external-pdf-zoom']),
            ['external-document-picker', 'external-pdf-page', 'external-pdf-reader', 'external-pdf-zoom'])
        self.assertEqual(app.features(selected, ['external-pdf-owned-input']),
            ['external-document-picker', 'external-pdf-owned-input', 'external-pdf-page', 'external-pdf-reader'])

    def test_stock_apk_keeps_managed_activity_and_owned_producer_rejections(self):
        source = (app.ROOT / 'native/alldoc-app/android/build.gradle').read_text()
        # Native-link support must not weaken the independent stock APK gate.
        for guard in ("!managed && markers.contains('resumedDocument')", "!managed && markers.contains('ownedPdf')"):
            start = source.index("if (" + guard + ") {")
            end = source.index('}', start)
            self.assertIn('throw new GradleException', source[start:end])
        manifest = (app.ROOT / 'native/alldoc-app/android/src/main/AndroidManifest.xml').read_text()
        self.assertIn('android:name="android.app.NativeActivity"', manifest)
        self.assertNotIn('android:name="io.smallthingz.nativeui.DocumentActivity"', manifest)

    def test_cargo_source_and_profile_overrides_refuse_before_any_link(self):
        previous = Path.cwd()
        config = self.root / '.cargo/config.toml'
        config.parent.mkdir()
        env = {'HOME': str(self.root / 'home')}
        try:
            os.chdir(self.root)
            config.write_text('[net]\noffline=true\n')
            self.assertIn(str(config), app.link_configuration(self.root, env))
            for bad in ['paths=["/different-native-ui"]',
                        '[patch.crates-io]\nnative-ui={path="/different"}',
                        '[profile.release]\npanic="unwind"']:
                config.write_text(bad)
                with self.subTest(bad=bad), self.assertRaisesRegex(ValueError, 'Cargo override'):
                    app.link_configuration(self.root, env)
            config.write_text('')
            with self.assertRaisesRegex(ValueError, 'profile override'):
                app.link_configuration(self.root, dict(env, CARGO_PROFILE_RELEASE_LTO='off'))
        finally:
            os.chdir(previous)

    def test_tree_tracks_content_modes_hidden_and_extra_files(self):
        root = self.root / 'source'; root.mkdir()
        file = root / 'file.rs'; file.write_bytes(b'actual checked bytes')
        a = app.tree(root)
        file.write_bytes(b'different source')
        self.assertNotEqual(app.tree(root), a)
        file.write_bytes(b'actual checked bytes'); file.chmod(0o755)
        self.assertNotEqual(app.tree(root)[0], a[0])
        file.chmod(0o644)
        (root / '.hidden').write_text('untracked compile input')
        self.assertNotEqual(app.tree(root), a)
        (root / '.hidden').unlink()
        self.assertEqual(app.tree(root), a)

    def test_tree_reads_symlink_bytes_but_refuses_cycle_or_nonfile(self):
        root = self.root / 'source'; root.mkdir()
        (root / 'sub').mkdir(); (root / 'sub/leaf').write_text('same')
        (root / 'link').symlink_to(root / 'sub', target_is_directory=True)
        files, _ = app.tree(root)
        self.assertEqual(files[Path('link/leaf')], files[Path('sub/leaf')])
        (root / 'sub/cycle').symlink_to(root)
        with self.assertRaisesRegex(ValueError, 'cyclic'):
            app.tree(root)
        (root / 'sub/cycle').unlink()
        os.mkfifo(root / 'fifo')
        with self.assertRaisesRegex(ValueError, 'non-file'):
            app.tree(root)

    def test_existing_output_is_never_a_build_or_cleanup_target(self):
        output = self.root / 'existing'; output.mkdir()
        owned = output / 'keep'; owned.write_text('existing owner')
        with self.assertRaisesRegex(ValueError, 'new'):
            app.build(self.root, self.root, 'unused', output, [], {}, self.root / 'linker')
        self.assertEqual(owned.read_text(), 'existing owner')

    def test_output_never_aliases_source_or_symlink_parent(self):
        for output in [self.root / 'new-output']:
            with self.assertRaisesRegex(ValueError, 'outside source'):
                app.build(self.root, self.root, 'unused', output, [], {}, self.root / 'linker')
        alias = self.root / 'alias'; alias.symlink_to(self.root)
        with self.assertRaises(ValueError):
            app.build(self.root, self.root, 'unused', alias / 'out', [], {}, self.root / 'linker')


class DescriptorToolControls(unittest.TestCase):
    def test_non_editor_profile_does_not_query_or_change_native_tools(self):
        env = {'ALLDOC_DOC_CC': 'untouched'}
        with patch.object(app.subprocess, 'check_output', side_effect=AssertionError('unexpected tool')):
            self.assertEqual(app.descriptor_tools(env, Path('/not-present'), []), {})
        self.assertEqual(env, {'ALLDOC_DOC_CC': 'untouched'})

    def test_editor_binds_invocation_name_and_archive_and_detects_change(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            cc = root / 'aarch64-linux-android28-clang'
            clang = root / 'clang'; clang.write_bytes(b'controlled compiler; never executed')
            cc.symlink_to(clang)
            ar = root / 'llvm-ar'; ar.write_bytes(b'controlled archive tool; never executed')
            env = {'ALLDOC_DOC_CC': '/host/cc', 'ALLDOC_DOC_AR': '/host/ar', 'ALLDOC_DOC_JNI_INCLUDE': '/old/jni'}
            with patch.object(app.subprocess, 'check_output', return_value='controlled version') as version:
                before = app.descriptor_tools(env, cc, ['managed-document-editor'])
                self.assertEqual(env, {'ALLDOC_DOC_CC': str(cc), 'ALLDOC_DOC_AR': str(ar)})
                self.assertEqual(version.call_args_list[0].args[0], [str(cc), '--version'])
                self.assertEqual(before['ALLDOC_DOC_CC']['resolved_path'], str(clang))
                ar.write_bytes(b'different archive tool')
                self.assertNotEqual(app.descriptor_tools(env, cc, ['managed-document-editor']), before)
                ar.unlink()
                with self.assertRaises(FileNotFoundError):
                    app.descriptor_tools(env, cc, ['managed-document-editor'])

    def test_host_or_newer_minimum_api_compiler_refuses_before_execution(self):
        for name in ('cc', 'clang', 'aarch64-linux-android30-clang'):
            with self.subTest(name=name), patch.object(app.subprocess, 'check_output', side_effect=AssertionError('executed')):
                with self.assertRaisesRegex(ValueError, 'API-28'):
                    app.descriptor_tools({}, Path('/unused') / name, ['managed-document-editor'])


class AppPublicationControls(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.repo, self.prepared, self.output = [self.root / x for x in ('repo', 'prepared', 'output')]
        self.repo.mkdir(); self.prepared.mkdir()
        manifest = self.prepared / app.APP / 'Cargo.toml'
        manifest.parent.mkdir(parents=True)
        manifest.write_text('[features]\nexternal-document-picker=[]\n')
        (self.prepared / 'prepared-sources.json').write_text('{}')
        self.artifact = self.root / 'fixture.so'
        data = shared_elf()
        self.artifact.write_bytes(data)  # Structural test fixture, never executable evidence.
        self.tools = {name: {'path': '/not-executed/' + name} for name in ('cargo', 'rustc', 'linker')}

    @contextlib.contextmanager
    def controlled(self, **changes):
        previous = Path.cwd()
        try:
            os.chdir(self.prepared)
            with contextlib.ExitStack() as stack:
                stack.enter_context(patch.dict(app.PREP, git=lambda repo, _, spec:
                    (app.ROOT / spec.split(':', 1)[1]).read_bytes()))
                for name, default in [('inputs', {'source': 'controlled fixture'}),
                                      ('link_configuration', {}), ('tools', self.tools),
                                      ('cargo_library', self.artifact)]:
                    options = changes.get(name, {'return_value': default})
                    stack.enter_context(patch.object(app, name, **options))
                yield
        finally:
            os.chdir(previous)

    def build(self):
        return app.build(self.repo, self.prepared, 'fixture', self.output,
                         ['external-document-picker'], {}, self.root / 'ndk-clang')

    def test_app_link_uses_fresh_output_for_cargo_intermediates(self):
        def compile_library(_command, env, _manifest, _features, target_dir):
            self.assertEqual(target_dir, self.output / 'target')
            self.assertEqual(Path(env['CARGO_TARGET_DIR']), target_dir)
            self.assertEqual(Path(env['CARGO_BUILD_BUILD_DIR']), target_dir)
            return self.artifact

        with self.controlled(cargo_library={'side_effect': compile_library}):
            app.build(self.repo, self.prepared, 'fixture', self.output, ['external-document-picker'],
                      {'CARGO_BUILD_BUILD_DIR': str(self.root / 'ambient')}, self.root / 'ndk-clang')

    def test_editor_requires_source_projection_before_tools_or_output(self):
        manifest = self.prepared / app.APP / 'Cargo.toml'
        manifest.write_text(manifest.read_text() +
            'managed-document-editor=["external-document-picker","dep:jni"]\n')
        with self.controlled(tools={'side_effect': AssertionError('queried tools before projection')}):
            with self.assertRaisesRegex(ValueError, 'editor source projection'):
                app.build(self.repo, self.prepared, 'fixture', self.output,
                          ['managed-document-editor'], {}, self.root / 'ndk-clang')
        self.assertFalse(self.output.exists())

    def test_result_binds_copied_bytes_and_feature_command_but_is_not_approval(self):
        with self.controlled():
            receipt = self.build()
        self.assertEqual(receipt['binary'], app.identity(self.output / 'liballdoc_app.so'))
        self.assertEqual(receipt['features'], ['external-document-picker'])
        self.assertNotIn('managed_activity', receipt)
        self.assertFalse((self.output / 'managed-AndroidManifest.xml').exists())
        self.assertIn('--locked', receipt['command']); self.assertIn('--offline', receipt['command'])
        self.assertIn('--no-default-features', receipt['command'])
        self.assertIn('not signing', receipt['scope'])
        self.assertEqual(json.loads((self.output / 'app-link.json').read_text()), receipt)


    def managed_fixture(self):
        manifest = self.prepared / app.APP / 'Cargo.toml'
        manifest.write_text(manifest.read_text() + 'managed-document-editor=["external-document-picker"]\n')
        (self.prepared / 'prepared-sources.json').write_text('{"managed_editor_sources": {}}')
        android = app.APP / 'android'
        stock = android / 'src/main/AndroidManifest.xml'
        doc = app.PREP['CORE'] / 'crates/native-ui/android/document'
        for name, data in [(stock, (app.ROOT / stock).read_bytes()),
                           (android / 'managed-editor-consumer-rules.pro', b'app rules'),
                           (doc / 'DocumentActivity.java', b'receiver'), (doc / 'consumer-rules.pro', b'core rules')]:
            path = self.prepared / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        return self.prepared / stock

    def managed_build(self, rows):
        inspector = self.root / 'llvm-readelf'
        inspector.write_text('#!' + sys.executable + '\nimport sys\n'
            'assert sys.argv[1:3] == ["--dyn-syms","--wide"] and sys.argv[3].endswith("/liballdoc_app.so")\n'
            'print(' + repr(rows) + ')\n')
        inspector.chmod(0o700)
        with self.controlled(), patch.object(app, 'descriptor_tools', return_value={}):
            return app.build(self.repo, self.prepared, 'fixture', self.output,
                             ['managed-document-editor'], {}, self.root / 'aarch64-linux-android28-clang')

    def test_managed_pair_records_exact_inputs_and_only_one_launcher(self):
        stock = self.managed_fixture()
        original = stock.read_bytes()
        result = self.managed_build('\n'.join('1: 1000 8 FUNC GLOBAL DEFAULT 5 ' + n for n in app.MANAGED_EXPORTS))
        pair = result['managed_activity']
        self.assertEqual(result, json.loads((self.output / 'app-link.json').read_text()))
        out = self.output / 'managed-AndroidManifest.xml'
        self.assertEqual(pair['manifest'], app.identity(out))
        self.assertEqual(pair['dynamic_functions'], sorted(app.MANAGED_EXPORTS))
        document = 'third_party/native-ui-rust/crates/native-ui/android/document/'
        self.assertEqual(pair['inputs'], {n: app.identity(self.prepared / n) for n in (
            document + 'DocumentActivity.java', document + 'consumer-rules.pro',
            'native/alldoc-app/android/managed-editor-consumer-rules.pro')})
        activity = app.ET.parse(out).find('./application/activity')
        android = '{http://schemas.android.com/apk/res/android}'
        self.assertEqual(activity.get(android + 'name'), 'io.smallthingz.nativeui.DocumentActivity')
        self.assertEqual(activity.get(android + 'launchMode'), 'singleTop')
        self.assertEqual(original, stock.read_bytes())
        self.assertEqual(pair['inspector']['sha256'], app.identity(self.root / 'llvm-readelf')['sha256'])

    def test_managed_wrong_export_kind_is_not_a_link_pair(self):
        self.managed_fixture()
        names = app.MANAGED_EXPORTS
        self.assertIn('Java_app_smallthingz_alldoc_core_NativeFuzzy_matchesNative', names)
        for missing in names:
            good = [f'1: 1000 8 FUNC GLOBAL DEFAULT 5 {name}' for name in names if name != missing]
            for kind in (None, 'OBJECT GLOBAL DEFAULT 5', 'FUNC LOCAL DEFAULT 5',
                         'FUNC GLOBAL HIDDEN 5', 'FUNC GLOBAL DEFAULT UND'):
                rows = good if kind is None else [*good, f'2: 2000 4 {kind} {missing}']
                with self.subTest(missing=missing, kind=kind), self.assertRaisesRegex(ValueError, 'missing managed.*' + missing):
                    self.managed_build('\n'.join(rows))
                self.assertFalse(self.output.exists())

    def test_managed_manifest_does_not_silently_retarget_changed_stock_policy(self):
        stock = self.managed_fixture()
        original = stock.read_text()
        for text in [original.replace('android.app.NativeActivity', 'example.Other'),
                     original.replace('</application>', '<activity-alias android:name="other"/></application>'),
                     original.replace('</intent-filter>', '<action android:name="android.intent.action.SEND"/></intent-filter>'),
                     original.replace('android.app.lib_name', 'android.app.func_name')]:
            stock.write_text(text)
            with self.assertRaisesRegex(ValueError, 'launcher'):
                app.managed_manifest(self.prepared)

    def test_editor_c_archive_tool_change_cannot_publish(self):
        manifest = self.prepared / app.APP / 'Cargo.toml'
        manifest.write_text(manifest.read_text() + 'managed-document-editor=["external-document-picker"]\n')
        (self.prepared / 'prepared-sources.json').write_text('{"managed_editor_sources": []}')
        (self.root / 'llvm-readelf').touch()  # preflight input; never executed here
        with self.controlled(), patch.object(app, 'descriptor_tools', side_effect=[{'compiler': 'A'}, {'compiler': 'B'}]):
            with self.assertRaisesRegex(ValueError, 'tool.*changed'):
                app.build(self.repo, self.prepared, 'fixture', self.output,
                          ['managed-document-editor'], {}, self.root / 'aarch64-linux-android28-clang')
        self.assertFalse(self.output.exists())

    def test_link_failure_emits_no_result_pair(self):
        with self.controlled(cargo_library={'side_effect': ValueError('failed link observation')}):
            with self.assertRaisesRegex(ValueError, 'failed link'):
                self.build()
        self.assertFalse(self.output.exists())

    def test_interrupt_preserves_uncertain_owned_target_for_reconciliation(self):
        with self.controlled(cargo_library={'side_effect': KeyboardInterrupt}):
            with self.assertRaises(KeyboardInterrupt):
                self.build()
        self.assertTrue(self.output.is_dir())
        self.assertFalse((self.output / 'app-link.json').exists())

    def test_changed_source_after_link_or_during_staging_cannot_publish(self):
        before = {'source': 'A'}
        for values in [[before, {'source': 'B'}], [before, before, {'source': 'B'}]]:
            with self.subTest(values=values), self.controlled(inputs={'side_effect': values}):
                with self.assertRaisesRegex(ValueError, 'source'):
                    self.build()
            self.assertFalse(self.output.exists())

    def test_changed_tools_or_configuration_cannot_publish(self):
        for change in [{'tools': {'side_effect': [self.tools, {}]}},
                       {'link_configuration': {'side_effect': [{}, {'changed': True}]}}]:
            with self.subTest(change=change), self.controlled(**change):
                with self.assertRaisesRegex(ValueError, 'configuration changed'):
                    self.build()
            self.assertFalse(self.output.exists())

    def test_copy_fault_and_invalid_elf_cannot_publish(self):
        def different_copy(source, target):
            Path(target).write_bytes(b'different')
        with self.controlled(), patch.object(app.shutil, 'copy2', different_copy):
            with self.assertRaisesRegex(ValueError, 'differs'):
                self.build()
        self.assertFalse(self.output.exists())
        self.artifact.write_bytes(b'not an ELF')
        with self.controlled(), self.assertRaises(RuntimeError):
            self.build()
        self.assertFalse(self.output.exists())

    def test_stager_rejected_shared_shapes_cannot_get_a_build_receipt(self):
        for name, data in shared_refusals().items():
            with self.subTest(name=name):
                self.artifact.write_bytes(data)
                with self.controlled(), self.assertRaises(RuntimeError):
                    self.build()
                self.assertFalse(self.output.exists())
                self.assertEqual(self.artifact.read_bytes(), data)

    def test_receipt_write_failure_removes_this_calls_copy_not_the_input(self):
        original = Path.write_text
        def fail_receipt(path, *args, **kwargs):
            if path.name == 'app-link.json':
                raise OSError('injected receipt write failure')
            return original(path, *args, **kwargs)
        with self.controlled(), patch.object(Path, 'write_text', fail_receipt):
            with self.assertRaisesRegex(OSError, 'receipt write failure'):
                self.build()
        self.assertFalse(self.output.exists())
        self.assertTrue(self.artifact.exists())


if __name__ == '__main__':
    unittest.main()
