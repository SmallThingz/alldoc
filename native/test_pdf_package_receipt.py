"""Real receipt consumer with synthetic ELF/source fixtures, never an Android build."""
import copy
import json
from pathlib import Path
import shutil
import subprocess
import sys
import unittest
from unittest.mock import patch

import pdf_build_receipt as receipt
import test_pdf_build_receipt as fixture
from test_pdf_build_receipt import elf


class PdfPackageReceipt(unittest.TestCase):
    def setUp(self):
        f = fixture.PdfBuildReceipt(methodName='runTest')
        self.addCleanup(f.doCleanups)
        f.setUp()
        self.f = f
        # The real preparer emits this exact canonical source stamp.
        stamp = receipt.source_stamp(f.root, receipt.package_configs(f.root), f.source/'Cargo.lock')
        (f.source/'prepared-source.json').write_text(json.dumps(stamp, sort_keys=True) + '\n')
        self.command = [str(f.tool), 'build', '--locked', '--release', '--bin', 'allpdf',
                        '--no-default-features', '--manifest-path', str(f.source/'Cargo.toml'),
                        '--target', 'aarch64-linux-android', '--message-format=json-render-diagnostics']
        receipt.finish(f.root, f.source, receipt.inputs(f.root, f.source), f.tools,
                       f.artifact, f.staged, 'arm64-v8a', self.command, {}, f.output)
        self.observed = json.loads(f.output.read_text())

    def verify(self, **kw):
        return receipt.verify_package(self.f.root, self.f.staged, self.f.output, 'arm64-v8a', **kw)

    def save(self, data):
        self.f.output.write_text(json.dumps(data))

    def snapshot(self):
        return {str(p.relative_to(self.f.base)): receipt.identity(p)
                for p in self.f.base.rglob('*') if p.is_file()}

    def test_accepts_current_receipt_without_disposable_source_or_producer_tools(self):
        shutil.rmtree(self.f.source)
        self.f.tool.unlink()
        before = self.snapshot()
        with patch.object(receipt.subprocess, 'Popen', side_effect=AssertionError('must not execute')):
            self.assertEqual(self.verify(), {'abi': 'arm64-v8a', 'diagnostic': False,
                                           'binary': self.observed['binary']})
        self.assertEqual(self.snapshot(), before)

    def test_all_current_sources_and_added_removed_inventory_bind(self):
        for name in self.observed['inputs']['app']:
            with self.subTest(name=name):
                path = self.f.root/name
                original = path.read_bytes()
                path.write_bytes(original + b'\nchanged')
                with self.assertRaises((RuntimeError, ValueError)):
                    self.verify()
                path.write_bytes(original)
        added = self.f.root/'native/pdf/src/extra.rs'
        added.write_bytes(b'extra')
        with self.assertRaisesRegex(RuntimeError, 'source inputs'):
            self.verify()
        added.unlink()
        original = self.f.root/'native/pdf/src/main.rs'
        original.unlink()
        with self.assertRaisesRegex(RuntimeError, 'source inputs'):
            self.verify()

    def test_receipt_inventory_projection_lock_stamp_and_abi_are_not_optional(self):
        changes = []
        def change(fn):
            item = copy.deepcopy(self.observed)
            fn(item)
            changes.append(item)
        change(lambda x: x.update(schema=True))
        change(lambda x: x.update(abi='x86_64'))
        change(lambda x: x['inputs']['app'].pop('native/pdf/src/main.rs'))
        change(lambda x: x['inputs']['app'].update(extra={'bytes': 0, 'sha256': '0'*64}))
        change(lambda x: x['inputs']['prepared'].pop('vendor/lopdf/src/lib.rs'))
        change(lambda x: x['inputs']['prepared'].update(extra={'bytes': 0, 'sha256': '0'*64}))
        for path in self.observed['inputs']['prepared']:
            change(lambda x, path=path: x['inputs']['prepared'][path].update(sha256='0'*64))
        change(lambda x: x['inputs']['prepared']['vendor/lopdf/src/lib.rs'].update(bytes=True))
        for item in changes:
            with self.subTest(item=item):
                self.save(item)
                before = self.snapshot()
                with self.assertRaises(RuntimeError):
                    self.verify()
                self.assertEqual(self.snapshot(), before)

    def test_binary_digest_and_actual_elf_layout_both_required(self):
        for data, match_digest in [(b'wrong output', False), (elf(machine=62), True),
                                  (elf(executable=False), True), (elf(alignment=4096), True)]:
            with self.subTest(data=data[:20], digest=match_digest):
                self.f.staged.write_bytes(data)
                value = copy.deepcopy(self.observed)
                if match_digest:
                    value['binary'] = receipt.identity(self.f.staged)
                self.save(value)
                with self.assertRaises(RuntimeError):
                    self.verify()

    def test_selected_app_revision_binds_current_sources_not_checkout_head(self):
        from check_pdf_receipt import verify_revision
        root = self.f.root
        def git(*args):
            return subprocess.check_output(['git', '-C', root, *args]).decode().strip()
        notice = root/'app/src/main/assets/pdf-notices.txt'
        notice.parent.mkdir(parents=True)
        notice.write_text('PDF notice')
        git('init', '-q')
        git('add', '.')
        git('-c', 'user.name=Fixture', '-c', 'user.email=test@invalid', 'commit', '-qm', 'PDF fixture')
        rev = git('rev-parse', 'HEAD')
        verify_revision(root, rev)
        extra = root/'native/pdf/src/extra.rs'
        extra.write_text('// not in selected source')
        with self.assertRaisesRegex(ValueError, 'selected app revision'):
            verify_revision(root, rev)
        extra.unlink()
        main = root/'native/pdf/src/main.rs'
        main.unlink()
        with self.assertRaisesRegex(ValueError, 'selected app revision'):
            verify_revision(root, rev)
        git('restore', 'native/pdf/src/main.rs')
        notice.write_text('unmatched notice')
        with self.assertRaisesRegex(ValueError, 'selected app revision'):
            verify_revision(root, rev)
        git('restore', 'app/src/main/assets/pdf-notices.txt')
        (root/'unrelated').write_text('application working copy')
        verify_revision(root, rev)

    def test_offline_normal_worker_is_not_a_timing_build(self):
        for jobs in [[], ['-j', '1']]:
            with self.subTest(jobs=jobs):
                normal = copy.deepcopy(self.observed)
                normal['command'][9:9] = ['--offline', *jobs]
                self.save(normal)
                self.assertEqual(self.verify(), {'abi': 'arm64-v8a', 'diagnostic': False,
                                                 'binary': normal['binary']})

    def test_normal_diagnostic_profile_target_and_job_count(self):
        diagnostic = copy.deepcopy(self.observed)
        diagnostic['command'][9:9] = ['--offline', '--features', 'cold-phase-trace']
        self.save(diagnostic)
        with self.assertRaisesRegex(RuntimeError, 'diagnostic'):
            self.verify()
        self.assertTrue(self.verify(allow_diagnostics=True)['diagnostic'])
        invalid = []
        for i, token in [(2, '--frozen'), (3, '--debug'), (5, 'another-bin'),
                         (6, '--all-features'), (8, 'relative/Cargo.toml'),
                         (10, 'x86_64-linux-android')]:
            value = copy.deepcopy(self.observed)
            value['command'][i] = token
            invalid.append(value)
        for flags in [['--features', 'cold-phase-trace'], ['--offline', '--offline'],
                      ['--offline', '--features', 'unexpected'], ['-j', '0'],
                      ['-j', '-1'], ['-j', '1', '-j', '2'], ['--profile', 'release'], ['--target', 'other']]:
            value = copy.deepcopy(self.observed)
            value['command'][9:9] = flags
            invalid.append(value)
        for value in invalid:
            with self.subTest(command=value['command']):
                self.save(value)
                with self.assertRaises(RuntimeError):
                    self.verify(allow_diagnostics=True)
        jobs = copy.deepcopy(self.observed)
        jobs['command'][9:9] = ['-j', '2']
        self.save(jobs)
        self.assertFalse(self.verify()['diagnostic'])

    def test_missing_malformed_oversized_receipts_refuse_without_execution(self):
        for data in [b'{', b'[]', b'null', b'{}', b'x'*(2*1024*1024+1)]:
            self.f.output.write_bytes(data)
            with self.assertRaises(RuntimeError):
                self.verify()
        self.f.output.unlink()
        with self.assertRaises(FileNotFoundError):
            self.verify()

    def test_actual_readonly_cli_accepts_and_refuses_the_staged_input(self):
        command = [sys.executable, '-B', str(Path(__file__).with_name('check_pdf_receipt.py')),
                   '--root', str(self.f.root), '--worker', str(self.f.staged),
                   '--receipt', str(self.f.output), '--abi', 'arm64-v8a']
        before = self.snapshot()
        result = subprocess.run(command, capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('not Android runtime acceptance', result.stdout)
        self.assertEqual(self.snapshot(), before)
        for expected, rc in [(self.observed['binary']['sha256'], 0), ('a' * 64, 1)]:
            pinned = subprocess.run(command + ['--expected-sha256', expected],
                                    capture_output=True, text=True, timeout=10)
            self.assertEqual(pinned.returncode, rc, pinned.stderr)
            if rc:
                self.assertIn('qualified paper-grain worker', pinned.stderr)
        self.f.staged.write_bytes(b'wrong worker')
        before = self.snapshot()
        result = subprocess.run(command, capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn('differs from its build receipt', result.stderr)
        self.assertEqual(self.snapshot(), before)

    def test_producer_inventory_and_package_consumer_share_complete_inputs(self):
        data = receipt.inputs(self.f.root, self.f.source)
        self.assertEqual(data['app'], receipt.app_inputs(self.f.root))
        self.assertEqual(set(data['app']), {
            'native/build_pdf.py', 'native/pdf_build_receipt.py', 'native/verify_elf.py',
            'native/prepare_pdf_source.py', 'native/pdf/Cargo.toml', 'native/pdf/Cargo.lock',
            'native/pdf/src/main.rs', 'third_party/pdf-extract.json', 'third_party/lopdf.json',
            'third_party/change.patch', 'NOTICE', '.cargo/config.toml'})
        self.assertEqual(set(data['prepared']), {'Cargo.toml', 'Cargo.lock', 'prepared-source.json',
            'vendor/pdf-extract/src/lib.rs', 'vendor/pdf-extract/LICENSE-MIT-DECLARATION.txt',
            'vendor/lopdf/src/lib.rs', 'vendor/lopdf/LICENSE-MIT-DECLARATION.txt'})
        added = self.f.source/'vendor/lopdf/extra.rs'
        added.write_bytes(b'extra')
        with self.assertRaisesRegex(RuntimeError, 'inventory'):
            receipt.inputs(self.f.root, self.f.source)

    def test_exact_stock_merge_wiring_preserves_existing_reader_and_release_gates(self):
        current = Path(__file__).resolve().parents[1]/'app/build.gradle'
        data = current.read_text()
        block = data.split('// Reuse the producer', 1)[1].split('// Package the same scoped grant', 1)[0]
        self.assertIn("dependsOn(verifyNativeReaders)", block)
        self.assertIn("dependsOn(name.startsWith('mergeDebug') ? verifyDebugPdfWorker : verifyPdfWorker)", block)
        strict = block.split("tasks.register('verifyPdfWorker', Exec) {")[1].split('}')[0]
        self.assertIn('commandLine(pdfCheckCommand)', strict)
        self.assertNotIn('allow-diagnostics', strict)
        self.assertIn("pdfDebugTiming ? ['--allow-diagnostics'] : []", block)
        self.assertIn("build/native/pdf/receipts/arm64-v8a.json", block)
        self.assertIn("['python3', '-B',", block)
        self.assertIn("apply from: rootProject.file('scripts/render-worker-pair.gradle')", data)
        self.assertIn('def pair = rendererPair.get().binaries', data)
        renderer = (current.parents[1]/'scripts/render-worker-pair.gradle').read_text()
        self.assertIn('digest.digest().encodeHex().toString() != receipt.sources_sha256[path]', renderer)
        self.assertIn("Packaged PDF worker differs from the qualified paper-grain worker.", data)
        self.assertIn("buildConfigField 'boolean', 'READER_TIMING', 'false'", data)
        # This source control is not Gradle task execution or APK qualification.


if __name__ == '__main__':
    unittest.main()
