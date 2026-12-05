"""Controlled source-policy mutations; no Rust, Android or network inputs."""
import contextlib
import io
import runpy
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

GATE = Path(__file__).with_name("check-native-app-sources.py")
g = runpy.run_path(str(GATE))
COMP = "79845aa500d2e0a210350aa23eb3fdef0a3d62d3"
PIN = "237c1b6ffc14ee445ac218d054ab8bc3a925e6c9"
PREVIOUS = "a8285b8d5f7818c944157254ccd683475ec759e9"
WIRE_DECL = '#[path = "../../render/core/src/reader_limits.rs"] mod reader_limits;'
ENTRY = WIRE_DECL + """
mod worksheet;
mod screen;
#[cfg(target_os = "android")]
fn start() -> Result<(), core_ui::android::LaunchError> {
    core_ui::run((), update, screen::view)
}
#[cfg(target_os = "android")]
core_ui::android_activity!(start);
"""
SCREEN = """use parts::common_action::CommonAction;
pub fn view() { let _caption = CommonAction::Cancel.label(&[]); }
"""
MANIFEST = f"""
[package]
name = "candidate"
version = "0.1.0"
[lib]
crate-type = ["cdylib"]
[dependencies]
core-ui = {{package="native-ui", path="../../third_party/native-ui-rust/crates/native-ui"}}
parts = {{package="smallthingz-native-ui", git="{g['COMP_URL']}", rev="{COMP}", features=["window-palette"]}}
[patch."{g['CORE_URL']}"]
native-ui = {{path="../../third_party/native-ui-rust/crates/native-ui"}}
[patch.crates-io]
jni-macros = {{path="../../third_party/native-ui-rust/third_party/jni-macros"}}
"""


class SourcePolicy(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix=".source-policy-", dir=GATE.resolve().parents[1])
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.app = self.root / g["APP"]
        self.put("Cargo.toml", MANIFEST)
        self.put("src/lib.rs", ENTRY)
        self.put("src/screen.rs", SCREEN)
        self.put("src/worksheet.rs", "use crate::reader_limits::{MAX_PAGES, OUTPUT_PIXELS, REGION_MAX_SIDE};")
        self.leaf = self.root / g["LIMITS"]
        self.leaf.parent.mkdir(parents=True)
        self.leaf.write_text((GATE.resolve().parents[1] / g["LIMITS"]).read_text())
        self.wire_check = Mock()
        self.enterContext(patch.dict(g["source"].__globals__, check_worksheet_wire=self.wire_check))
        self.pin = PIN

        def local_git(root, *args):
            if args[0] == "ls-tree":
                return f"160000 commit {self.pin}\t{g['LINK']}"
            if args[0] == "config":
                return str(g["LINK"]) if args[-1].endswith(".path") else g["CORE_URL"]
            raise AssertionError(args)
        self.enterContext(patch.dict(g["pins"].__globals__, git=local_git))
        self.enterContext(contextlib.redirect_stdout(io.StringIO()))

    def put(self, rel, value):
        path = self.app / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(value)

    def check(self):
        return g["source"](self.root, "HEAD", self.pin)

    def test_both_gitlink_revisions_with_real_dependency_aliases(self):
        for self.pin in (PIN, PREVIOUS):
            self.assertEqual(self.check(), "candidate")
        with self.assertRaisesRegex(ValueError, "inconsistent core"):
            g["source"](self.root, "HEAD", PIN)

    def test_components_successor_and_exact_expectation(self):
        for successor in ("93fd412dfa1133f3abae1a14ac665e583b940999", "55e3bf3ae0964b550bdaeb52cd78b57d39285359"):
            with self.subTest(successor=successor):
                self.put("Cargo.toml", MANIFEST.replace(COMP, successor))
                self.assertEqual(g["source"](self.root, "HEAD", PIN, successor), "candidate")
                with self.assertRaisesRegex(ValueError, "components production"):
                    g["source"](self.root, "HEAD", PIN, COMP)

    def test_shared_reader_source_contract(self):
        reader_pin = "c5b9fe2d44b43baf2ab8617da9b8995d024e73c9"
        candidate = MANIFEST.replace(COMP, reader_pin).replace('"window-palette"', '"window-palette","alldoc-reader"')
        consumer = """use parts::alldoc::{ReaderText, ReaderActions, ReaderLayout};
impl Reader {
    fn with_node(&self, submit: impl FnOnce(&Node)) -> Node {
        let layout = ReaderLayout::new(w, h, density);
        layout.with_node(ReaderText { scope, status, body }, ReaderActions { back, paging }, palette, submit)
    }
}
"""
        dispatch = "fn view() { match route { Route::OfficeGuide(r) => { r.with_node(w,h,scale,back,palette,submit) } } }"
        root = "mod reading_scene;\n" + ENTRY + dispatch
        self.put("src/lib.rs", root)
        self.put("src/reading_scene.rs", consumer)
        self.put("Cargo.toml", candidate.replace(reader_pin, COMP))
        with self.assertRaisesRegex(ValueError, "reader-capable"):
            self.check()

        for extra in ("alldoc-pdf", "saf-document", "rust-settings-toggle"):
            self.put("Cargo.toml", candidate.replace('"alldoc-reader"', f'"alldoc-reader","{extra}"'))
            with self.assertRaisesRegex(ValueError, "adapter profile"):
                self.check()
        for pin in (reader_pin, "92ef5733eaaaa13c69f8c469cad8b56dfbec1e73",
                    "99e29f6abbd73380ed12cf83837d2df0424e85f8", "dd565e1e4b927cf0ec7577df4e72607683995698"):
            self.put("Cargo.toml", candidate.replace(reader_pin, pin))
            self.assertEqual(self.check(), "candidate")
        self.put("Cargo.toml", candidate)
        for altered in ("", "#[cfg(test)] mod tests {" + consumer + "}",
                        consumer.replace("parts::alldoc", "fixtures::alldoc"),
                        consumer.replace("layout.with_node", "unrelated.with_node"),
                        consumer.replace("fn with_node", "fn unused"),
                        consumer.replace("impl Reader {", "impl Unused {"),
                        consumer.replace("layout.with_node", "let layout = Fake::new(); layout.with_node"),
                        consumer.replace("palette, submit)", "palette, |_| () )"),
                        consumer.replace("ReaderLayout::new", "Fake::new")):
            self.put("src/reading_scene.rs", altered)
            with self.subTest(altered=altered), self.assertRaisesRegex(ValueError, "lib-rooted reading_scene"):
                self.check()
        self.put("src/reading_scene.rs", consumer)
        self.put("src/lib.rs", ENTRY + dispatch)
        with self.assertRaisesRegex(ValueError, "lib-rooted reading_scene"):
            self.check()
        self.put("src/lib.rs", root.replace("r.with_node(", "unused.with_node("))
        with self.assertRaisesRegex(ValueError, "OfficeGuide"):
            self.check()
        self.put("src/lib.rs", root)
        self.put("Cargo.toml", candidate.replace(',"alldoc-reader"', ''))
        with self.assertRaisesRegex(ValueError, "without alldoc-reader"):
            self.check()

    def test_worksheet_constant_leaf(self):
        self.assertEqual(self.check(), "candidate")
        self.wire_check.assert_called_once_with(self.root)
        modules = g["checked_modules"](self.app / "src/lib.rs", self.leaf)
        self.assertEqual(set(modules), {self.leaf, *(self.app / "src" / f for f in ("lib.rs", "screen.rs", "worksheet.rs"))})

        for decl in ("mod reader_limits;", WIRE_DECL.replace("core/src", "other/src"),
                     WIRE_DECL.replace("mod reader_limits", "pub mod reader_limits"),
                     "fn example() {" + WIRE_DECL + "}", "#[cfg(test)] " + WIRE_DECL):
            self.put("src/lib.rs", ENTRY.replace(WIRE_DECL, decl))
            with self.subTest(decl=decl), self.assertRaisesRegex(ValueError, "canonical reader_limits"):
                self.check()
        self.put("src/lib.rs", ENTRY)
        for local in ("src/reader_limits.rs", "src/reader_limits/mod.rs"):
            self.put(local, self.leaf.read_text())
            with self.assertRaisesRegex(ValueError, "shadow reader_limits"):
                self.check()
            (self.app / local).unlink()
        frozen = self.leaf.read_text()
        for change in (frozen.replace("u64", "usize"), frozen + "#[cfg(test)] mod hidden {}",
                       frozen + "pub const ROWS: u32 = 16_384;"):
            self.leaf.write_text(change)
            with self.assertRaisesRegex(ValueError, "four frozen constants"):
                self.check()
        self.leaf.unlink()
        alternate = self.leaf.with_name("alternative.rs")
        alternate.write_text(frozen)
        self.leaf.symlink_to(alternate)
        with self.assertRaisesRegex(ValueError, "redirected canonical"):
            self.check()

    def test_declarations(self):
        for old, new in [
            ("[dependencies]", "[dev-dependencies]"),
            (COMP, "0" * 40), ("smallthingz-native-ui", "conformance"),
            ('native-ui = {path=', 'unrelated = {path='),
            ('features=["window-palette"]', 'features=["material-button"]'),
            ("[dependencies]", '[dependencies]\nfake = {package="jni-sys",version="*"}'),
        ]:
            with self.subTest(change=new), self.assertRaises(ValueError):
                self.put("Cargo.toml", MANIFEST.replace(old, new))
                self.check()

    def test_no_empty_test_only_or_orphan_evidence(self):
        self.put("src/orphan.rs", SCREEN)
        for value in ("", "// " + SCREEN.replace("\n", " "), "#[cfg(test)] mod sample {" + SCREEN + "}",
                      'const S: &str = r###"' + SCREEN + '"###;', "use parts::common_action::CommonAction;"):
            self.put("src/screen.rs", value)
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "Components call"):
                self.check()
        self.put("src/lib.rs", "")
        with self.assertRaisesRegex(ValueError, "entry"):
            self.check()

    def test_pinned_producer_annotation_is_not_a_substitute_for_gitlink(self):
        self.put("Cargo.toml", MANIFEST + f"\n# SmallThingz/native-ui at {PREVIOUS}\n")
        with self.assertRaisesRegex(ValueError, "producer pin"):
            self.check()

    def test_legacy_document_bridge_is_not_an_allowed_dependency_bridge(self):
        self.put("Cargo.toml", MANIFEST.replace("[dependencies]", "[dependencies]\n"
                 'docs = {package="alldoc",path="../documents",default-features=false}'))
        self.put("../documents/Cargo.toml", '[package]\nname="alldoc"')
        self.put("../documents/build.rs", 'fn main() {}')
        conditional = '#[cfg(feature="legacy-jni")]\n#[unsafe(export_name = r"JNI_OnLoad")]\nfn entry() {}'
        self.put("../documents/src/lib.rs", conditional)
        self.check()
        self.put("../documents/src/lib.rs", conditional.split("\n", 1)[1])
        with self.assertRaisesRegex(ValueError, "document JNI"):
            self.check()

    def test_foreign_sources_outside_src_and_rust_jni(self):
        for path in ("android/src/release/java/A.JAVA", "build/F.kt", "cpp/glue.c", "src/entry.jar"):
            self.put(path, "")
            with self.subTest(path=path), self.assertRaisesRegex(ValueError, "non-Rust"):
                self.check()
            (self.app / path).unlink()
        self.put("src/screen.rs", SCREEN + 'fn Java_app_C_x() {}')
        with self.assertRaisesRegex(ValueError, "JNI marker"):
            self.check()

    def test_candidate_manifest_and_variant_inputs(self):
        # Exercise actual Gradle declaration shapes, not a second mock Gradle program.
        base = GATE.resolve().parents[1] / g["APP"]
        for rel in (g["MAIN"], "android/build.gradle", "android/settings.gradle"):
            self.put(rel, (base / rel).read_text())
        g["packaging"](self.root, "alldoc_app")
        with self.assertRaisesRegex(ValueError, "metadata mismatch"):
            g["packaging"](self.root, "different")
        manifest = (base / g["MAIN"]).read_text()
        self.put(g["MAIN"], manifest.replace("</application>", '<provider android:name=".Old"/> </application>'))
        with self.assertRaisesRegex(ValueError, "component classes"):
            g["packaging"](self.root, "alldoc_app")
        self.put(g["MAIN"], manifest)
        self.put("android/build.gradle", (base / "android/build.gradle").read_text()
                 + "\nandroid.sourceSets.main.java.srcDir('../../app/src/main/java')")
        with self.assertRaisesRegex(ValueError, "source roots"):
            g["packaging"](self.root, "alldoc_app")


if __name__ == "__main__":
    unittest.main()
