"""Real system-zip fixture tests; every APK-like file lives in a test tempdir."""
import importlib.util
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import zipfile
import zlib

SPEC = importlib.util.spec_from_file_location('reuse_apk_compression',
                                             Path(__file__).with_name('reuse-apk-compression.py'))
reuse = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(reuse)  # Definitions only: main is not invoked.
META = reuse.METADATA
NOTICE = reuse.UI_NOTICE
PROFILE = reuse.BASELINE_PROFILE
PROFILE_METADATA = reuse.BASELINE_PROFILE_METADATA
NATIVE = 'lib/arm64-v8a/libfixture.so'
ASSET = 'assets/unchanged.txt'


class ReuseCompressionTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='alldoc-compression-test-')
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.contents = {'classes.dex': b'dex\n039\0old-fixture-code' * 128,
                         'classes2.dex': b'dex\n039\0second-fixture-code' * 64,
                         META: b'repositories { revision: "old-fixture" }\n',
                         NOTICE: b'UI revision: old-fixture\nunchanged legal fixture body\n',
                         PROFILE: b'old generated profile fixture',
                         PROFILE_METADATA: b'old generated profile metadata fixture',
                         NATIVE: bytes(range(256)) * 1024,
                         ASSET: b'unchanged fixture asset\n' * 1024,
                         'AndroidManifest.xml': b'fixture-manifest-not-a-real-app'}
        self.old = self.archive('old', self.contents, level='9')
        self.output = self.root / 'fresh-unaligned.apk'

    def archive(self, name, contents, level='1'):
        work = self.root / (name + '-contents')
        work.mkdir()
        for entry, data in contents.items():
            p = work / entry
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(data)
        output = self.root / (name + '.apk')
        subprocess.run([reuse.ZIP, '-q', '-X', '-D', '-' + level, str(output), *sorted(contents)],
                       cwd=work, env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C'},
                       stdin=subprocess.DEVNULL, capture_output=True, check=True)
        return output

    def final(self, **changes):
        return self.archive('completed', dict(self.contents, **changes))

    def success(self, final, replacements, **options):
        original_hashes = reuse.sha256(self.old), reuse.sha256(final)
        raw = reuse.compressed_payloads(self.old)
        report = reuse.prepare(self.old, final, self.output, replacements=replacements, **options)
        self.assertEqual(original_hashes, (reuse.sha256(self.old), reuse.sha256(final)))
        self.assertEqual([], reuse.verify_payload(self.output, final)['differentEntries'])
        after = reuse.compressed_payloads(self.output)
        for name in self.contents.keys() - set(replacements):
            self.assertEqual(raw[name], after[name], name)
        self.assertEqual(raw[NATIVE], after[NATIVE])
        self.assertEqual(set(replacements), set(report['preflightDifferences']))
        self.assertEqual(reuse.sha256(self.output), report['outputSha256'])
        self.assertTrue(report['requiresAlignmentWithoutRecompressionAndResigning'])
        self.assertEqual(1, self.output.stat().st_nlink)
        self.assertEqual([], list(self.root.glob('.reuse-apk-*')))
        return report

    def rejected(self, final, replacements, exception=ValueError, **options):
        original_hashes = reuse.sha256(self.old), reuse.sha256(final)
        with self.assertRaises(exception):
            reuse.prepare(self.old, final, self.output, replacements=replacements, **options)
        self.assertFalse(os.path.lexists(self.output))
        self.assertEqual(original_hashes, (reuse.sha256(self.old), reuse.sha256(final)))
        self.assertEqual([], list(self.root.glob('.reuse-apk-*')))

    def test_dex_and_git_replaced_native_raw_preserved(self):
        self.success(self.final(**{'classes.dex': b'new fixture DEX' * 1000, META: b'new Git revision'}),
                     ['classes.dex', META])

    def test_dex_only_preserves_metadata_compressed_bytes(self):
        self.success(self.final(**{'classes.dex': b'new fixture DEX'}), ['classes.dex'])

    def test_git_only_preserves_all_dex_compressed_bytes(self):
        self.success(self.final(**{META: b'new fixture Git revision'}), [META])

    def test_multiple_existing_dex_replacements(self):
        self.success(self.final(**{'classes.dex': b'first new DEX', 'classes2.dex': b'second new DEX'}),
                     ['classes.dex', 'classes2.dex'])

    def test_explicit_ui_notice_with_dex_and_git_preserves_native_streams(self):
        notice = b'UI revision: new-fixture\nunchanged legal fixture body\n'
        self.success(self.final(**{'classes.dex': b'new fixture DEX', META: b'new Git revision', NOTICE: notice}),
                     ['classes.dex', META, NOTICE])
        with zipfile.ZipFile(self.output) as archive:
            self.assertEqual(notice, archive.read(NOTICE))

    def test_notice_only_preserves_all_other_compressed_entries(self):
        self.success(self.final(**{NOTICE: b'new reviewed notice fixture'}), [NOTICE])

    def test_ui_notice_difference_requires_explicit_declaration(self):
        self.rejected(self.final(**{'classes.dex': b'changed', NOTICE: b'changed notice'}), ['classes.dex'])

    def test_five_explicit_replacements_preserve_unchanged_native_streams(self):
        changes = {'classes.dex': b'new DEX', META: b'new revision', NOTICE: b'new notice',
                   PROFILE: b'new generated profile', PROFILE_METADATA: b'new generated metadata'}
        self.success(self.final(**changes), list(changes))

    def test_profile_only_preserves_other_profile_and_all_native_streams(self):
        self.success(self.final(**{PROFILE: b'new profile only'}), [PROFILE])

    def test_profile_metadata_only_preserves_profile_and_all_native_streams(self):
        self.success(self.final(**{PROFILE_METADATA: b'new profile metadata only'}), [PROFILE_METADATA])

    def test_each_profile_difference_requires_declaration_and_strict_verify_rejects(self):
        for index, name in enumerate((PROFILE, PROFILE_METADATA)):
            with self.subTest(name=name):
                final = self.archive('profile-change-' + str(index),
                                     dict(self.contents, **{'classes.dex': b'changed', name: b'changed profile'}))
                self.rejected(final, ['classes.dex'])
                with self.assertRaises(ValueError):
                    reuse.verify_payload(self.old, final)

    def test_profile_allowance_does_not_extend_to_neighbor_or_wildcard_paths(self):
        for index, name in enumerate(('assets/dexopt/other.prof', 'assets/dexopt/baseline.prof.bak',
                                      'assets/dexopt/baseline.profm.bak', 'assets/dexopt/*.prof',
                                      'assets/dexopt/', 'assets/other/baseline.prof')):
            contents = dict(self.contents, **{name: b'old fixture'})
            # Directory/wildcard spellings are rejected by declaration validation before ZIP access.
            with self.subTest(name=name), self.assertRaises(ValueError):
                reuse.replacement_names([name])
            if name.endswith('/'):
                continue
            old = self.archive('profile-neighbor-old-' + str(index), contents)
            final = self.archive('profile-neighbor-new-' + str(index), dict(contents, **{name: b'changed'}))
            with self.subTest(name=name), self.assertRaises(ValueError):
                reuse.prepare(old, final, self.output, replacements=[name])
            self.assertFalse(self.output.exists())

    def test_no_other_notice_or_asset_name_is_allowed(self):
        for name in ('assets/render-notices.txt', 'assets/native-ui-notices.txt.bak',
                     'assets/other/native-ui-notices.txt', 'assets/*.txt'):
            contents = dict(self.contents, **{name: b'old fixture'})
            old = self.archive('old-for-' + str(len(name)), contents)
            final = self.archive('final-for-' + str(len(name)), dict(contents, **{name: b'changed fixture'}))
            with self.subTest(name=name), self.assertRaises(ValueError):
                reuse.prepare(old, final, self.output, replacements=[name])
            self.assertFalse(self.output.exists())

    def test_strict_verify_has_no_implicit_metadata_or_dex_allowance(self):
        final = self.final(**{'classes.dex': b'changed', META: b'changed'})
        with self.assertRaises(ValueError):
            reuse.verify_payload(self.old, final)

    def test_undeclared_dex_change_rejected(self):
        self.rejected(self.final(**{'classes.dex': b'changed', META: b'changed'}), [META])

    def test_assets_and_native_changes_rejected_even_if_declared(self):
        final = self.final(**{ASSET: b'changed asset', NATIVE: b'changed native', 'classes.dex': b'changed'})
        self.rejected(final, ['classes.dex'])
        self.rejected(final, ['classes.dex', ASSET, NATIVE])

    def test_added_or_removed_entries_rejected(self):
        added = self.archive('added', dict(self.contents, **{'classes3.dex': b'new member'}))
        self.rejected(added, ['classes3.dex'])
        removed = dict(self.contents)
        del removed[ASSET]
        self.rejected(self.archive('removed', removed), [META])

    def test_duplicate_unused_invalid_or_empty_replacement_declarations(self):
        final = self.final(**{'classes.dex': b'changed'})
        for names in ([], ['classes.dex', 'classes.dex'], ['classes.dex', META], ['classes.dex', NOTICE],
                      ['classes.dex', PROFILE], ['classes.dex', PROFILE_METADATA], [PROFILE, PROFILE],
                      ['classes1.dex'], ['classes01.dex'], ['../classes.dex'], ['assets/classes.dex']):
            with self.subTest(names=names):
                self.rejected(final, names)

    def test_existing_output_and_symlink_never_overwritten(self):
        final = self.final(**{'classes.dex': b'changed'})
        self.output.write_bytes(b'keeper')
        with self.assertRaises(ValueError):
            reuse.prepare(self.old, final, self.output, replacements=['classes.dex'])
        self.assertEqual(b'keeper', self.output.read_bytes())
        self.output.unlink()
        self.output.symlink_to(self.old)
        with self.assertRaises(ValueError):
            reuse.prepare(self.old, final, self.output, replacements=['classes.dex'])
        self.assertTrue(self.output.is_symlink())

    def test_late_output_collision_exclusive_publication(self):
        final = self.final(**{'classes.dex': b'changed'})
        original_link = os.link

        def race(source, destination):
            Path(destination).write_bytes(b'late keeper')
            return original_link(source, destination)

        with mock.patch.object(reuse.os, 'link', side_effect=race), self.assertRaises(FileExistsError):
            reuse.prepare(self.old, final, self.output, replacements=['classes.dex'])
        self.assertEqual(b'late keeper', self.output.read_bytes())

    def test_recompression_of_unchanged_payload_detected(self):
        final = self.final(**{'classes.dex': b'changed'})
        run = reuse.run_zip

        def tamper(arguments, cwd):
            result = run(arguments, cwd)
            if arguments[0] == '-X':
                asset = Path(cwd) / ASSET
                asset.parent.mkdir(parents=True, exist_ok=True)
                asset.write_bytes(self.contents[ASSET])
                run(['-X', '-D', '-0', arguments[3], ASSET], cwd)
            return result

        with mock.patch.object(reuse, 'run_zip', side_effect=tamper):
            self.rejected(final, ['classes.dex'])

    def test_input_stamp_change_before_publication_detected(self):
        final = self.final(**{'classes.dex': b'changed'})
        run = reuse.run_zip

        def drift(arguments, cwd):
            result = run(arguments, cwd)
            st = final.stat()
            os.utime(final, ns=(st.st_atime_ns, st.st_mtime_ns + 1_000_000_000))
            return result

        with mock.patch.object(reuse, 'run_zip', side_effect=drift):
            self.rejected(final, ['classes.dex'])

    def test_zip_failure_has_no_publication_or_fallback(self):
        final = self.final(**{'classes.dex': b'changed'})
        with mock.patch.object(reuse, 'run_zip', side_effect=ValueError('fixture zip failure')) as run:
            self.rejected(final, ['classes.dex'])
            self.assertEqual(1, run.call_count)

    def test_default_never_invokes_zopfli_or_changes_receipt_schema(self):
        with mock.patch.object(reuse, 'zopfli_deflate', side_effect=AssertionError('unexpected encoder')):
            report = self.success(self.final(**{'classes.dex': b'new DEX' * 1000}), ['classes.dex'])
        self.assertNotIn('selectiveCompression', report)

    def test_real_zopfli_selects_smaller_dex_notice_and_preserves_every_other_stream(self):
        changes = {'classes.dex': b'new fixture DEX\x00' * 10000,
                   'classes2.dex': bytes(range(256)) * 200,
                   NOTICE: b'New revision\nComplete required legal text preserved\n' * 1000,
                   META: b'new revision', PROFILE: b'new generated profile'}
        with mock.patch.object(reuse, 'zopfli_deflate', wraps=reuse.zopfli_deflate) as encoder:
            report = self.success(self.final(**changes), list(changes), selective_zopfli=True)
        self.assertEqual(3, encoder.call_count)
        detail = report['selectiveCompression']
        self.assertEqual({'classes.dex', 'classes2.dex', NOTICE}, {r['entry'] for r in detail['entries']})
        self.assertEqual('zopfli/raw-deflate', detail['algorithm'])
        self.assertEqual(list(reuse.ZOPFLI_ARGUMENTS), detail['arguments'])
        self.assertEqual(reuse.sha256(reuse.PIGZ), detail['executableSha256'])
        self.assertGreater(detail['savedPayloadBytes'], 0)
        actual = reuse.compressed_payloads(self.output)
        for row in detail['entries']:
            self.assertTrue(row['exactRoundTrip'])
            self.assertEqual(row['selectedCompressedBytes'], actual[row['entry']]['compressedBytes'])
            self.assertEqual(row['selectedMethod'], actual[row['entry']]['method'])
            self.assertEqual(row['selected'], row['zopfliCompressedBytes'] < row['defaultCompressedBytes'])

    def test_larger_valid_deflate_keeps_default_stream_exactly(self):
        payload = b'new fixture DEX' * 1000
        final = self.final(**{'classes.dex': payload})
        baseline = self.root / 'default.apk'
        reuse.prepare(self.old, final, baseline, replacements=['classes.dex'])
        compressor = zlib.compressobj(0, zlib.DEFLATED, -15)
        raw = compressor.compress(payload) + compressor.flush()
        with mock.patch.object(reuse, 'zopfli_deflate', return_value=raw):
            report = self.success(final, ['classes.dex'], selective_zopfli=True)
        self.assertEqual(reuse.compressed_payloads(baseline), reuse.compressed_payloads(self.output))
        self.assertFalse(report['selectiveCompression']['entries'][0]['selected'])
        self.assertEqual(0, report['selectiveCompression']['savedPayloadBytes'])

    def test_equal_size_deflate_keeps_default_streams(self):
        final = self.final(**{'classes.dex': b'new fixture DEX' * 1000})
        baseline = self.root / 'default.apk'
        reuse.prepare(self.old, final, baseline, replacements=['classes.dex'])
        with zipfile.ZipFile(baseline) as archive, baseline.open('rb') as source:
            row = archive.getinfo('classes.dex')
            source.seek(row.header_offset)
            header = source.read(30)
            name_length, extra_length = reuse.struct.unpack_from('<HH', header, 26)
            source.seek(name_length + extra_length, os.SEEK_CUR)
            raw = source.read(row.compress_size)
        with mock.patch.object(reuse, 'zopfli_deflate', return_value=raw):
            report = self.success(final, ['classes.dex'], selective_zopfli=True)
        self.assertFalse(report['selectiveCompression']['entries'][0]['selected'])
        self.assertEqual(reuse.compressed_payloads(baseline), reuse.compressed_payloads(self.output))

    def test_selective_metadata_and_profiles_do_not_require_encoder(self):
        changes = {META: b'new revision', PROFILE: b'new profile', PROFILE_METADATA: b'new metadata'}
        with mock.patch.object(reuse, 'PIGZ', '/missing/encoder'):
            report = self.success(self.final(**changes), list(changes), selective_zopfli=True)
        self.assertEqual([], report['selectiveCompression']['entries'])

    def test_missing_encoder_fails_without_publication(self):
        with mock.patch.object(reuse, 'PIGZ', '/missing/encoder'):
            self.rejected(self.final(**{'classes.dex': b'changed'}), ['classes.dex'], selective_zopfli=True)

    def test_invalid_or_different_encoder_payload_fails_closed(self):
        final = self.final(**{'classes.dex': b'changed'})
        c = zlib.compressobj(9, zlib.DEFLATED, -15)
        different = c.compress(b'wrong payload') + c.flush()
        c = zlib.compressobj(9, zlib.DEFLATED, -15)
        correct = c.compress(b'changed') + c.flush()
        for raw in (b'invalid', different, correct + b'trailing', correct[:-1]):
            with self.subTest(raw=raw), mock.patch.object(reuse, 'zopfli_deflate', return_value=raw):
                self.rejected(final, ['classes.dex'], exception=(ValueError, zlib.error), selective_zopfli=True)

    def test_encoder_failure_leaves_inputs_and_no_output(self):
        final = self.final(**{'classes.dex': b'changed'})
        for failure in (ValueError('encoder failed'), OSError('encoder unavailable')):
            with mock.patch.object(reuse, 'zopfli_deflate', side_effect=failure):
                self.rejected(final, ['classes.dex'], exception=type(failure), selective_zopfli=True)

    def test_real_gzip_framing_crc_and_unexpected_trailer_rejected(self):
        for stdout in (b'', b'\x1f\x8b\x08\x08' + b'\0' * 20,
                       b'\x1f\x8b\x08\x00' + b'\0' * 20):
            with mock.patch.object(reuse.subprocess, 'run', return_value=
                                   subprocess.CompletedProcess([], 0, stdout, b'')):
                with self.assertRaises(ValueError):
                    reuse.zopfli_deflate(b'fixture')
        with mock.patch.object(reuse.subprocess, 'run', return_value=
                               subprocess.CompletedProcess([], 1, b'', b'failed')):
            with self.assertRaises(ValueError):
                reuse.zopfli_deflate(b'fixture')

    def test_encoder_uses_default_workers_without_timeout(self):
        payload = b'encoder fixture' * 100
        compressor = zlib.compressobj(9, zlib.DEFLATED, 31)
        gzip = compressor.compress(payload) + compressor.flush()
        with mock.patch.object(reuse.subprocess, 'run', return_value=
                               subprocess.CompletedProcess([], 0, gzip, b'')) as run:
            reuse.zopfli_deflate(payload)
        args, options = run.call_args
        self.assertNotIn('-p', args[0])
        self.assertNotIn('timeout', options)
        self.assertEqual([reuse.PIGZ, '-11', '-I', '5', '-b', '4096', '-c', '-n'], args[0])

    def test_selective_option_does_not_expand_replacement_allowlist(self):
        final = self.final(**{NATIVE: b'changed native'})
        self.rejected(final, [NATIVE], selective_zopfli=True)

    def test_raw_rewriter_handles_descriptors_stored_entries_and_comments(self):
        class Unseekable(io.BytesIO):
            def seek(self, *args):
                raise io.UnsupportedOperation('fixture uses data descriptors')

        memory = Unseekable()
        with zipfile.ZipFile(memory, 'w') as archive:
            archive.comment = b'archive comment'
            for name, payload in self.contents.items():
                row = zipfile.ZipInfo(name)
                row.compress_type = zipfile.ZIP_STORED if name == ASSET else zipfile.ZIP_DEFLATED
                row.comment = b'entry comment'
                row.external_attr = 0o100600 << 16
                archive.writestr(row, payload)
        source = self.root / 'descriptors.zip'
        source.write_bytes(memory.getvalue())
        raw = reuse.zopfli_deflate(self.contents['classes.dex'])
        reuse.rewrite_streams(source, self.output, {'classes.dex': raw})
        self.assertEqual([], reuse.verify_payload(self.output, source)['differentEntries'])
        before, after = reuse.compressed_payloads(source), reuse.compressed_payloads(self.output)
        for name in self.contents.keys() - {'classes.dex'}:
            self.assertEqual(before[name], after[name])
        with zipfile.ZipFile(self.output) as archive:
            self.assertEqual(b'archive comment', archive.comment)
            for row in archive.infolist():
                self.assertEqual(b'entry comment', row.comment)
                self.assertEqual(0o100600 << 16, row.external_attr)
                self.assertFalse(row.flag_bits & 8)

    def test_rewriter_corruption_cannot_publish(self):
        final = self.final(**{'classes.dex': b'new fixture DEX' * 10000})
        def corrupt(source, destination, replacements):
            destination.write_bytes(b'broken zip')
        with mock.patch.object(reuse, 'rewrite_streams', side_effect=corrupt):
            self.rejected(final, ['classes.dex'], exception=zipfile.BadZipFile, selective_zopfli=True)

    def test_raw_rewriter_stored_to_deflate_sets_required_version(self):
        source = self.archive('stored', self.contents, level='0')
        raw = reuse.zopfli_deflate(self.contents['classes.dex'])
        reuse.rewrite_streams(source, self.output, {'classes.dex': raw})
        self.assertEqual([], reuse.verify_payload(self.output, source)['differentEntries'])
        with zipfile.ZipFile(self.output) as archive, self.output.open('rb') as stream:
            row = archive.getinfo('classes.dex')
            self.assertEqual(zipfile.ZIP_DEFLATED, row.compress_type)
            self.assertEqual(20, row.extract_version)
            stream.seek(row.header_offset + 4)
            self.assertEqual(20, int.from_bytes(stream.read(2), 'little'))

    def test_raw_rewriter_rejects_zip64_extra(self):
        source = self.root / 'zip64.zip'
        with zipfile.ZipFile(source, 'w') as archive:
            for name, payload in self.contents.items():
                row = zipfile.ZipInfo(name)
                row.extra = b'\x01\x00\x00\x00'  # ZIP64 field is not supported even without size sentinels.
                archive.writestr(row, payload)
        with self.assertRaisesRegex(ValueError, 'ZIP64'):
            reuse.rewrite_streams(source, self.output, {})

    def local_padding_fixture(self, padding, name):
        # Model zipalign's local-only padding without invoking a packaging tool.
        data = bytearray(self.old.read_bytes())
        with zipfile.ZipFile(self.old) as archive:
            first = min(archive.infolist(), key=lambda row: row.header_offset)
            directory = archive.start_dir
        n, e = reuse.struct.unpack_from('<HH', data, first.header_offset + 26)
        end = first.header_offset + 30 + n + e
        data[end:end] = padding
        reuse.struct.pack_into('<H', data, first.header_offset + 28, e + len(padding))
        cursor = directory + len(padding)
        while data[cursor:cursor + 4] == b'PK\x01\x02':
            offset = reuse.struct.unpack_from('<I', data, cursor + 42)[0]
            if offset > first.header_offset:
                reuse.struct.pack_into('<I', data, cursor + 42, offset + len(padding))
            n, e, c = reuse.struct.unpack_from('<HHH', data, cursor + 28)
            cursor += 46 + n + e + c
        self.assertEqual(b'PK\x05\x06', data[cursor:cursor + 4])
        reuse.struct.pack_into('<I', data, cursor + 16, directory + len(padding))
        source = self.root / name
        source.write_bytes(data)
        return source

    def test_raw_rewriter_preserves_local_zero_alignment_padding(self):
        for count in (1, 2, 3):
            source = self.local_padding_fixture(b'\0' * count, 'padded-' + str(count) + '.zip')
            output = self.root / ('rewritten-' + str(count) + '.zip')
            reuse.rewrite_streams(source, output, {})
            self.assertEqual([], reuse.verify_payload(output, source)['differentEntries'])
            self.assertEqual(reuse.compressed_payloads(source), reuse.compressed_payloads(output))

    def test_raw_rewriter_rejects_nonzero_incomplete_local_extra(self):
        source = self.local_padding_fixture(b'\0\x01', 'bad-padding.zip')
        with self.assertRaisesRegex(ValueError, 'Truncated ZIP extra'):
            reuse.rewrite_streams(source, self.output, {})

    def test_valid_but_wrong_rewriter_output_cannot_publish(self):
        final = self.final(**{'classes.dex': b'new fixture DEX' * 10000})
        def wrong_payload(source, destination, replacements):
            with zipfile.ZipFile(source) as original, zipfile.ZipFile(destination, 'w') as rewritten:
                for row in original.infolist():
                    rewritten.writestr(row, b'wrong' if row.filename == 'classes.dex' else original.read(row))
        with mock.patch.object(reuse, 'rewrite_streams', side_effect=wrong_payload):
            self.rejected(final, ['classes.dex'], selective_zopfli=True)


class NativeBaselineTest(unittest.TestCase):
    archive = ReuseCompressionTest.archive

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='alldoc-native-baseline-test-')
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.contents = {name: (name.encode() + bytes(range(256))) * 200 for name in reuse.NATIVE_ENTRIES}
        self.contents.update({'classes.dex': b'old fixture code' * 1000,
                              META: b'old revision', NOTICE: b'old UI notices',
                              reuse.APPLICATION_NOTICE: b'old application notices',
                              'AndroidManifest.xml': b'old manifest', 'resources.arsc': b'old resources',
                              'assets/old-only.txt': b'old asset must disappear'})
        self.old = self.archive('old', self.contents, level='9')
        self.new_contents = dict(self.contents, **{'classes.dex': b'NEW fixture code' * 2000,
                                                  META: b'NEW source revision',
                                                  NOTICE: b'NEW full UI legal notice\n' * 1000,
                                                  reuse.APPLICATION_NOTICE: b'NEW full app legal notice\n' * 1000,
                                                  'AndroidManifest.xml': b'NEW manifest',
                                                  'resources.arsc': b'NEW resources',
                                                  'assets/new-only.txt': b'NEW asset'})
        del self.new_contents['assets/old-only.txt']
        self.final = self.archive('new', self.new_contents, level='0')
        self.output = self.root / 'prepared-fixture.apk'

    def success(self, **options):
        before = reuse.sha256(self.old), reuse.sha256(self.final)
        old_raw, new_raw = reuse.compressed_payloads(self.old), reuse.compressed_payloads(self.final)
        report = reuse.prepare_native_baseline(self.old, self.final, self.output, **options)
        self.assertEqual(before, (reuse.sha256(self.old), reuse.sha256(self.final)))
        self.assertEqual([], reuse.verify_payload(self.output, self.final)['differentEntries'])
        after = reuse.compressed_payloads(self.output)
        selected = {r['entry'] for r in report.get('selectiveCompression', {}).get('entries', []) if r['selected']}
        for name in new_raw:
            if name in reuse.NATIVE_ENTRIES:
                self.assertEqual(old_raw[name], after[name], name)
            elif name not in selected:
                self.assertEqual(new_raw[name], after[name], name)
        self.assertEqual(new_raw.keys(), after.keys())
        self.assertEqual(after, report['compressedEntries'])
        self.assertEqual(set(reuse.NATIVE_ENTRIES), set(report['nativeEntries']))
        self.assertEqual('finalUnsigned', report['nonNativeAuthority'])
        self.assertTrue(report['requiresAlignmentWithoutRecompressionAndResigning'])
        self.assertEqual([], list(self.root.glob('.reuse-apk-*')))
        return report

    def test_new_manifest_resources_assets_and_metadata_authoritative_old_ignored(self):
        report = self.success()
        self.assertNotIn('selectiveCompression', report)
        with zipfile.ZipFile(self.output) as archive:
            for name, payload in self.new_contents.items():
                self.assertEqual(payload, archive.read(name), name)
            self.assertNotIn('assets/old-only.txt', archive.namelist())

    def test_selective_dex_ui_default_keeps_application_notice_stream(self):
        report = self.success(selective_zopfli=True)
        rows = report['selectiveCompression']['entries']
        self.assertEqual({'classes.dex', NOTICE}, {r['entry'] for r in rows})
        self.assertGreater(report['selectiveCompression']['savedPayloadBytes'], 0)
        self.assertEqual('finalUnsigned stream; encoder inherited, not assumed',
                         report['selectiveCompression']['defaultEncoder'])

    def test_application_notice_requires_explicit_new_mode_choice(self):
        report = self.success(selective_zopfli=True, compress_application_notices=True)
        rows = report['selectiveCompression']['entries']
        self.assertEqual({'classes.dex', NOTICE, reuse.APPLICATION_NOTICE}, {r['entry'] for r in rows})

    def test_all_four_native_hashes_and_lengths_verified_before_rewrite(self):
        for index, name in enumerate(sorted(reuse.NATIVE_ENTRIES)):
            for suffix, payload in [('same-length', b'x' + self.new_contents[name][1:]),
                                    ('different-length', self.new_contents[name] + b'x')]:
                changed = self.archive('mismatch-' + str(index) + suffix,
                                       dict(self.new_contents, **{name: payload}))
                with self.subTest(name=name, suffix=suffix), mock.patch.object(reuse, 'rewrite_streams') as rewrite:
                    with self.assertRaisesRegex(ValueError, 'Native payload'):
                        reuse.prepare_native_baseline(self.old, changed, self.output)
                    rewrite.assert_not_called()
                self.assertFalse(self.output.exists())
                self.assertEqual([], list(self.root.glob('.reuse-apk-*')))

    def test_native_inventory_and_baseline_stored_stream_rejected(self):
        name = sorted(reuse.NATIVE_ENTRIES)[0]
        missing = dict(self.contents)
        del missing[name]
        extra = dict(self.contents, **{'lib/x86_64/liballrender.so': b'extra ABI'})
        for index, contents in enumerate((missing, extra)):
            old = self.archive('inventory-' + str(index), contents)
            with self.assertRaisesRegex(ValueError, 'exactly the four'):
                reuse.prepare_native_baseline(old, self.final, self.output)
            changed = self.archive('new-inventory-' + str(index), contents)
            with self.assertRaisesRegex(ValueError, 'exactly the four'):
                reuse.prepare_native_baseline(self.old, changed, self.output)
        stored = self.archive('stored-native', self.contents, level='0')
        with self.assertRaisesRegex(ValueError, 'must be DEFLATE'):
            reuse.prepare_native_baseline(stored, self.final, self.output)
        self.assertFalse(self.output.exists())

    def test_same_payload_but_recompressed_native_cannot_publish(self):
        def bad_rewrite(source, destination, replacements):
            with zipfile.ZipFile(source) as original, zipfile.ZipFile(destination, 'w') as rewritten:
                for row in original.infolist():
                    rewritten.writestr(row, original.read(row))
        with mock.patch.object(reuse, 'rewrite_streams', side_effect=bad_rewrite):
            with self.assertRaisesRegex(ValueError, 'native stream mismatch'):
                reuse.prepare_native_baseline(self.old, self.final, self.output)
        self.assertFalse(self.output.exists())
        self.assertEqual([], list(self.root.glob('.reuse-apk-*')))

    def test_nonnative_payload_corruption_cannot_publish(self):
        rewrite = reuse.rewrite_streams
        def tamper(source, destination, replacements):
            rewrite(source, destination, replacements)
            with zipfile.ZipFile(destination) as archive:
                row = archive.getinfo('resources.arsc')
            with destination.open('r+b') as stream:
                stream.seek(row.header_offset)
                header = stream.read(30)
                n, e = reuse.struct.unpack_from('<HH', header, 26)
                stream.seek(n + e, os.SEEK_CUR)
                stream.write(b'!')
        with mock.patch.object(reuse, 'rewrite_streams', side_effect=tamper):
            with self.assertRaises(zipfile.BadZipFile):
                reuse.prepare_native_baseline(self.old, self.final, self.output)
        self.assertFalse(self.output.exists())
        self.assertEqual([], list(self.root.glob('.reuse-apk-*')))

    def test_new_mode_input_drift_prevents_publication(self):
        rewrite = reuse.rewrite_streams
        def drift(source, destination, replacements):
            rewrite(source, destination, replacements)
            st = self.final.stat()
            os.utime(self.final, ns=(st.st_atime_ns, st.st_mtime_ns + 1_000_000_000))
        with mock.patch.object(reuse, 'rewrite_streams', side_effect=drift):
            with self.assertRaisesRegex(ValueError, 'Input changed'):
                reuse.prepare_native_baseline(self.old, self.final, self.output)
        self.assertFalse(self.output.exists())

    def test_new_mode_does_not_overwrite_existing_output(self):
        self.output.write_bytes(b'keep')
        with self.assertRaises(ValueError):
            reuse.prepare_native_baseline(self.old, self.final, self.output)
        self.assertEqual(b'keep', self.output.read_bytes())

    def test_cli_mode_boundaries_reject_before_filesystem_access(self):
        base = ['reuse', '--final-unsigned', 'missing-new', '--output', 'missing-out']
        cases = [[], ['--precompressed', 'old', '--native-baseline', 'old'],
                 ['--native-baseline', 'old', '--replace-entry', 'classes.dex'],
                 ['--precompressed', 'old'],
                 ['--precompressed', 'old', '--replace-entry', 'classes.dex', '--compress-application-notices'],
                 ['--native-baseline', 'old', '--compress-application-notices']]
        for args in cases:
            with self.subTest(args=args), mock.patch.object(sys, 'argv', base + args), \
                    mock.patch('sys.stderr', new=io.StringIO()), self.assertRaises(SystemExit) as failure:
                reuse.main()
            self.assertEqual(2, failure.exception.code)


if __name__ == '__main__':
    unittest.main()
