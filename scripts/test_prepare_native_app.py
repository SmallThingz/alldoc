#!/usr/bin/env python3
"""Source preparation controls; no Android, GUI, editor or provider execution."""
import copy
import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

loader = importlib.machinery.SourceFileLoader("prepare_native_app", str(Path(__file__).with_name("prepare-native-app")))
spec = importlib.util.spec_from_loader(loader.name, loader)
p = importlib.util.module_from_spec(spec)
loader.exec_module(p)


def init(path):
    path.mkdir()
    p.git(path, "init", "-q")
    p.git(path, "config", "user.name", "Source fixture")
    p.git(path, "config", "user.email", "fixture@example.invalid")


def commit(path):
    p.git(path, "add", ".")
    p.git(path, "commit", "-qm", "fixture")
    return p.git(path, "rev-parse", "HEAD").decode().strip()


class PreparationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.core = self.root/"core"; init(self.core)
        for name, data in {"Cargo.toml": b"[workspace]\n", "a.rs": b"before\n", "dir/Cargo.toml": b"[package]\n", "dir/z": b"retain\n", "dir.more": b"sort\n"}.items():
            f = self.core/name; f.parent.mkdir(parents=True, exist_ok=True); f.write_bytes(data)
        self.pin = commit(self.core)
        self.repo = self.root/"app"; init(self.repo)
        self.config = {"schema": 1, "core": {"url": p.URL, "revision": self.pin, "tree": p.git(self.core,"rev-parse","HEAD^{tree}").decode().strip()},
                       "components": {"url": p.SDK_URL, "revision": "b"*40}, "patches": []}
        self.output = self.root/"out"

    def app_commit(self, config=None, patch=None):
        for name in [*p.FILES, p.APP/"Cargo.toml", p.APP/"Cargo.lock", Path("native/documents/build.rs")]:
            f = self.repo/name; f.parent.mkdir(parents=True, exist_ok=True); f.write_bytes(b"fixture\n")
        f = self.repo/p.CONFIG; f.write_text(json.dumps(config or self.config))
        if patch:
            f = self.repo/"third_party/patches/change.patch"; f.parent.mkdir(parents=True, exist_ok=True); f.write_bytes(patch)
        return commit(self.repo)

    def patch(self):
        file = self.core/"a.rs"; old = file.read_bytes(); file.write_bytes(b"after\n")
        patch = p.git(self.core,"diff","--full-index","HEAD")
        files = p.inventory(self.core,self.pin); files[Path("a.rs")] = ("100644",p.blob(file.read_bytes()))
        spec = {"path":"third_party/patches/change.patch","sha256":p.sha(patch),"tree":p.tree_id(files),"files":[{
            "path":"a.rs","mode":"100644","pre":{"git_blob":p.blob(old),"sha256":p.sha(old)},
            "post":{"git_blob":p.blob(file.read_bytes()),"sha256":p.sha(file.read_bytes())}}]}
        file.write_bytes(old)
        cfg = copy.deepcopy(self.config); cfg["patches"] = [spec]
        return cfg,patch

    def add_owned_pdf(self):
        self.app_commit()
        for name in (*p.OWNED_PDF_FILES, p.APP/"android/owned-pdf-consumer-rules.pro"):
            file = self.repo/name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text("tracked " + str(name) + "\n")
        unrelated = self.repo/"app/src/main/java/app/smallthingz/alldoc/StockEditor.kt"
        unrelated.write_text("not a producer input\n")
        return commit(self.repo)

    def test_default_does_not_export_stock_or_owned_producer_sources(self):
        rev = self.add_owned_pdf()
        files = p.app_inputs(self.repo, rev)
        self.assertTrue(set(p.OWNED_PDF_FILES).isdisjoint(files))
        self.assertNotIn(Path("app/src/main/java/app/smallthingz/alldoc/StockEditor.kt"), files)

    def test_owned_closure_uses_only_committed_allowlist_and_carries_notice(self):
        rev = self.add_owned_pdf()
        victim = p.OWNED_PDF_SOURCES[0]
        original = (self.repo/victim).read_bytes()
        (self.repo/victim).write_bytes(b"dirty local editor change")
        files = p.app_inputs(self.repo, rev, owned_pdf=True)
        kotlin = {path for path in files if path.suffix == ".kt"}
        self.assertEqual(kotlin, set(p.OWNED_PDF_SOURCES))
        self.output.mkdir()
        p.export(self.repo, files, self.output)
        self.assertEqual((self.output/victim).read_bytes(), original)
        self.assertFalse((self.output/victim).is_symlink())
        self.assertTrue((self.output/"app/src/main/assets/pdf-notices.txt").is_file())
        self.assertTrue((self.output/p.APP/"android/owned-pdf-consumer-rules.pro").is_file())

    def test_incomplete_owned_closure_refuses_each_missing_input(self):
        self.add_owned_pdf()
        for missing in (*p.OWNED_PDF_FILES, p.APP/"android/owned-pdf-consumer-rules.pro"):
            data = (self.repo/missing).read_bytes()
            (self.repo/missing).unlink()
            rev = commit(self.repo)
            with self.assertRaisesRegex(ValueError, "missing app input"):
                p.app_inputs(self.repo, rev, owned_pdf=True)
            self.assertFalse(self.output.exists())
            (self.repo/missing).write_bytes(data)

    def test_full_prepare_refuses_incomplete_owned_closure_before_output(self):
        rev = self.app_commit()
        with self.assertRaisesRegex(ValueError, "missing app input"):
            p.prepare(self.repo, rev, self.core, self.output, cargo="/bin/false", owned_pdf=True)
        self.assertFalse(self.output.exists())

    def add_managed_editor(self):
        self.app_commit()
        for name in p.MANAGED_EDITOR_FILES:
            file = self.repo/name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text("tracked " + str(name) + "\n")
        for name in ("OtherActivity.kt", "NativeMarkdownEditResultHost.kt", "NativeReaderHost.kt"):
            unrelated = self.repo/"app/src/main/java/app/smallthingz/alldoc/ui"/name
            unrelated.write_text("not this receiving editor\n")
        for name in ("DocumentParser.kt", "NativeDocuments.kt"):
            unrelated = self.repo/"app/src/main/java/app/smallthingz/alldoc/core"/name
            unrelated.write_text("not the Markdown-only domain\n")
        document_extension = self.repo/"app/src/main/java/app/smallthingz/alldoc/engine/DocumentDiagramSession.kt"
        document_extension.parent.mkdir(parents=True, exist_ok=True)
        document_extension.write_text("stock document session only\n")
        (document_extension.parent/"DocumentEngine.kt").write_text("stock dispatcher only\n")
        for name in ("OfficeSession.kt", "NativeSheetRaster.kt"):
            (document_extension.parent/name).write_text("stock render session only\n")
        return commit(self.repo)

    def test_managed_preview_requires_library_notices(self):
        rev = self.add_managed_editor()
        for notice in (Path("app/src/main/assets/androidsvg-notices.txt"),
                       Path("app/src/main/assets/render-notices.txt"),
                       Path("app/src/main/assets/application-notices.txt"),
                       Path("third_party/native-ui/assets/native-ui-notices.txt")):
            with self.subTest(notice=notice):
                self.assertIn(notice, p.app_inputs(self.repo, rev, managed_editor=True))
                self.assertNotIn(notice, p.app_inputs(self.repo, rev))
                file = self.repo / notice
                original = file.read_bytes()
                file.unlink()
                without_notice = commit(self.repo)
                with self.assertRaisesRegex(ValueError, "missing app input: .*" + notice.stem):
                    p.app_inputs(self.repo, without_notice, managed_editor=True)
                file.write_bytes(original)

    def test_managed_editor_projection_is_explicit_and_excludes_other_activities(self):
        rev = self.add_managed_editor()
        ordinary = p.app_inputs(self.repo, rev)
        managed = p.app_inputs(self.repo, rev, managed_editor=True)
        self.assertTrue(set(p.MANAGED_EDITOR_FILES) <= managed.keys())
        # The real managed route implements this shared contract, not the stock host.
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ui/NativeReaderRoute.kt"), managed)
        self.assertNotIn(Path("app/src/main/java/app/smallthingz/alldoc/ui/NativeReaderHost.kt"), managed)
        # Markdown preview must compile from the same domain sources without the
        # multi-format dispatcher's native importer bindings.
        for name in ("Document.kt", "DocumentReadPolicy.kt", "MarkdownDocument.kt", "MarkdownTableLayout.kt", "TexSource.kt"):
            self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/core") / name, managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/editing/MarkdownSourceCodec.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/editing/MarkdownDraftStore.kt"), managed)
        self.assertNotIn(Path("app/src/main/java/app/smallthingz/alldoc/core/DocumentParser.kt"), managed)
        self.assertNotIn(Path("app/src/main/java/app/smallthingz/alldoc/core/NativeDocuments.kt"), managed)
        for path in ("core/NativeFuzzy.kt", "sources/DocumentSnapshot.kt", "ui/IndexedLibraryInput.kt"):
            member = Path("app/src/main/java/app/smallthingz/alldoc") / path
            self.assertIn(member, managed)
            self.assertNotIn(member, ordinary)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/NativeDiagramRenderSession.kt"), managed)
        self.assertNotIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/DocumentDiagramSession.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/theme/BitmapTheme.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ui/NativeMarkdownDiagramRow.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ui/NativeReaderTextView.kt"), managed)
        # Keep canonical copy/selection and table source maps in the same source graph.
        for name in ("NativeTableProjection.kt", "NativeTableScrollGroup.kt", "NativeMarkdownText.kt", "ReaderText.kt", "NativeSelectionMath.kt"):
            self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ui") / name, managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/TextGraphemes.kt"), managed)
        for name in ("NativeControlStyle.kt", "NativeReaderTheme.kt"):
            self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ui") / name, managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/state/AppAppearance.kt"), managed)
        # Diagram label geometry calls this shared canonical word helper at runtime.
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/core/TextWords.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/DiagramFontPlan.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/NativeDiagramFontPlan.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/NativeDiagramWorkerBinding.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/fonts/DocumentFontStore.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/fonts/DocumentFontStores.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/render/DocRenderCore.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/render/RenderProcess.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/render/RenderSlot.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/render/WordReaderCommand.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/render/RetainedSlideProcess.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/render/WorkbookProcess.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/theme/TreemapStrokeContrast.kt"), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/DiagramLayoutBackend.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/DiagramRasterSelection.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/DiagramSvgPayload.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/DiagramSvgReuse.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/DiagramTypefaceResolver.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/PageSelectionContext.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/DiagramFontUsage.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/DiagramReaderPaint.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/DiagramSvgCache.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/DocumentInputCustody.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/Spreadsheet.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/WorksheetRequestTiming.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/SheetRenderAdmission.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/WorksheetPatchPixels.kt'), managed)
        self.assertIn(Path('app/src/main/java/app/smallthingz/alldoc/render/PpsWire.kt'), managed)
        self.assertNotIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/OfficeSession.kt'), managed)
        self.assertNotIn(Path('app/src/main/java/app/smallthingz/alldoc/engine/NativeSheetRaster.kt'), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/fonts/DocumentFontUsage.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/render/NativeDocumentFonts.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/render/RenderCache.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/render/SystemDiagramFontInspections.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/DiagramRenderer.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/DiagramSystemFontCatalog.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/NativeDiagramBaseline.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/NativeDiagramProcess.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/DiagramTiming.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ui/MarkdownLabelViewport.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ipc/DescriptorOutput.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ipc/DocumentApiLimits.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/core/DescriptorFlags.kt"), managed)
        # Legacy descriptor fallback shares only the lazy loader, not the importer decoder.
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/core/NativeDocumentLibrary.kt"), managed)
        for name in ("NativeReaderWidgets.kt", "NativeReaderProgress.kt", "DiagramRowLifecycleTrace.kt", "MarkdownLabelImage.kt"):
            self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ui") / name, managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/core/DocumentFormats.kt"), managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/state/DocumentState.kt"), managed)
        for name in ("ThemeSettings.kt", "DocumentColors.kt", "RasterRegion.kt", "RegionThemeContext.kt", "BackdropRegions.kt", "PdfPanel.kt", "ScanPaperMask.kt", "PaperTexture.kt"):
            self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/theme") / name, managed)
        for name in ("DiagramTextGeometry.kt", "MathSelectionStructure.kt", "PageText.kt", "PageRegion.kt", "DiagramTextDescription.kt", "DiagramRasterFit.kt"):
            self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/engine") / name, managed)
        # Actual key/grip/anchor implementations, not a precompiled stock UI fallback.
        for name in ("NativeTextSelectionKeys.kt", "ReaderSelectionGrips.kt", "DisplacedGripDrag.kt", "MathFractionGrip.kt", "MathGripObservation.kt", "NativeHorizontalAnchor.kt", "ReaderSelectionText.kt"):
            self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ui") / name, managed)
        for name in ("NativeTextSelection.kt", "NativeReaderPageSelection.kt"):
            self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ui") / name, managed)
        self.assertIn(Path("app/src/main/java/app/smallthingz/alldoc/ui/NativeHomeFormat.kt"), managed)
        self.assertNotIn(Path("app/src/main/java/app/smallthingz/alldoc/ui/NativeHomeCollections.kt"), managed)
        self.assertNotIn(Path("app/src/main/java/app/smallthingz/alldoc/engine/DocumentEngine.kt"), managed)
        self.assertFalse(set(p.MANAGED_EDITOR_SOURCES) & ordinary.keys())
        self.assertNotIn(Path("app/src/main/java/app/smallthingz/alldoc/ui/OtherActivity.kt"), managed)
        self.assertNotIn(Path("app/src/main/java/app/smallthingz/alldoc/ui/NativeMarkdownEditResultHost.kt"), managed)
        self.assertEqual(managed[p.MANAGED_EDITOR_FILES[0]],
                         ("100644", p.blob((self.repo/p.MANAGED_EDITOR_FILES[0]).read_bytes())))

    def test_managed_editor_resources_retain_stock_identity_and_shared_pin(self):
        rev = self.add_managed_editor()
        expected = {Path("app/src/main/res") / name for name in (
            "values/markdown_editor_history.xml",
            "values-night/markdown_editor_history.xml",
            "values/native_selection_attrs.xml",
            "values/markdown_edit_result.xml",
            "values/strings.xml",
            "drawable/ic_reader_back.xml",
            "drawable/ic_reader_chevron_right.xml",
            "drawable/ic_reader_close.xml",
            "drawable/ic_reader_search.xml",
            "drawable/ic_reader_undo.xml",
            "drawable/ic_reader_redo.xml",
            "drawable/ic_reader_history.xml",
            "drawable/ic_reader_description.xml",
            "drawable/ic_reader_folder_open.xml",
)}
        self.assertEqual(set(p.MANAGED_EDITOR_RESOURCES), expected)
        managed = p.app_inputs(self.repo, rev, managed_editor=True)
        ordinary = p.app_inputs(self.repo, rev)
        shared_pin = Path("third_party/native-ui/source.json")
        self.assertTrue(expected <= managed.keys())
        self.assertTrue(expected.isdisjoint(ordinary))
        self.assertIn(shared_pin, managed)
        self.assertNotIn(shared_pin, ordinary)
        # Export committed originals, never dirty resource edits or a recreated cursor.
        for path in expected | {shared_pin}:
            (self.repo/path).write_text("uncommitted replacement")
        self.output.mkdir()
        p.export(self.repo, managed, self.output)
        for path in expected | {shared_pin}:
            self.assertEqual((self.output/path).read_bytes(), p.git(self.repo, "show", f"{rev}:{path}"))
        self.assertFalse((self.output/"app/src/main/res/drawable/native_editable_cursor.xml").exists())

    def test_missing_managed_editor_peer_refuses_without_creating_output(self):
        self.add_managed_editor()
        for missing in p.MANAGED_EDITOR_FILES:
            data = (self.repo/missing).read_bytes()
            (self.repo/missing).unlink()
            rev = commit(self.repo)
            with self.subTest(missing=missing), self.assertRaisesRegex(ValueError, "missing app input"):
                p.app_inputs(self.repo, rev, managed_editor=True)
            self.assertFalse(self.output.exists())
            (self.repo/missing).write_bytes(data)

    def test_full_prepare_refuses_missing_editor_projection_before_cargo(self):
        rev = self.app_commit()
        with self.assertRaisesRegex(ValueError, "missing app input"):
            p.prepare(self.repo, rev, self.core, self.output, cargo="/bin/false", managed_editor=True)
        self.assertFalse(self.output.exists())

    def test_tree_hash_matches_git_not_file_order(self):
        self.assertEqual(p.tree_id(p.inventory(self.core,self.pin)),self.config["core"]["tree"])

    def test_view_owns_patches_and_manifests_excludes_untracked(self):
        (self.core/"dir/private").write_text("not a build input")
        files = p.inventory(self.core,self.pin); out=self.root/"view";out.mkdir()
        p.View(self.core,files,{Path("a.rs")}).emit(out,{},[])
        self.assertFalse((out/"a.rs").is_symlink())
        self.assertFalse((out/"dir/Cargo.toml").is_symlink())
        self.assertTrue((out/"dir/z").is_symlink())
        self.assertFalse((out/"dir/private").exists())
        (out/"a.rs").write_text("owned change")
        self.assertEqual((self.core/"a.rs").read_text(),"before\n")

    def test_relative_build_tools_and_imports_use_patched_view_not_cache(self):
        tool = self.core/"tools/build.py"; tool.parent.mkdir()
        tool.write_text("#!/usr/bin/env python3\nfrom helper import source\nprint(source())\n")
        tool.chmod(0o755)
        (tool.parent/"helper.py").write_text(
            'from pathlib import Path\ndef source(): return (Path(__file__).resolve().parents[1]/"a.rs").read_text().strip()\n')
        pin = commit(self.core)
        out = self.root/"view";out.mkdir()
        p.View(self.core,p.inventory(self.core,pin),{Path("a.rs")}).emit(out,{},[])
        (out/"a.rs").write_text("patched\n")
        self.assertFalse((out/"tools/build.py").is_symlink())
        self.assertFalse((out/"tools/helper.py").is_symlink())
        self.assertTrue(os.access(out/"tools/build.py",os.X_OK))
        self.assertEqual(subprocess.check_output([str(out/"tools/build.py")]).strip(),b"patched")
        self.assertEqual((self.core/"a.rs").read_text(),"before\n")

    def test_dirty_input_refused_without_output(self):
        rev=self.app_commit();(self.core/"a.rs").write_text("dirty\n")
        with self.assertRaisesRegex(ValueError,"dirty upstream"):
            p.prepare(self.repo,rev,self.core,self.output)
        self.assertFalse(self.output.exists())

    def test_wrong_revision_refused(self):
        c=copy.deepcopy(self.config);c["core"]["revision"]="a"*40;rev=self.app_commit(c)
        with self.assertRaisesRegex(ValueError,"wrong upstream revision"):
            p.prepare(self.repo,rev,self.core,self.output)

    def test_tampered_patch_refused(self):
        c,patch=self.patch();rev=self.app_commit(c,patch+b"\n")
        with self.assertRaisesRegex(ValueError,"patch checksum"):
            p.prepare(self.repo,rev,self.core,self.output)
        self.assertFalse(self.output.exists())

    def test_preimage_and_inventory_refused(self):
        c,patch=self.patch();c["patches"][0]["files"][0]["pre"]["git_blob"]="a"*40
        rev=self.app_commit(c,patch)
        with self.assertRaisesRegex(ValueError,"wrong patch preimage"):
            p.prepare(self.repo,rev,self.core,self.output)
        c["patches"][0]["files"]=[];rev=self.app_commit(c,patch)
        with self.assertRaisesRegex(ValueError,"patch inventory"):
            p.prepare(self.repo,rev,self.core,self.output)

    def test_postimage_failure_rolls_back_only_owned_output(self):
        c,patch=self.patch();c["patches"][0]["files"][0]["post"]["sha256"]="a"*64
        rev=self.app_commit(c,patch)
        with self.assertRaisesRegex(ValueError,"wrong patch postimage"):
            p.prepare(self.repo,rev,self.core,self.output)
        self.assertFalse(self.output.exists())
        self.assertEqual((self.core/"a.rs").read_bytes(),b"before\n")

    def test_existing_output_and_symlink_parent_refused(self):
        rev=self.app_commit();self.output.mkdir();sentinel=self.output/"keep";sentinel.write_text("owned elsewhere")
        with self.assertRaisesRegex(ValueError,"output already exists"):
            p.prepare(self.repo,rev,self.core,self.output)
        self.assertEqual(sentinel.read_text(),"owned elsewhere")
        link=self.root/"alias";link.symlink_to(self.root,target_is_directory=True)
        with self.assertRaisesRegex(ValueError,"symlinked output parent"):
            p.prepare(self.repo,rev,self.core,link/"new")

    def test_enclosing_cargo_config_refused(self):
        rev=self.app_commit();(self.root/".cargo").mkdir();(self.root/".cargo/config.toml").write_text("[build]\n")
        with self.assertRaisesRegex(ValueError,"enclosing Cargo"):
            p.prepare(self.repo,rev,self.core,self.output)

    def test_cargo_failure_rolls_back_after_real_patch_without_touching_cache(self):
        c,patch=self.patch();self.app_commit(c,patch)
        manifest = f'''[package]
name = "fixture"
version = "0.1.0"
[dependencies]
native-ui = {{ git = "{p.URL}", rev = "{self.pin}" }}
smallthingz-native-ui = {{ git = "{p.SDK_URL}", rev = "{'b'*40}" }}
[target.'cfg(target_os = "android")'.dependencies]
native-ui = {{ git = "{p.URL}", rev = "{self.pin}" }}
[patch.crates-io]
jni-macros = {{ git = "{p.URL}", rev = "{self.pin}" }}
'''
        (self.repo/p.APP/"Cargo.toml").write_text(manifest)
        rev=commit(self.repo)
        with self.assertRaises(subprocess.CalledProcessError):
            p.prepare(self.repo,rev,self.core,self.output,cargo="/bin/false")
        self.assertFalse(self.output.exists())
        self.assertEqual((self.core/"a.rs").read_bytes(),b"before\n")
        self.assertFalse(p.git(self.core,"diff","--name-only",self.pin,"--"))

    def test_patched_sdk_requires_its_exact_cache(self):
        c=copy.deepcopy(self.config);c["components_patches"]=[{"path":"unused"}]
        rev=self.app_commit(c)
        with self.assertRaisesRegex(ValueError,"requires --components"):
            p.prepare(self.repo,rev,self.core,self.output)
        self.assertFalse(self.output.exists())

    def test_explicit_unused_sdk_cache_refused(self):
        rev=self.app_commit()
        with self.assertRaisesRegex(ValueError,"without an SDK patch series"):
            p.prepare(self.repo,rev,self.core,self.output,components=self.core)
        self.assertFalse(self.output.exists())

    def test_sdk_lock_only_allows_two_reviewed_source_changes(self):
        c=copy.deepcopy(self.config);c["components_patches"]=[{"path":"reviewed"}]
        core=f'git+{p.URL}?rev={self.pin}#{self.pin}';sdk=f'git+{p.SDK_URL}?rev={"b"*40}#{"b"*40}'
        names=["jni-macros","native-ui","native-ui-panel-layout","native-ui-qt-sys","skia-rs-core","skia-rs-ui"]
        records=[(n,core) for n in names]+[(n,sdk) for n in ["smallthingz-native-ui","smallthingz-saf-document"]]
        before=('version=4\n'+''.join(f'[[package]]\nname="{n}"\nversion="1.0.0"\nsource="{s}"\n' for n,s in records)).encode()
        after=before.replace(f'source="{core}"\n'.encode(),b'').replace(f'source="{sdk}"\n'.encode(),b'')
        p.verify_lock(before,after,c)
        with self.assertRaisesRegex(ValueError,"more than"):
            p.verify_lock(before,after.replace(b'1.0.0',b'1.0.1'),c)
        with self.assertRaisesRegex(ValueError,"more than"):
            p.verify_lock(before,after,self.config)

    def test_one_core_lock_change_only(self):
        names=["jni-macros","native-ui","native-ui-panel-layout","native-ui-qt-sys","skia-rs-core","skia-rs-ui"]
        source=f'git+{p.URL}?rev={self.pin}#{self.pin}'
        rows=['[[package]]\nname="'+n+'"\nversion="1.0.0"\nsource="'+source+'"\n' for n in names]
        before=('version=4\n'+''.join(rows)).encode();after=before.replace(('source="'+source+'"\n').encode(),b'')
        p.verify_lock(before,after,self.config)
        with self.assertRaisesRegex(ValueError,"more than"):
            p.verify_lock(before,after.replace(b'1.0.0',b'2.0.0',1),self.config)
        with self.assertRaisesRegex(ValueError,"more than"):
            p.verify_lock(before,after+rows[0].encode(),self.config)
    def test_caption_lock_preserves_the_pinned_shaping_graph(self):
        source = f'git+{p.URL}?rev={self.pin}#{self.pin}'
        def row(name, *extra):
            return '\n'.join(['[[package]]', f'name="{name}"', 'version="1.0.0"', f'source="{source}"', *extra, ''])
        core = ['jni-macros', 'native-ui-panel-layout', 'native-ui-qt-sys', 'skia-rs-core', 'skia-rs-ui']
        caption = [row('skia-rs-text', 'dependencies=["rustybuzz","skia-rs-path"]'),
                   row('rustybuzz', 'dependencies=["ttf-parser"]'), row('ttf-parser'), row('skia-rs-path')]
        before = ('version=4\n' + row('native-ui', 'dependencies=["skia-rs-text"]')
                  + ''.join(map(row, core)) + ''.join(caption)).encode()
        after = before.replace(f'source="{source}"\n'.encode(), b'')
        p.verify_lock(before, after, self.config)
        # Do not treat the shaped-text graph as a wildcard for path crates or changed edges.
        for missing in caption:
            with self.subTest(missing=missing), self.assertRaisesRegex(ValueError, "closure"):
                p.verify_lock(before.replace(missing.encode(), b''), after, self.config)
        with self.assertRaisesRegex(ValueError, "more than"):
            p.verify_lock(before, after.replace(b'dependencies=["ttf-parser"]', b'dependencies=[]'), self.config)
        with self.assertRaisesRegex(ValueError, "unexpected upstream package"):
            p.verify_lock(before + row('unselected').encode(), after, self.config)

    def test_duplicate_package_or_mixed_revision_refused(self):
        names=["jni-macros","native-ui","native-ui-panel-layout","native-ui-qt-sys","skia-rs-core","skia-rs-ui"]
        source=f'git+{p.URL}?rev={self.pin}#{self.pin}'
        row=lambda n,v,s:f'[[package]]\nname="{n}"\nversion="{v}"\nsource="{s}"\n'
        original='version=4\n'+''.join(row(n,"1.0.0",source) for n in names)
        duplicate=(original+row("native-ui","2.0.0",source)).encode()
        with self.assertRaisesRegex(ValueError,"closure"):
            p.verify_lock(duplicate,duplicate.replace(f'source="{source}"\n'.encode(),b''),self.config)
        mixed=(original+row("unselected-core-package","1.0.0",source.replace(self.pin,"a"*40))).encode()
        with self.assertRaisesRegex(ValueError,"mixed upstream revisions"):
            p.verify_lock(mixed,mixed,self.config)



if __name__ == "__main__":
    unittest.main()
