"""Mixed host profile tests: inert producer/tool stubs; no Cargo or native execution."""
import argparse
import contextlib
import copy
import importlib.util
import io
import json
import os
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location('host_profile_builder', ROOT / 'native/render/build.py')
B = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(B)


# The opt-in experiment admits this historical profile, not the current shipping one.
MIXED_BASELINE = """[profile.release]
opt-level = 3
lto = "thin"
codegen-units = 1
panic = "unwind"
strip = "symbols"

[profile.release.package.merman-render]
opt-level = 2
"""


class HostProfileTest(unittest.TestCase):
    def setUp(self):
        self.link = {k: {} for k in ('recipe', 'link_inputs', 'tools', 'configure_inputs',
                                     'headers_before', 'source_authority')}
        self.link.update(linker='/pinned/cc', link_arguments=['backend.a', '-lexpat'])
        self.env = {'CARGO_PROFILE_RELEASE_OPT_LEVEL': 's', 'CARGO_INCREMENTAL': '0'}

    def test_default_host_android_and_diagnostic_commands_are_unchanged(self):
        head = ['cargo', 'rustc', '--locked', '--release', '--bin', 'render',
                '--manifest-path', 'native/render/core/Cargo.toml']
        tail = ['--', '-C', 'linker=/pinned/cc', '-C', 'link-arg=backend.a', '-C', 'link-arg=-lexpat']
        self.assertEqual(head + tail, B.cargo_command(None, False, self.link))
        self.assertEqual(head + ['--target', 'aarch64-linux-android'] + tail,
                         B.cargo_command('aarch64-linux-android', False, self.link))
        self.assertEqual(head + ['--features', 'raster-diagnostics'] + tail,
                         B.cargo_command(None, True, self.link))

    def test_mixed_override_is_exact_before_rustc_separator_and_changes_context(self):
        ordinary = B.cargo_command(None, False, self.link)
        mixed = B.cargo_command(None, False, self.link, host_vello_cpu_opt3=True)
        at = ordinary.index('--')
        self.assertEqual(ordinary[:at] + ['--config', 'profile.release.package.vello_cpu.opt-level=3'] + ordinary[at:], mixed)
        sources = {'native/render/build.py': 'old source builder', 'core.rs': 'same source'}
        original = B.link_map_context(ordinary, sources, self.link, self.env)
        # The legacy context intentionally ignores the source-tree builder, as before.
        self.assertEqual(original, B.link_map_context(ordinary, {**sources, 'native/render/build.py': 'different'}, self.link, self.env))
        first = B.link_map_context(mixed, sources, {**self.link, 'executed_producer': {'script': 'first'}}, self.env)
        second = B.link_map_context(mixed, sources, {**self.link, 'executed_producer': {'script': 'second'}}, self.env)
        self.assertNotEqual(original[0], first[0])
        self.assertNotEqual(first[1], second[1])

    def test_mixed_rejects_android_and_diagnostic_command(self):
        for target, diagnostic in [('aarch64-linux-android', False), (None, True)]:
            with self.subTest(target=target), self.assertRaises(ValueError):
                B.cargo_command(target, diagnostic, self.link, host_vello_cpu_opt3=True)

    def test_legacy_namespace_does_not_require_new_attribute(self):
        B.validate_host_profile(argparse.Namespace(), {})

    def test_default_storage_command_is_unchanged(self):
        self.assertEqual(['python3', str(ROOT / 'scripts/workspace-storage.py')], B.storage_check_command())

    def test_external_entrypoint_checks_prepared_root_and_retains_symlink_restrictions(self):
        spec = importlib.util.spec_from_file_location('inert_storage_scope_test', ROOT / 'scripts/workspace-storage.py')
        storage = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(storage)
        class StopBeforeBuild(Exception):
            pass
        for forbidden_tmp_link in (False, True):
            with self.subTest(forbidden_tmp_link=forbidden_tmp_link), tempfile.TemporaryDirectory() as directory:
                prepared = Path(directory)
                manifest = prepared / 'native/render/core/Cargo.toml'
                manifest.parent.mkdir(parents=True)
                manifest.write_text(MIXED_BASELINE)
                cache = prepared / 'build/native/dot-candidate'
                cache.mkdir(parents=True)
                target = cache / 'libfixture.la.real'; target.write_text('inert cache artifact')
                (cache / 'libfixture.la').symlink_to(target)
                if forbidden_tmp_link:
                    (prepared / '.tmp').mkdir()
                    (prepared / '.tmp/forbidden').symlink_to(target)
                calls = []
                def check_only(command, **kwargs):
                    calls.append(command)
                    self.assertEqual(['python3', str(ROOT / 'scripts/workspace-storage.py'), '--root', str(prepared)], command)
                    self.assertEqual(prepared, Path.cwd())
                    self.assertTrue(kwargs['check'])
                    # Exercise the existing storage check on this tiny fixture only.
                    storage.guard(Path(command[-1]))
                    raise StopBeforeBuild()
                saved = Path.cwd()
                try:
                    os.chdir(prepared)
                    with patch.dict(os.environ, self.env, clear=True), \
                         patch.object(sys, 'argv', [str(ROOT / 'native/render/build.py'), '--host', '--host-vello-cpu-opt3']), \
                         patch('subprocess.run', side_effect=check_only), contextlib.redirect_stdout(io.StringIO()):
                        if forbidden_tmp_link:
                            with self.assertRaisesRegex(RuntimeError, 'symlink is not permitted'):
                                runpy.run_path(str(ROOT / 'native/render/build.py'), run_name='__main__')
                        else:
                            with self.assertRaises(StopBeforeBuild):
                                runpy.run_path(str(ROOT / 'native/render/build.py'), run_name='__main__')
                finally:
                    os.chdir(saved)
                self.assertEqual(1, len(calls))
                self.assertTrue((cache / 'libfixture.la').is_symlink())
                self.assertFalse((prepared / 'build/native/render').exists())

    def test_admission_rejects_wrong_mode_before_prepare(self):
        for changes in ({'host': False}, {'raster_diagnostics': True}, {'prepare_only': True}, {'read_link_map': 'receipt'}):
            args = argparse.Namespace(**dict(dict(host_vello_cpu_opt3=True, host=True,
                raster_diagnostics=False, prepare_only=False, read_link_map=None), **changes))
            with patch.object(B, 'prepare') as prepare, self.subTest(changes=changes), self.assertRaises(ValueError):
                B.main(args, None)
            prepare.assert_not_called()

    def test_release_and_environment_overrides_are_not_silently_admitted(self):
        args = argparse.Namespace(host_vello_cpu_opt3=True, host=True, raster_diagnostics=False,
                                  prepare_only=False, read_link_map=None)
        manifest = MIXED_BASELINE
        with patch.object(Path, 'read_text', return_value=manifest):
            B.validate_host_profile(args, self.env)
            for env in ({**self.env, 'CARGO_PROFILE_RELEASE_LTO': 'fat'},
                        {**self.env, 'CARGO_PROFILE_RELEASE_OPT_LEVEL': '3'},
                        {**self.env, 'CARGO_INCREMENTAL': '1'}):
                with self.subTest(env=env), self.assertRaises(ValueError):
                    B.validate_host_profile(args, env)
        for changed in (manifest.replace('opt-level = 2', 'opt-level = 3'), manifest + 'codegen-units = 8\n'):
            with self.subTest(manifest=changed), patch.object(Path, 'read_text', return_value=changed):
                with self.assertRaises(ValueError):
                    B.validate_host_profile(args, self.env)

    def exercise_main(self, drift=False):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            script = root / 'external/native/render/build.py'
            script.parent.mkdir(parents=True)
            script.write_text('# actual external producer fixture\n')
            hook = root / 'external/scripts/workspace-storage.py'
            hook.parent.mkdir(); hook.write_text('# actual external hook\n')
            (root / 'native/render/core').mkdir(parents=True)
            (root / 'native/render/core/Cargo.toml').write_text(MIXED_BASELINE)
            (root / 'native/render/build.py').write_text('# preserved original source builder\n')
            (root / 'third_party').mkdir()
            authority = root / 'third_party/diagram-source-closure.json'; authority.write_text('{}')
            dependency = root / 'dependency.json'; dependency.write_text('{}')
            pin = root / 'pinned.json'; pin.write_text('{}')
            cache = root / 'build/native/render'; cache.mkdir(parents=True)
            target = cache / 'target'; (target / 'release').mkdir(parents=True)
            sources = {'native/render/build.py': B.digest(root / 'native/render/build.py'),
                       'native/render/core/Cargo.lock': 'inert-lock'}
            link = {**self.link, 'source_authority': B.file_identity(authority),
                    'dependency_build': B.file_identity(dependency), 'header_roots': {}}
            args = argparse.Namespace(host=True, host_vello_cpu_opt3=True, raster_diagnostics=False,
                prepare_only=False, read_link_map=None, jobs=None, abis=['arm64-v8a'], ndk='/unused',
                merman_source_root=root, cargo_target_dir=target, link_map_prefix=root / 'retained',
                upstream_root=Path("upstream"), link_map_format='gzip')
            calls = []
            def inert(command, **kwargs):
                calls.append(command)
                if command[:2] == ['cargo', 'rustc']:
                    (target / 'release/render').write_bytes(b'inert mixed renderer')
                    Path(command[-1].removeprefix('link-arg=-Wl,-Map,')).write_bytes(b'inert linker map\n')
                    if drift:
                        hook.write_text('# changed hook\n')
                elif command[0] == 'cc':
                    Path(command[command.index('-o') + 1]).write_bytes(b'inert launcher')
                else:
                    self.fail('Unexpected tool invocation: ' + repr(command))
            saved = Path.cwd()
            try:
                os.chdir(root)
                with patch.dict(os.environ, self.env, clear=True), patch.object(B, '__file__', str(script)), \
                     patch.object(B, 'ROOT', root), patch.object(B, 'prepare'), patch.object(B, 'prepare_merman'), \
                     patch.object(B, 'source_hashes', return_value=sources), patch.object(B, 'diagram_link', return_value=copy.deepcopy(link)), \
                     patch.object(B, 'projection_pins', return_value={}), \
                     patch.object(B, 'DIAGRAM_RECORDS', {}), patch.object(B, 'MERMAN_SOURCE_PIN', pin), \
                     patch.object(B.subprocess, 'run', side_effect=inert), contextlib.redirect_stdout(io.StringIO()):
                    if drift:
                        with self.assertRaisesRegex(RuntimeError, 'Executed host producer changed'):
                            B.main(args, None)
                        self.assertFalse((cache / 'receipt-host.json').exists())
                    else:
                        B.main(args, None)
                        receipt = json.loads((cache / 'receipt-host.json').read_text())
                        self.assertEqual(B.digest(script), receipt['builder_sha256'])
                        self.assertNotEqual(sources['native/render/build.py'], receipt['builder_sha256'])
                        self.assertEqual(sources, receipt['sources_sha256'])
                        self.assertEqual(str(hook), receipt['executed_producer']['storage_hook']['path'])
                        self.assertEqual(str(root), receipt['executed_producer']['storage_root'])
                        self.assertEqual(['python3', str(hook), '--root', str(root)], receipt['executed_producer']['storage_argv'])
                        self.assertEqual(receipt['executed_producer'], receipt['native_link']['executed_producer'])
                        self.assertEqual(calls[0], receipt['cargo_argv'])
            finally:
                os.chdir(saved)
            self.assertEqual(2, len(calls))

    def test_external_producer_identity_and_original_source_pin_are_distinct_in_receipt(self):
        self.exercise_main()

    def test_external_hook_drift_prevents_success_receipt(self):
        self.exercise_main(drift=True)


if __name__ == '__main__':
    unittest.main()
