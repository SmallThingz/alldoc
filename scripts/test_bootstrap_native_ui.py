#!/usr/bin/env python3
"""Synthetic source-only regression tests; never invoke Git, JVM or native code."""
import importlib.util
import io
import hashlib
import json
import os
from pathlib import Path
import tempfile
import unittest
from contextlib import contextmanager, ExitStack
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('bootstrap', HERE/'bootstrap-native-ui.py')
b = importlib.util.module_from_spec(spec)
spec.loader.exec_module(b)


def patch_for(name, before, after, body, added=False):
    old = '0'*40 if added else b.blob_id(before)
    result = ('diff --git a/'+name+' b/'+name+'\n')
    if added:
        result += 'new file mode 100644\n'
    result += 'index '+old+'..'+b.blob_id(after)+('' if added else ' 100644')+'\n'
    result += ('--- /dev/null\n' if added else '--- a/'+name+'\n')+'+++ b/'+name+'\n'
    return result.encode()+body


class PatchTests(unittest.TestCase):
    def test_exact_modification_preserves_unchanged_tail(self):
        before=b'one\ntwo\nthree\nfour\n'
        after=b'one\nTWO\nthree\nfour\n'
        patch=b.parse_patch(patch_for('src/a.kt',before,after,b'@@ -1,3 +1,3 @@\n one\n-two\n+TWO\n three\n'))[0]
        self.assertEqual(after,b.apply_text(before,patch))
        with self.assertRaisesRegex(ValueError,'preimage'):
            b.apply_text(b'one\nother\nthree\nfour\n',patch)

    def test_added_text_file(self):
        data=b'package sample\n'
        patch=b.parse_patch(patch_for('src/new.kt',b'',data,b'@@ -0,0 +1 @@\n+package sample\n',True))[0]
        self.assertEqual(data,b.apply_text(b'',patch))

    def test_missing_final_newline(self):
        before=b'old';after=b'new'
        body=b'@@ -1 +1 @@\n-old\n\\ No newline at end of file\n+new\n\\ No newline at end of file\n'
        self.assertEqual(after,b.apply_text(before,b.parse_patch(patch_for('src/a.kt',before,after,body))[0]))

    def test_multiple_hunks_and_shifted_new_anchor(self):
        before=b'a\nb\nc\nd\ne\n';after=b'a\nB\nextra\nc\nd\nE\n'
        body=b'@@ -2 +2,2 @@\n-b\n+B\n+extra\n@@ -5 +6 @@\n-e\n+E\n'
        self.assertEqual(after,b.apply_text(before,b.parse_patch(patch_for('src/a.kt',before,after,body))[0]))

    def test_context_is_exact_not_fuzzy(self):
        before=b'a\nb\n';after=b'a\nc\n'
        body=b'@@ -1,2 +1,2 @@\n wrong\n-b\n+c\n'
        with self.assertRaisesRegex(ValueError,'context'):
            b.apply_text(before,b.parse_patch(patch_for('src/a.kt',before,after,body))[0])

    def test_wrong_postimage_oid_rejected(self):
        raw=patch_for('src/a.kt',b'a\n',b'b\n',b'@@ -1 +1 @@\n-a\n+c\n')
        with self.assertRaisesRegex(ValueError,'postimage'):
            b.apply_text(b'a\n',b.parse_patch(raw)[0])

    def test_bad_count_and_anchor_rejected(self):
        raw=patch_for('src/a.kt',b'a\n',b'b\n',b'@@ -1,2 +1 @@\n-a\n+b\n')
        with self.assertRaisesRegex(ValueError,'count'):
            b.parse_patch(raw)
        raw=patch_for('src/a.kt',b'a\n',b'b\n',b'@@ -1 +2 @@\n-a\n+b\n')
        with self.assertRaisesRegex(ValueError,'anchor'):
            b.apply_text(b'a\n',b.parse_patch(raw)[0])

    def test_document_delta_and_duplicate_path_rejected(self):
        raw=patch_for(b.EXCLUDED,b'a\n',b'b\n',b'@@ -1 +1 @@\n-a\n+b\n')
        with self.assertRaisesRegex(ValueError,'excluded'):
            b.parse_patch(raw)
        raw=patch_for('src/a.kt',b'a\n',b'b\n',b'@@ -1 +1 @@\n-a\n+b\n')
        with self.assertRaisesRegex(ValueError,'duplicate'):
            b.parse_patch(raw+raw)

    def test_binary_rename_and_mode_change_headers_rejected(self):
        for raw in (
            b'diff --git a/src/a.kt b/src/a.kt\nGIT binary patch\nliteral 1\n',
            b'diff --git a/src/a.kt b/src/b.kt\n',
            b'diff --git a/src/a.kt b/src/a.kt\nold mode 100644\nnew mode 100755\n'):
            with self.assertRaises(ValueError):
                b.parse_patch(raw)

    def test_nonregular_tree_entries_rejected(self):
        for mode,kind in (('120000','blob'),('160000','commit')):
            raw=(mode+' '+kind+' '+'a'*40+' 3\tsrc/a\0').encode()
            with self.assertRaisesRegex(ValueError,'nonregular'):
                b.parse_tree(raw)

    def test_paths_reject_escape_and_git_metadata(self):
        for name in ('../x','/x','src/../x','.git/index','src//x','src/./x','src\\x','src/\x00x'):
            with self.subTest(name=name),self.assertRaises(ValueError):
                b.safe_name(name)


class PublicUpdateTests(unittest.TestCase):
    @contextmanager
    def fixture(self):
        with tempfile.TemporaryDirectory() as temporary, ExitStack() as restore:
            root = Path(temporary)
            names = tuple(b.PUBLIC_UPDATE_NAMES)
            added = 'src/main/kotlin/smallthingz/ui/components/NativeBackPreview.kt'
            def row(data):
                return dict(mode='100644', blob=b.blob_id(data), bytes=len(data),
                            sha256=hashlib.sha256(data).hexdigest())
            entries = {'src/unchanged.kt': {k:v for k,v in row(b'unchanged\n').items() if k != 'sha256'}}
            expected, payloads, files = dict(entries), {}, []
            for index, name in enumerate(names):
                before = None if name == added else row(('old-'+str(index)+'\n').encode())
                data = ('published-'+str(index)+'\n').encode()
                after = row(data)
                if before is not None:
                    entries[name] = {k:before[k] for k in ('mode','blob','bytes')}
                expected[name] = {k:after[k] for k in ('mode','blob','bytes')}
                payloads[name] = data
                files.append(dict(path=name, file=name, before=before, after=after))
            layer = dict(schema=1, kind='immutable-public-six-file-update',
                baseCommit='a'*40, baseTree=b.projection_tree(entries), publishedCommit='b'*40,
                publishedTree=b.projection_tree(expected), overlayDisjoint=True, files=files)
            layer_path = root / b.PUBLIC_UPDATE_MANIFEST
            layer_path.parent.mkdir(parents=True)
            for name, data in payloads.items():
                target = layer_path.parent / name
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
            raw = (json.dumps(layer, sort_keys=True)+'\n').encode()
            layer_path.write_bytes(raw)
            globals_ = dict(BASE=layer['baseCommit'], BASE_TREE=layer['baseTree'],
                PUBLISHED_COMMIT=layer['publishedCommit'], PUBLISHED_TREE=layer['publishedTree'],
                PUBLIC_UPDATE_SHA=hashlib.sha256(raw).hexdigest())
            for name, value in globals_.items():
                restore.enter_context(patch.object(b, name, value))
            yield dict(pin=root/'source.json', entries=entries, expected=expected,
                payloads=payloads, layer=layer, layerPath=layer_path, added=added)

    def reseal(self, fixture):
        raw = (json.dumps(fixture['layer'], sort_keys=True)+'\n').encode()
        fixture['layerPath'].write_bytes(raw)
        b.PUBLIC_UPDATE_SHA = hashlib.sha256(raw).hexdigest()

    def test_public_update_exact_six_includes_new_file_and_keeps_other_base(self):
        with self.fixture() as f:
            actual, payloads = b.load_public_update(f['pin'], f['entries'])
            self.assertEqual(f['expected'], actual)
            self.assertEqual(f['payloads'], payloads)
            self.assertEqual(6, len(payloads))
            self.assertNotIn(f['added'], f['entries'])
            self.assertIn(f['added'], actual)
            self.assertEqual(f['entries']['src/unchanged.kt'], actual['src/unchanged.kt'])

    def test_public_update_sixth_email_preimage_is_checked(self):
        with self.fixture() as f:
            name = 'applications/email/src/main/kotlin/smallthingz/ui/email/EmailStorageChart.kt'
            self.assertEqual(name, b.PUBLIC_UPDATE_NAMES[-1])
            f['entries'][name]['blob'] = '0'*40
            with self.assertRaisesRegex(ValueError, 'preimage'):
                b.load_public_update(f['pin'], f['entries'])

    def test_public_update_rejects_wrong_base_preimage(self):
        with self.fixture() as f:
            first = f['layer']['files'][0]['path']
            f['entries'][first]['blob'] = '0'*40
            with self.assertRaisesRegex(ValueError, 'preimage'):
                b.load_public_update(f['pin'], f['entries'])

    def test_public_update_rejects_changed_or_missing_payload(self):
        for missing in (False, True):
            with self.subTest(missing=missing), self.fixture() as f:
                first = f['layerPath'].parent / f['layer']['files'][0]['file']
                if missing:
                    first.unlink()
                else:
                    first.write_bytes(b'changed\n')
                with self.assertRaises(FileNotFoundError if missing else ValueError):
                    b.load_public_update(f['pin'], f['entries'])

    def test_public_update_rejects_duplicate_or_extra_path(self):
        for duplicate in (False, True):
            with self.subTest(duplicate=duplicate), self.fixture() as f:
                files = f['layer']['files']
                if duplicate:
                    files[1] = dict(files[0])
                else:
                    files.append(dict(files[0]))
                self.reseal(f)
                with self.assertRaisesRegex(ValueError, 'exact six'):
                    b.load_public_update(f['pin'], f['entries'])

    def test_public_update_rejects_derived_public_tree_mismatch(self):
        with self.fixture() as f:
            f['layer']['publishedTree'] = 'f'*40
            b.PUBLISHED_TREE = 'f'*40
            self.reseal(f)
            with self.assertRaisesRegex(ValueError, 'published public tree'):
                b.load_public_update(f['pin'], f['entries'])


class BoundInputsTests(unittest.TestCase):
    def setUp(self):
        root = HERE.parent / 'third_party/native-ui'
        self.pin = root / 'source.json'
        self.patch = root / 'patches/alldoc-owned-code67.patch'

    def test_checkout_pair_binds_exact_current_ui_and_replaced_block(self):
        pin, patches = b.load_bound_inputs(self.pin, self.patch)
        path = 'src/androidTest/java/smallthingz/ui/components/NativeForegroundGrainIntegrationTest.kt'
        self.assertEqual('1c1f2f3b9dfaeb5842ca8695148584dbb1b44a6b', pin['base_commit'])
        self.assertEqual('0c89035943edd2177c7bbef1669957468fec11bc', pin['upstream_commit'])
        self.assertEqual(['a5ad8ea457bdedcf7c9ea6551b392c94bbbabd35'], pin['source_overlay']['actualParents'])
        self.assertEqual(b.PUBLISHED_TREE, pin['latest_shared_ui_observation']['tree'])
        self.assertIs(type(b.BUILD_INPUT_COUNT), int)
        self.assertEqual(b.BUILD_INPUT_COUNT, len(pin['files']))
        self.assertEqual('969273e56acc2ccbab307b29f3217a7d4c414965', pin['source_tree'])
        self.assertEqual('35975569c9482da048695684193076d1c69ec43ac56c1645759af3339e010bae', pin['files'][path])
        self.assertEqual('88484a3e5e65c53e693f870ac7452d5ff2d2831c', b.BASE)
        self.assertEqual('aae849eb4292b878a3728f019b0f8a4772af8c3a', b.BASE_TREE)
        patched_paths = {entry['path'] for entry in patches}
        public_path = 'applications/gallery/src/androidTest/java/smallthingz/ui/gallery/GalleryLooksScrollViewIntegrationTest.kt'
        self.assertEqual('721fec36e0d5693e1eca8496d7632d3543edf08e4592271681072d5293964d75', pin['files'][public_path])
        self.assertNotIn(public_path, patched_paths)
        public_path = 'applications/gallery/src/main/kotlin/smallthingz/ui/gallery/GalleryLooksScrollView.kt'
        self.assertEqual('13e2345b313e71da23b388aa1c8631a1ecc4d5c60056180c3a776a62901bb11c', pin['files'][public_path])
        self.assertNotIn(public_path, patched_paths)
        self.assertEqual('265897fe0e2795755859111ee83058ba1117fc857ffff95fc75fa944ebec7acf', pin['files']['applications/alldoc/src/androidTest/java/smallthingz/ui/alldoc/AllDocSelectionHandlePainterTest.kt'])
        self.assertEqual('d491e21aec0ed630882bf2b9d174591486fcf75f4c87041819a9d95680aad202', pin['files']['applications/alldoc/src/main/kotlin/smallthingz/ui/alldoc/AllDocSelectionHandlePainter.kt'])
        self.assertEqual(71, len(patches))
        labels = {
            'applications/alldoc/src/main/kotlin/smallthingz/ui/alldoc/AllDocAppearance.kt':
                ('c591a49ab9fb5ebd6e3834b399216b3fa7fee17dc13669a1c25c62176fedbce6',
                 '4e3617e0d39bce694be6f49a552349f718c91162',
                 '994ede0e3b66784d059910914a892070e91f0f48'),
            'src/main/kotlin/smallthingz/ui/components/NativeControls.kt':
                ('67496782db57fb09ac1133eaf05aec9ec55771e72c78a99895241be50c2a91b6',
                 '4df7f0663f38a875cdc60525687adfba61bf715b',
                 '6fe9ac9d22e78a6faff963f8acf63b16a35bd282'),
        }
        entries = {entry['path']: entry for entry in patches}
        for name, expected in labels.items():
            entry = entries[name]
            self.assertEqual(expected, (pin['files'][name], entry['old'], entry['new']))
        self.assertFalse(set(b.PUBLIC_UPDATE_NAMES) & patched_paths)
        self.assertEqual(6, len(b.PUBLIC_UPDATE_NAMES))
        self.assertEqual(b.PUBLIC_UPDATE_SHA, pin['bootstrap']['public_update']['sha256'])
        self.assertEqual(b.BASE, pin['bootstrap']['public_base_commit'])
        caret_inputs = {
            'src/main/kotlin/smallthingz/ui/components/LegacyNativeCursorBinding.kt':
                '9568e021b6af0eaa280398e1782d714ec18c158acfa68ae375711f578f40c188',
            'applications/alldoc/src/main/kotlin/smallthingz/ui/alldoc/AllDocApi28MarkdownCaret.kt':
                'e16bc8dcbb4314df271981aa3987906ce03a146b5bb575051fd00e47f4ac5ee2',
        }
        self.assertTrue(caret_inputs.keys() <= patched_paths)
        self.assertEqual(caret_inputs, {name: pin['files'][name] for name in caret_inputs})
        self.assertNotIn(b.EXCLUDED, {p['path'] for p in patches})
        self.assertEqual(26, len(pin['notice_sources']))
        b.attribution.validate(pin)
        self.assertEqual(23, len(b.attribution.HISTORICAL_NAMES))
        self.assertEqual(3, len(b.attribution.CURRENT_NAMES))
        replacement, = (entry for entry in patches if entry['path'] == path)
        self.assertEqual(('6779f0772f6157d03119aaf96519ab4f38ff253d',
                          '3752ca3d9d554f622d607cbda9e1dbd21c83ecae', '100644'),
                         (replacement['old'], replacement['new'], replacement['mode']))

    def test_source_projection_is_not_a_fabricated_overlay_commit(self):
        pin, patches = b.load_bound_inputs(self.pin, self.patch)
        projection = pin['source_projection']
        self.assertIsNone(projection['commit'])
        self.assertFalse(projection['commitAncestryClaim'])
        self.assertEqual(b.PROJECTION_TREE, projection['tree'])
        self.assertEqual(b.PUBLISHED_COMMIT, projection['publicCommit'])
        self.assertEqual(b.PUBLISHED_TREE, projection['publicTree'])
        self.assertEqual(b.TARGET, projection['overlayCommitProvenance'])
        self.assertEqual(b.TARGET_TREE, projection['overlayTreeProvenance'])
        self.assertEqual(b.PATCH_SHA, projection['overlayPatchSha256'])
        changed = {
            'applications/gallery/src/main/kotlin/smallthingz/ui/gallery/GalleryHealControlsStyle.kt':
                'e07e7eca7121192fdc3ef225022912845507adf384761ff29421ca07f119b879',
            'applications/gallery/src/androidTest/java/smallthingz/ui/gallery/GalleryHealControlsStyleIntegrationTest.kt':
                'f1eb469402ed0c29ef57ed39253cb501de5359f2af53e9a67a695c9af76348e3',
        }
        self.assertEqual(changed, {name: pin['files'][name] for name in changed})
        self.assertFalse(set(changed) & {p['path'] for p in patches})

    def test_projection_tree_has_no_commit_side_effect_and_distinguishes_modes(self):
        self.assertEqual('4b825dc642cb6eb9a060e54bf8d69288fbee4904', b.projection_tree({}))
        entry = {'mode': '100644', 'blob': b.blob_id(b'hello\n')}
        rows = {'a/z': entry, 'a.c': entry, 'b': entry}
        self.assertEqual(b.projection_tree(rows), b.projection_tree(dict(reversed(list(rows.items())))))
        self.assertNotEqual(b.projection_tree(rows), b.projection_tree({**rows, 'b': {**entry, 'mode': '100755'}}))
        with self.assertRaisesRegex(ValueError, 'collision'):
            b.projection_tree({'a': entry, 'a/z': entry})

    def test_native_dark_diagnostic_preserves_its_reviewed_input_history(self):
        pin, patches = b.load_bound_inputs(self.pin, self.patch)
        expected = {
            'src/androidTest/AndroidManifest.xml':
                '77eba24f8ff5fafbfe8f0e4784e1800f6711230ccd700da7d81ae180fddc8506',
            'src/androidTest/java/smallthingz/ui/components/NativeButtonWindowRecipeIntegrationTest.kt':
                '3e3ece52f2ca7bc8842f8a64cf67af5850fc951f1515e0a1154e22869b9594d7',
        }
        diagnostic = pin['source_overlay']['uiqaButtonNativeDark']
        self.assertEqual(expected, {
            path: record['postimageSha256'] for path, record in diagnostic['files'].items()
        })
        manifest, = (entry for entry in patches if entry['path'] == 'src/androidTest/AndroidManifest.xml')
        self.assertEqual('54d02761391b8c751ebb2f86fe040857cd352847', manifest['new'])
        self.assertEqual(expected[manifest['path']], pin['files'][manifest['path']])
        self.assertEqual('local-public-source-update-patch', pin['bootstrap']['mode'])
        self.assertEqual(b.PATCH_SHA, pin['bootstrap']['patch_sha256'])
        self.assertFalse(diagnostic['originalNativeLight']['junitPass'])

    def test_recording_join_replaces_only_the_pinned_diagnostic_source(self):
        pin, patches = b.load_bound_inputs(self.pin, self.patch)
        overlay = pin['source_overlay']
        join = overlay['uiqaButtonRecordingJoin']
        name = 'src/androidTest/java/smallthingz/ui/components/NativeButtonWindowRecipeIntegrationTest.kt'
        entry, = (patch for patch in patches if patch['path'] == name)
        self.assertEqual(name, join['path'])
        self.assertEqual(pin['base_commit'], join['commit'])
        self.assertEqual(overlay['actualParents'], [join['parent']])
        self.assertEqual('336a0181f487569dcb5aa825cc3c8d8b16727718', entry['new'])
        self.assertEqual('1bc8080b5085acfd751a785260bb4e3f0f2d72f258101c11d91dd4fc6b78fe0b',
                         pin['files'][name])
        self.assertEqual(pin['files'][name], join['postimageSha256'])
        self.assertEqual(overlay['uiqaButtonNativeDark']['files'][name]['postimageSha256'],
                         join['preimageSha256'])
        self.assertFalse(join['originalDarkFailure']['junitPass'])
        self.assertFalse(join['originalLightFailure']['junitPass'])

    def test_equivalent_but_unreviewed_manifest_bytes_are_rejected_first(self):
        with tempfile.TemporaryDirectory(prefix='ui-bootstrap-pin-test-', dir='/dev/shm') as directory:
            altered = Path(directory) / 'source.json'
            altered.write_bytes(self.pin.read_bytes() + b'\n')
            with self.assertRaisesRegex(ValueError, 'input SHA mismatch: .*source.json'):
                b.load_bound_inputs(altered, Path(directory) / 'must-not-be-opened')

    def test_unreviewed_delta_is_rejected_with_current_manifest(self):
        with tempfile.TemporaryDirectory(prefix='ui-bootstrap-patch-test-', dir='/dev/shm') as directory:
            altered = Path(directory) / 'code.patch'
            altered.write_bytes(self.patch.read_bytes() + b'\n')
            with self.assertRaisesRegex(ValueError, 'input SHA mismatch: .*code.patch'):
                b.load_bound_inputs(self.pin, altered)


class FileTests(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory(prefix='ui-bootstrap-test-',dir='/dev/shm')
        self.root=Path(self.temp.name)
        self.addCleanup(self.temp.cleanup)

    def fixture(self):
        values={'build.gradle':b'build\n','gradle.properties':b'properties\n',
                'src/a.kt':b'class A\n','LICENSE.txt':b'license\n',b.EXCLUDED:b'public doc\n'}
        expected={}
        for name,value in values.items():
            path=self.root/name;path.parent.mkdir(parents=True,exist_ok=True);path.write_bytes(value)
            os.chmod(path,0o644)
            expected[name]=dict(mode='100644',blob=b.blob_id(value))
        pin=dict(files={name:hashlib.sha256(values[name]).hexdigest() for name in b.build_membership(values)},
                 notice_sources={'LICENSE.txt':hashlib.sha256(values['LICENSE.txt']).hexdigest()})
        old=b.EXCLUDED_BASE_SHA;b.EXCLUDED_BASE_SHA=hashlib.sha256(values[b.EXCLUDED]).hexdigest()
        self.addCleanup(setattr,b,'EXCLUDED_BASE_SHA',old)
        return pin,expected

    def test_application_sources_and_moved_generator_are_exact_inputs(self):
        names={'build.gradle', 'gradle.properties', 'src/main/kotlin/Common.kt',
               'applications/alldoc/src/main/kotlin/smallthingz/ui/alldoc/Own.kt',
               'applications/alldoc/src/androidTest/java/smallthingz/ui/alldoc/OwnTest.kt',
               'applications/reverb/scripts/generate_reverb_brand_plate.py', 'README.md'}
        self.assertEqual(names-{'README.md'}, b.build_membership(names))
        self.assertEqual('applications/reverb/scripts/generate_reverb_brand_plate.py', b.GENERATOR)

    def test_moved_application_source_cannot_escape_exact_pin(self):
        pin,expected=self.fixture()
        name='applications/alldoc/src/main/kotlin/smallthingz/ui/alldoc/Own.kt'
        path=self.root/name;path.parent.mkdir(parents=True);path.write_bytes(b'class Own\n')
        expected[name]=dict(mode='100644',blob=b.blob_id(path.read_bytes()))
        with self.assertRaisesRegex(ValueError,'build membership'):
            b.verify(self.root,pin,expected)
        pin['files'][name]=hashlib.sha256(path.read_bytes()).hexdigest()
        self.assertEqual(4,b.verify(self.root,pin,expected)['buildInputs'])
        path.write_bytes(b'class Changed\n')
        with self.assertRaisesRegex(ValueError,'source blob/mode'):
            b.verify(self.root,pin,expected)

    def test_exact_membership_and_separate_attribution(self):
        pin,expected=self.fixture()
        self.assertEqual(dict(buildInputs=3,attributionInputs=1,distinctPinnedInputs=4,allSourceFiles=5),
                         b.verify(self.root,pin,expected))

    def test_extra_build_source_cannot_hide_behind_hashes(self):
        pin,expected=self.fixture()
        (self.root/'src/extra.kt').write_bytes(b'extra')
        expected['src/extra.kt']=dict(mode='100644',blob=b.blob_id(b'extra'))
        with self.assertRaisesRegex(ValueError,'build membership'):
            b.verify(self.root,pin,expected)

    def test_missing_build_input_rejected(self):
        pin,expected=self.fixture()
        (self.root/'src/a.kt').unlink()
        with self.assertRaisesRegex(ValueError,'membership'):
            b.verify(self.root,pin,expected)

    def test_attribution_hash_is_not_covered_by_build_hashes(self):
        pin,expected=self.fixture()
        pin['notice_sources']['LICENSE.txt']='0'*64
        with self.assertRaisesRegex(ValueError,'notice_sources SHA'):
            b.verify(self.root,pin,expected)

    def test_bad_build_hash_and_mode_rejected(self):
        pin,expected=self.fixture()
        pin['files']['src/a.kt']='0'*64
        with self.assertRaisesRegex(ValueError,'files SHA'):
            b.verify(self.root,pin,expected)
        pin,expected=self.fixture()
        os.chmod(self.root/'src/a.kt',0o755)
        with self.assertRaisesRegex(ValueError,'mode'):
            b.verify(self.root,pin,expected)

    def test_omitted_doc_must_keep_public_base_bytes(self):
        pin,expected=self.fixture()
        (self.root/b.EXCLUDED).write_bytes(b'wrong doc\n')
        expected[b.EXCLUDED]['blob']=b.blob_id(b'wrong doc\n')
        with self.assertRaisesRegex(ValueError,'documentation'):
            b.verify(self.root,pin,expected)

    def test_linked_files_and_directories_rejected(self):
        path=self.root/'a';path.write_bytes(b'a')
        os.link(path,self.root/'hard')
        with self.assertRaisesRegex(ValueError,'single-link'):
            b.digest_file(path)
        (self.root/'linked').symlink_to('/dev/shm',target_is_directory=True)
        with self.assertRaisesRegex(ValueError,'linked directory'):
            b.list_files(self.root)

    def test_existing_destination_is_preserved(self):
        path=self.root/'exists';path.mkdir()
        keep=path/'keep';keep.write_bytes(b'keep')
        with self.assertRaisesRegex(ValueError,'exists'):
            b.Destination(path,guard=lambda reserve=0:None)
        self.assertEqual(b'keep',keep.read_bytes())

    def test_allocation_cap_rejects_before_file_creation(self):
        dest=b.Destination(self.root/'bounded',cap=4096,guard=lambda reserve=0:None)
        with self.assertRaisesRegex(ValueError,'allocation cap'):
            dest.write('too-big', [b'x'*8192],8192,'100644')
        self.assertFalse((dest.root/'too-big').exists())

    def test_partial_write_has_no_verified_receipt(self):
        dest=b.Destination(self.root/'partial',guard=lambda reserve=0:None)
        failure=OSError('injected ENOSPC')
        def chunks():
            yield b'a'
            raise failure
        with self.assertRaises(OSError) as caught:
            dest.write('a',chunks(),2,'100644')
        self.assertIs(failure,caught.exception)
        self.assertEqual(b'a',(dest.root/'a').read_bytes())
        self.assertFalse((dest.root/b.RECEIPT).exists())

    def test_capacity_checks_actual_shm_request_without_root_floor(self):
        old=b.free
        old_usage=b.resource.getrusage
        try:
            # Peak RSS (including inherited history) must never gate source admission.
            def rss_must_not_be_read(who):
                raise AssertionError('RSS observation used as admission')
            b.resource.getrusage=rss_must_not_be_read
            paths=[]
            def available(path):
                paths.append(path)
                return 4096 if path == '/dev/shm' else 0
            b.free=available
            b.space_guard(4096)
            self.assertEqual(['/dev/shm'], paths)
            with self.assertRaisesRegex(ValueError,'SHM allocation unavailable'):
                b.space_guard(4097)
            with self.assertRaisesRegex(ValueError,'invalid SHM reservation'):
                b.space_guard(-1)
        finally:
            b.free=old
            b.resource.getrusage=old_usage


class ProducerTests(unittest.TestCase):
    def test_failed_consumer_settles_the_same_producer_and_preserves_first_error(self):
        events=[]
        class Fake:
            def __init__(self):
                self.stdin=io.BytesIO();self.stdout=io.BytesIO();self.returncode=None
            def poll(self):return self.returncode
            def terminate(self):events.append('terminate');self.returncode=-15
            def wait(self):events.append('wait');self.returncode=-15;return -15
        fake=Fake();old=b.subprocess.Popen;b.subprocess.Popen=lambda *args,**kwargs:fake
        try:
            failure=OSError('write failed')
            with self.assertRaises(OSError) as caught:
                with b.Objects('/unused'):
                    raise failure
            self.assertIs(failure,caught.exception)
            self.assertEqual(['terminate','wait'],events)
            self.assertTrue(fake.stdin.closed and fake.stdout.closed)
        finally:
            b.subprocess.Popen=old


if __name__=='__main__':
    suite=unittest.defaultTestLoader.loadTestsFromModule(__import__(__name__))
    result=unittest.TextTestRunner(verbosity=2).run(suite)
    summary=dict(testsRun=result.testsRun,failures=len(result.failures),errors=len(result.errors),
                 successful=result.wasSuccessful(),gitOrNativeProducerUsed=False,
                 maxRssBytes=b.resource.getrusage(b.resource.RUSAGE_SELF).ru_maxrss*1024)
    print(json.dumps(summary,sort_keys=True))
    raise SystemExit(0 if result.wasSuccessful() else 1)
