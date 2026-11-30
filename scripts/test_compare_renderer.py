"""Host adapter tests: inert producers and images only, never Cargo/native/device work."""
import argparse
import contextlib
import copy
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import types
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name('compare-renderer.py')
SPEC = importlib.util.spec_from_file_location('compare_renderer', SCRIPT)
ADAPTER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ADAPTER)


class AdapterTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        self.root = self.base / 'source'
        for relative in ('native/render/build.py', 'native/render/core/Cargo.toml', '.cargo/config.toml'):
            destination = self.root / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ADAPTER.ROOT / relative, destination)
        self.builder = ADAPTER.native_builder(self.root)  # Pure command/context functions only.
        self.args = argparse.Namespace(build_root=self.root, output_dir=self.base / 'result', jobs=1,
            merman_source_root=self.base / 'archives', diagram_source_root=self.base / 'archives', cmake='/pinned/cmake')
        self.environment = patch.dict(os.environ, {'CARGO_HOME': str(self.base / 'cargo'),
            'PATH': '/inert-tool-path', 'CARGO_PROFILE_RELEASE_LTO': 'fat',
            'CARGO_PROFILE_RELEASE_OPT_LEVEL': '0', 'CARGO_BUILD_RUSTFLAGS': '-C opt-level=0',
            'RUSTC_WRAPPER': '/do-not-execute', 'RUSTC_WORKSPACE_WRAPPER': '/do-not-execute',
            'CARGO_BUILD_RUSTC': '/do-not-execute', 'CARGO_BUILD_RUSTC_WRAPPER': '/do-not-execute',
            'CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER': '/do-not-execute',
            'CARGO_BUILD_TARGET': 'aarch64-linux-android', 'CARGO_BUILD_TARGET_DIR': '/do-not-write',
            'CARGO_INCREMENTAL': '1', 'CARGO_BUILD_INCREMENTAL': 'true',
            'CARGO_REGISTRIES_SECRET_TOKEN': 'must-not-be-recorded'}, clear=True)
        self.environment.start()
        self.addCleanup(self.environment.stop)
        self.run = patch.object(ADAPTER.subprocess, 'run', side_effect=AssertionError('No real subprocess permitted')).start()
        self.addCleanup(patch.stopall)
        patch.object(ADAPTER.subprocess, 'check_output', side_effect=AssertionError('No real tool query permitted')).start()
        patch.object(ADAPTER.importlib.metadata, 'version', return_value='test-only').start()
        patch.object(ADAPTER, 'fixtures', side_effect=self.fixtures).start()

    def fixtures(self, directory):
        directory.mkdir()
        source = directory / 'sample.docx'
        source.write_bytes(b'owned inert corpus')
        return {str(source): ADAPTER.digest(source)}

    def producer(self, command, *, cwd, env, stdout, stderr, check):
        mixed = '--host-vello-cpu-opt3' in command
        producer = self.external_builder if mixed else self.builder
        script = str(Path(producer.__file__)) if mixed else str(self.root / 'native/render/build.py')
        self.assertEqual(command[:3], [sys.executable, script, '--host'])
        self.assertEqual(cwd, self.root)
        self.assertTrue(check)
        self.assertEqual(command[command.index('--jobs') + 1], '1')
        self.assertEqual(command[command.index('--cmake') + 1], '/pinned/cmake')
        self.assertEqual(command[command.index('--diagram-source-root') + 1], str(self.base / 'archives'))
        self.assertEqual(command[command.index('--merman-source-root') + 1], str(self.base / 'archives'))
        profile = ADAPTER.MIXED if mixed else env['CARGO_PROFILE_RELEASE_OPT_LEVEL']
        self.assertNotIn('CARGO_PROFILE_RELEASE_LTO', env)
        self.assertNotIn('CARGO_BUILD_RUSTFLAGS', env)
        for key in ('RUSTC_WRAPPER', 'RUSTC_WORKSPACE_WRAPPER', 'CARGO_BUILD_RUSTC',
                    'CARGO_BUILD_RUSTC_WRAPPER', 'CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER',
                    'CARGO_BUILD_TARGET', 'CARGO_BUILD_TARGET_DIR', 'CARGO_BUILD_INCREMENTAL'):
            self.assertNotIn(key, env)
        self.assertEqual(env['CARGO_INCREMENTAL'], '0')
        self.assertEqual(env['CARGO_NET_OFFLINE'], 'true')
        cache = self.root / ADAPTER.NATIVE_CACHE
        (cache / 'target').mkdir(parents=True, exist_ok=True)
        (self.root / 'build/native/dot-candidate').mkdir(parents=True, exist_ok=True)
        host = cache / 'host'
        host.mkdir(parents=True, exist_ok=True)
        binaries = {}
        for name in ('liballrender.so', 'liballrun.so'):
            path = host / name
            path.write_bytes(('renderer-' + profile if name == 'liballrender.so' else 'same-launcher').encode())
            path.chmod(0o755)
            binaries[name] = {k: v for k, v in ADAPTER.identity(path).items() if k in ('bytes', 'sha256')}
        sources = {p: ADAPTER.digest(self.root / p) for p in ('native/render/build.py', 'native/render/core/Cargo.toml', '.cargo/config.toml')}
        map_path = Path(command[command.index('--link-map-prefix') + 1] + '-host.map.gz')
        map_path.write_bytes(('inert-map-' + profile).encode())
        dependency = cache / 'dependency.json'
        dependency.write_text('{"inert": true}')
        link = {k: {} for k in ('recipe', 'link_inputs', 'tools', 'configure_inputs', 'headers_before', 'source_authority', 'graphviz_config')}
        link.update(linker='/pinned/cc', link_arguments=['backend.a', '-lexpat', '-lstdc++', '-Wl,--wrap=gv_fopen'],
            map=ADAPTER.identity(map_path), dependency_build=ADAPTER.identity(dependency))
        if mixed:
            link['executed_producer'] = producer.executed_producer_identity(self.root)
        base = producer.cargo_command(None, False, link, host_vello_cpu_opt3=mixed)
        binding, context = producer.link_map_context(base, sources, link, env)
        map_arg = '-Wl,-Map,' + str(cache / '.link-host.map')
        link['link_arguments'].append(map_arg)
        link.update(map_context_sha256=context, map_bindings={binding: {
            'binaries': {'liballrender.so': binaries['liballrender.so']}, 'native_link': {'map_context_sha256': context}}})
        native = {'abi': 'host', 'producer': 'normal', 'diagnostic_enabled': False, 'requested_features': [],
                  'cargo_argv': base + ['-C', 'link-arg=' + map_arg], 'sources_sha256': sources,
                  'native_link': link, 'binaries': binaries, 'cargo_target_dir': str(cache / 'target')}
        if mixed:
            native['executed_producer'] = link['executed_producer']
            native['builder_sha256'] = link['executed_producer']['script']['sha256']
        self.last_native, self.last_env = native, env
        (cache / 'receipt-host.json').write_text(json.dumps(native))
        (cache / 'build-host.log').write_text('inert native build ' + profile)
        stdout.write('inert canonical producer ' + profile)

    def build(self):
        with contextlib.redirect_stdout(io.StringIO()):
            ADAPTER.build(self.args)
        return json.loads((self.args.output_dir / 'build.json').read_text())

    def test_canonical_profiles_reuse_one_target_and_retain_distinct_evidence(self):
        self.run.side_effect = self.producer
        receipt = self.build()
        self.assertEqual([c.kwargs['env']['CARGO_PROFILE_RELEASE_OPT_LEVEL'] for c in self.run.call_args_list], ['3', 's'])
        self.assertEqual(len({c.kwargs['env']['CARGO_TARGET_DIR'] for c in self.run.call_args_list}), 1)
        self.assertNotEqual(receipt['profiles']['3']['profileBinding'], receipt['profiles']['s']['profileBinding'])
        for p in ('3', 's'):
            record = receipt['profiles'][p]
            self.assertEqual(record['release']['package'], {'merman-render': {'opt-level': 2}})
            self.assertEqual(record['compilerEnvironment']['CARGO_INCREMENTAL'], '0')
            self.assertNotIn('must-not-be-recorded', json.dumps(record))
            self.assertEqual(Path(record['files']['liballrender.so']['path']).read_bytes(), ('renderer-' + p).encode())
            self.assertEqual(record['files']['liballrun.so']['mode'], 0o755)
            self.assertIn('inert native build ' + p, Path(record['files']['buildLog']['path']).read_text())
        with patch.object(ADAPTER, 'native_builder', side_effect=AssertionError('Verification must not prepare/import a producer')):
            ADAPTER.verify(receipt)

    def test_existing_native_namespace_is_preserved_before_any_producer(self):
        old = self.root / ADAPTER.NATIVE_CACHE / 'host/liballrender.so'
        old.parent.mkdir(parents=True)
        old.write_bytes(b'previous evidence')
        with self.assertRaisesRegex(RuntimeError, 'Preserving existing'):
            self.build()
        self.run.assert_not_called()
        self.assertEqual(old.read_bytes(), b'previous evidence')

    def test_vendor_root_alias_is_rejected_before_producer(self):
        external = self.base / 'shared-vendor'
        external.mkdir()
        marker = external / '.prepared.json'
        marker.write_bytes(b'preserve shared projection')
        vendor = self.root / 'native/render/vendor'
        vendor.symlink_to(external, target_is_directory=True)
        with self.assertRaisesRegex(RuntimeError, 'Writable projection'):
            self.build()
        self.run.assert_not_called()
        self.assertFalse(self.args.output_dir.exists())
        self.assertEqual(marker.read_bytes(), b'preserve shared projection')

    def test_vendor_descendant_aliases_are_rejected_before_producer(self):
        external = self.base / 'shared-component'
        external.mkdir()
        marker = external / 'source.rs'
        marker.write_bytes(b'preserve shared source')
        vendor = self.root / 'native/render/vendor'
        vendor.mkdir()
        for member, target in [('component', external), ('source.rs', marker),
                               ('.prepared.json', marker), ('missing', external / 'missing')]:
            with self.subTest(member=member):
                alias = vendor / member
                alias.symlink_to(target)
                with self.assertRaisesRegex(RuntimeError, 'Writable projection'):
                    self.build()
                self.run.assert_not_called()
                self.assertFalse(self.args.output_dir.exists())
                self.assertTrue(alias.is_symlink())
                alias.unlink()
        self.assertEqual(marker.read_bytes(), b'preserve shared source')

    def test_vendor_hardlink_rejected_but_private_copy_admitted(self):
        shared = self.base / 'shared.rs'
        shared.write_bytes(b'preserve hardlinked source')
        member = self.root / 'native/render/vendor/component/source.rs'
        member.parent.mkdir(parents=True)
        os.link(shared, member)
        with self.assertRaisesRegex(RuntimeError, 'Writable projection'):
            self.build()
        self.run.assert_not_called()
        self.assertFalse(self.args.output_dir.exists())
        self.assertEqual(shared.read_bytes(), b'preserve hardlinked source')
        member.unlink()
        shutil.copyfile(shared, member)
        self.run.side_effect = self.producer
        self.build()
        self.assertEqual(self.run.call_count, 2)

    def test_production_root_and_existing_result_are_rejected(self):
        with self.assertRaisesRegex(RuntimeError, 'isolated source'):
            ADAPTER.build(argparse.Namespace(**{**vars(self.args), 'build_root': ADAPTER.ROOT}))
        self.args.output_dir.mkdir()
        old = self.args.output_dir / 'build.json'
        old.write_bytes(b'previous comparison')
        with self.assertRaises(FileExistsError):
            self.build()
        self.run.assert_not_called()
        self.assertEqual(old.read_bytes(), b'previous comparison')

    def test_dangling_cache_and_escaped_build_parent_are_preserved(self):
        cache = self.root / ADAPTER.NATIVE_CACHE
        cache.parent.mkdir(parents=True)
        cache.symlink_to(self.root / 'not-created')
        with self.assertRaisesRegex(RuntimeError, 'Preserving existing'):
            self.build()
        self.assertTrue(cache.is_symlink())
        cache.unlink()
        cache.parent.rmdir()
        external = self.base / 'external'
        external.mkdir()
        cache.parent.symlink_to(external, target_is_directory=True)
        with self.assertRaisesRegex(RuntimeError, 'escapes'):
            self.build()
        self.assertEqual(list(external.iterdir()), [])
        self.run.assert_not_called()

    def test_changed_merman_override_and_unknown_profile_are_rejected(self):
        manifest = self.root / ADAPTER.MANIFEST
        manifest.write_text(manifest.read_text().replace('[profile.release.package.merman-render]\nopt-level = 2', '[profile.release.package.merman-render]\nopt-level = 3'))
        with self.assertRaisesRegex(RuntimeError, 'merman-render'):
            self.build()
        with self.assertRaises(ValueError):
            ADAPTER.profile_environment(self.root, 'z', 1)
        self.run.assert_not_called()

    def test_unreviewed_cargo_config_is_rejected(self):
        cargo = self.base / 'cargo'
        cargo.mkdir()
        (cargo / 'config.toml').write_text('[profile.release.package.merman-render]\nopt-level=0\n')
        with self.assertRaisesRegex(RuntimeError, 'Unreviewed Cargo'):
            self.build()
        self.run.assert_not_called()

    def test_second_profile_failure_keeps_first_profile_and_failure_request(self):
        def producer(command, **kwargs):
            self.producer(command, **kwargs)
            if kwargs['env']['CARGO_PROFILE_RELEASE_OPT_LEVEL'] == 's':
                raise subprocess.CalledProcessError(1, command)
        self.run.side_effect = producer
        with self.assertRaises(subprocess.CalledProcessError):
            self.build()
        self.assertEqual((self.args.output_dir / 'profile-3/liballrender.so').read_bytes(), b'renderer-3')
        self.assertTrue((self.args.output_dir / 'profile-3/profile.json').is_file())
        self.assertTrue((self.args.output_dir / 'profile-s/request.json').is_file())
        self.assertFalse((self.args.output_dir / 'build.json').exists())

    def test_wrong_effective_profile_link_binding_is_rejected(self):
        def producer(command, **kwargs):
            self.producer(command, **{**kwargs, 'env': {**kwargs['env'], 'CARGO_PROFILE_RELEASE_OPT_LEVEL': '3'}})
        self.run.side_effect = producer
        with self.assertRaisesRegex(RuntimeError, 'requested profile environment'):
            self.build()
        self.assertFalse((self.args.output_dir / 'build.json').exists())

    def test_changed_c_input_between_profiles_is_rejected(self):
        def producer(command, **kwargs):
            self.producer(command, **kwargs)
            if kwargs['env']['CARGO_PROFILE_RELEASE_OPT_LEVEL'] == 's':
                native = self.last_native
                native['native_link']['graphviz_config'] = {'changed': True}
                (self.root / ADAPTER.NATIVE_CACHE / 'receipt-host.json').write_text(json.dumps(native))
        self.run.side_effect = producer
        with self.assertRaisesRegex(RuntimeError, 'C inputs'):
            self.build()

    def test_missing_link_arguments_and_diagnostic_producer_are_rejected(self):
        self.run.side_effect = self.producer
        self.build()
        native = copy.deepcopy(self.last_native)
        native['cargo_argv'] = ['cargo', 'build', '--release']
        with self.assertRaisesRegex(RuntimeError, 'Cargo/link'):
            ADAPTER.accept_native(self.builder, native, self.last_env)
        native = copy.deepcopy(self.last_native)
        native['diagnostic_enabled'] = True
        with self.assertRaisesRegex(RuntimeError, 'normal host'):
            ADAPTER.accept_native(self.builder, native, self.last_env)

    def test_verification_detects_retained_artifact_and_source_changes(self):
        self.run.side_effect = self.producer
        receipt = self.build()
        binary = Path(receipt['profiles']['3']['files']['liballrender.so']['path'])
        binary.write_bytes(b'changed')
        with self.assertRaisesRegex(RuntimeError, 'Retained profile'):
            ADAPTER.verify(receipt)
        (self.root / ADAPTER.MANIFEST).write_text('changed')
        with self.assertRaisesRegex(RuntimeError, 'Native source changed'):
            ADAPTER.verify(receipt)

    def test_measure_refuses_existing_output_without_touching_previous_results(self):
        self.args.output_dir.mkdir()
        old = self.args.output_dir / 'timings.json'
        old.write_bytes(b'previous timings')
        with self.assertRaises(FileExistsError):
            ADAPTER.measure(self.args)
        self.assertEqual(old.read_bytes(), b'previous timings')
        self.run.assert_not_called()

    def extension_setup(self):
        self.run.side_effect = self.producer
        parent = self.build()
        parent_path = self.args.output_dir / 'build.json'
        # Model a genuinely different external producer, keeping the original source pin.
        external = self.base / 'external'
        script = external / 'native/render/build.py'
        script.parent.mkdir(parents=True)
        script.write_text((ADAPTER.ROOT / 'native/render/build.py').read_text() + '\n# external producer fixture\n')
        hook = external / 'scripts/workspace-storage.py'
        hook.parent.mkdir()
        hook.write_text('# inert storage hook, never executed\n')
        self.external_builder = ADAPTER.native_builder(external)
        load = ADAPTER.native_builder
        patch.object(ADAPTER, 'native_builder', side_effect=lambda root: self.external_builder if root == ADAPTER.ROOT else load(root)).start()
        self.extra = argparse.Namespace(build_receipt=parent_path, variant=ADAPTER.MIXED,
                                        output_dir=self.base / 'mixed-result')
        self.parent = parent
        self.keepers = {parent_path: parent_path.read_bytes()}
        for record in parent['profiles'].values():
            for item in record['files'].values():
                path = Path(item['path']); self.keepers[path] = path.read_bytes()
        for relative in parent['sources']:
            path = self.root / relative; self.keepers[path] = path.read_bytes()
        self.run.reset_mock()

    def extension(self):
        with contextlib.redirect_stdout(io.StringIO()):
            ADAPTER.extend(self.extra)
        return json.loads((self.extra.output_dir / 'build.json').read_text())

    def assert_keepers(self):
        for path, data in self.keepers.items():
            self.assertEqual(data, path.read_bytes(), str(path))

    def test_extension_one_producer_reuses_cache_without_mutable_final_binaries(self):
        self.extension_setup()
        for path in (self.root / ADAPTER.NATIVE_CACHE / 'host').iterdir():
            path.unlink()
        result = self.extension()
        self.assertEqual(1, self.run.call_count)
        self.assertEqual(self.run.call_args.kwargs['env']['CARGO_TARGET_DIR'],
                         str(self.root / ADAPTER.NATIVE_CACHE / 'target'))
        self.assertEqual(result['profiles']['3'], self.parent['profiles']['3'])
        record = result['profiles'][ADAPTER.MIXED]
        self.assertEqual(record['release'], ADAPTER.MIXED_RELEASE)
        self.assertEqual(str(self.root), record['executedProducer']['storage_root'])
        self.assertNotEqual(record['executedProducer']['script']['sha256'],
                            result['sources']['native/render/build.py'])
        self.assertNotEqual(record['profileBinding'], self.parent['profiles']['s']['profileBinding'])
        self.assertEqual(result['measurementProfiles'], [ADAPTER.MIXED, '3'])
        ADAPTER.verify(result)
        ADAPTER.verify(self.parent)
        self.assert_keepers()

    def test_extension_failure_keeps_request_and_original_evidence_without_retry(self):
        self.extension_setup()
        self.run.side_effect = subprocess.CalledProcessError(1, ['inert producer'])
        with self.assertRaises(subprocess.CalledProcessError):
            self.extension()
        self.assertEqual(1, self.run.call_count)
        self.assertTrue((self.extra.output_dir / 'profile-s-vello3/request.json').exists())
        self.assertFalse((self.extra.output_dir / 'build.json').exists())
        self.assert_keepers()

    def test_extension_retains_old_context_without_guessing_missing_path_and_records_new_path(self):
        self.extension_setup()
        old_binding = self.parent['profiles']['3']['profileBinding']
        with patch.dict(os.environ, {'PATH': '/new-inert-path'}):
            result = self.extension()
        self.assertEqual(old_binding, result['profiles']['3']['profileBinding'])
        self.assertEqual('/new-inert-path', result['profiles'][ADAPTER.MIXED]['contextEnvironment']['PATH'])
        ADAPTER.verify(result)
        self.assert_keepers()

    def test_extension_refuses_unbound_cache_before_producer(self):
        self.extension_setup()
        path = self.root / ADAPTER.NATIVE_CACHE / 'receipt-host.json'
        path.write_text('{}')
        with self.assertRaisesRegex(RuntimeError, 'receipt-bound'):
            self.extension()
        self.run.assert_not_called()
        self.assertFalse(self.extra.output_dir.exists())
        self.assert_keepers()

    def test_extension_rejects_source_drift_without_allowing_builder_exception(self):
        self.extension_setup()
        source = self.root / 'native/render/build.py'
        source.write_text(source.read_text() + '\n# unauthorized drift\n')
        with self.assertRaisesRegex(RuntimeError, 'Native source changed'):
            self.extension()
        self.run.assert_not_called()

    def test_extension_rejects_missing_package_override(self):
        self.extension_setup()
        def wrong(command, **kwargs):
            self.producer(command, **kwargs)
            native = self.last_native
            i = native['cargo_argv'].index('--config')
            del native['cargo_argv'][i:i+2]
            (self.root / ADAPTER.NATIVE_CACHE / 'receipt-host.json').write_text(json.dumps(native))
        self.run.side_effect = wrong
        with self.assertRaisesRegex(RuntimeError, 'Cargo/link'):
            self.extension()
        self.assertFalse((self.extra.output_dir / 'build.json').exists())
        self.assert_keepers()

    def test_extension_rejects_old_source_hash_claimed_as_executed_builder(self):
        self.extension_setup()
        def wrong(command, **kwargs):
            self.producer(command, **kwargs)
            native = self.last_native
            native['builder_sha256'] = native['sources_sha256']['native/render/build.py']
            (self.root / ADAPTER.NATIVE_CACHE / 'receipt-host.json').write_text(json.dumps(native))
        self.run.side_effect = wrong
        with self.assertRaisesRegex(RuntimeError, 'executed producer identity'):
            self.extension()
        self.assert_keepers()

    def test_extension_receipt_rejects_relabeling_and_swapped_baseline(self):
        self.extension_setup()
        result = self.extension()
        for change in ('labels', 'baseline'):
            bad = copy.deepcopy(result)
            if change == 'labels':
                bad['measurementProfiles'] = ['s', '3']
            else:
                bad['profiles']['3'] = self.parent['profiles']['s']
            with self.subTest(change=change), self.assertRaisesRegex(RuntimeError, 'baseline'):
                ADAPTER.verify(bad)

    def test_extension_receipt_rejects_wrong_storage_namespace(self):
        self.extension_setup()
        result = self.extension()
        result['profiles'][ADAPTER.MIXED]['executedProducer']['storage_root'] = str(self.base / 'external')
        with self.assertRaisesRegex(RuntimeError, 'storage check namespace'):
            ADAPTER.verify(result)

    def test_extension_measurement_uses_mixed_and_retained_3_with_same_page_coverage(self):
        self.extension_setup()
        result = self.extension()
        paths = {r['files']['liballrender.so']['path']: p for p, r in result['profiles'].items()}
        calls = []
        current = {}
        def render(command, **kwargs):
            self.assertIn(command[2], paths)
            current.update(width=int(command[6]), height=int(command[6]), page=int(command[7]),
                           pages=2, pixels='same', note='', rasterRegions=None)
            calls.append((paths[command[2]], int(command[6]), int(command[7])))
            return subprocess.CompletedProcess(command, 0)
        self.run.side_effect = render
        args = argparse.Namespace(build_receipt=self.extra.output_dir / 'build.json',
                                  output_dir=self.base / 'timed', trials=7)
        with patch.object(ADAPTER, 'decode', side_effect=lambda path: dict(current)), \
             patch.object(ADAPTER, 'host_observation', return_value={'inert': True}), \
             contextlib.redirect_stdout(io.StringIO()):
            ADAPTER.measure(args)
        timing = json.loads((args.output_dir / 'timings.json').read_text())
        self.assertEqual('complete', timing['status'])
        self.assertEqual([(1400, 0), (1400, 1), (128, 0), (128, 1)],
                         [(r['side'], r['page']) for r in timing['results']])
        self.assertEqual({ADAPTER.MIXED, '3'}, {p for p, _, _ in calls})
        for row in timing['results']:
            self.assertEqual({ADAPTER.MIXED, '3'}, set(row['trials']))
            self.assertTrue(all(len(v) == 7 for v in row['trials'].values()))
        self.assert_keepers()


class HostObservationTest(unittest.TestCase):
    def test_observations_use_load_and_affinity_without_file_reads(self):
        with patch.object(ADAPTER.time, 'monotonic', return_value=123.0), \
                patch.object(ADAPTER.os, 'cpu_count', return_value=8), \
                patch.object(ADAPTER.os, 'getloadavg', return_value=(1.0, 2.0, 3.0)), \
                patch.object(ADAPTER.os, 'sched_getaffinity', return_value={3, 1}), \
                patch.object(Path, 'read_text', side_effect=AssertionError('No pressure or other file probes')):
            self.assertEqual(ADAPTER.host_observation(), {
                'sampledMonotonic': 123.0, 'logicalCpuCount': 8, 'errors': [],
                'loadAverage': [1.0, 2.0, 3.0], 'allowedCpus': [1, 3]})


class MetadataTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / 'wire'
        class Image:
            size = (1, 1)
            def __enter__(self): return self
            def __exit__(self, *args): pass
            def convert(self, mode): return self
            def tobytes(self): return b'unchanged RGBA pixels'
        self.image = patch.dict(sys.modules, {'PIL': types.SimpleNamespace(Image=types.SimpleNamespace(open=lambda stream: Image()))})
        self.image.start()
        self.addCleanup(self.image.stop)

    def decode(self, note=b'', regions=None, magic=b'ZFR2'):
        payload = b'inert image'
        header = magic + struct.pack('<7I', 1, 1, 1, 0, 1, len(note), len(payload))
        if magic != b'ZFR1':
            header += struct.pack('<I', 0xffffffff if regions is None else len(regions))
            header += b'' if regions is None else b''.join(struct.pack('<4f', *r) for r in regions)
        self.path.write_bytes(header + note + payload)
        return ADAPTER.decode(self.path)

    def test_same_pixels_with_different_warning_bytes_do_not_compare_equal(self):
        a = self.decode(note=b'warning one')
        b = self.decode(note=b'warning two')
        self.assertEqual(a['pixels'], b['pixels'])
        self.assertNotEqual(a, b)

    def test_same_pixels_with_changed_regions_or_unknown_vs_empty_do_not_compare_equal(self):
        self.assertNotEqual(self.decode(regions=None), self.decode(regions=[]))
        a = self.decode(regions=[(0, 0, .5, 1)])
        b = self.decode(regions=[(0, 0, 1, 1)])
        self.assertEqual(a['pixels'], b['pixels'])
        self.assertNotEqual(a, b)

    def test_region_order_and_exact_wire_bits_are_preserved(self):
        regions = [(0, 0, .5, 1), (.5, 0, 1, 1)]
        self.assertNotEqual(self.decode(regions=regions), self.decode(regions=list(reversed(regions))))
        self.assertEqual(self.decode(regions=regions), self.decode(regions=regions))

    def test_nonfinite_outside_and_truncated_regions_fail(self):
        for region in [(float('nan'), 0, 1, 1), (0, 0, 2, 1), (.5, 0, .5, 1)]:
            with self.subTest(region=region), self.assertRaisesRegex(RuntimeError, 'region bounds'):
                self.decode(regions=[region])
        self.path.write_bytes(b'ZFR2' + struct.pack('<8I', 1, 1, 1, 0, 1, 0, 0, 1))
        with self.assertRaisesRegex(RuntimeError, 'Truncated raster-region'):
            ADAPTER.decode(self.path)


if __name__ == '__main__':
    unittest.main()
