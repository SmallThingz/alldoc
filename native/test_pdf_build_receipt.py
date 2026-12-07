"""Production receipt/ELF controls with small fixtures; no Cargo or Android build."""
import json
import struct
import tempfile
import unittest
import os
import sys
from unittest.mock import patch
from pathlib import Path

import pdf_build_receipt as receipt


def elf(machine=183, executable=True, alignment=16384):
    interpreter = b"/system/bin/linker64\0"
    data = bytearray(232 + len(interpreter))
    data[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<HH", data, 16, 3, machine)
    struct.pack_into("<Q", data, 32, 64)
    struct.pack_into("<HH", data, 54, 56, 3)
    struct.pack_into("<IIQQQQQQ", data, 64, 1, 5, 0, 0, 0, len(data), len(data), alignment)
    struct.pack_into("<IIQQQQQQ", data, 120, 3 if executable else 0, 4,
                     232, 232, 0, len(interpreter), len(interpreter), 1)
    struct.pack_into("<IIQQQQQQ", data, 176, 0x6474e551, 6, 0, 0, 0, 0, 0, 16)
    data[232:] = interpreter
    return data


class PdfBuildReceipt(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.base = Path(temporary.name)
        self.root, self.source = self.base/"root", self.base/"prepared"
        names = ["native/build_pdf.py", "native/pdf_build_receipt.py", "native/verify_elf.py",
                 "native/prepare_pdf_source.py", "native/pdf/Cargo.toml", "native/pdf/Cargo.lock",
                 "native/pdf/src/main.rs", "third_party/change.patch", "NOTICE", ".cargo/config.toml"]
        for name in names:
            p = self.root/name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text("fixture " + name)
        for name in ("Cargo.toml", "Cargo.lock", "prepared-source.json", "vendor/pdf-extract/src/lib.rs"):
            p = self.source/name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text("fixture " + name)
        for name in ("Cargo.toml", "Cargo.lock"):
            (self.source/name).write_bytes((self.root/"native/pdf"/name).read_bytes())
        (self.source/"src").symlink_to(self.root/"native/pdf/src", target_is_directory=True)
        (self.source/"vendor/pdf-extract/LICENSE-MIT-DECLARATION.txt").write_bytes((self.root/"NOTICE").read_bytes())
        config = {"schema":1,"package":"pdf-extract","version":"0.12.1","patch": "third_party/change.patch", "notice": "NOTICE",
                  "patchSha256": receipt.identity(self.root/"third_party/change.patch")["sha256"],
                  "noticeSha256": receipt.identity(self.root/"NOTICE")["sha256"], "crateSha256": "fixture",
                  "files": {"src/lib.rs": {"post": receipt.identity(self.source/"vendor/pdf-extract/src/lib.rs")["sha256"]}}}
        (self.root/"third_party/pdf-extract.json").write_text(json.dumps(config))
        other = dict(config, package="lopdf", version="0.47.0")
        (self.root/"third_party/lopdf.json").write_text(json.dumps(other))
        package = self.source/"vendor/lopdf"
        (package/"src").mkdir(parents=True)
        (package/"src/lib.rs").write_bytes((self.source/"vendor/pdf-extract/src/lib.rs").read_bytes())
        (package/"LICENSE-MIT-DECLARATION.txt").write_bytes((self.root/"NOTICE").read_bytes())
        (self.source/"prepared-source.json").write_text(json.dumps({
            "packages": {name: {
                "upstream_manifest": receipt.identity(self.root/("third_party/"+name+".json"))["sha256"],
                "patch": config["patchSha256"], "crate": "fixture",
            } for name in ("pdf-extract", "lopdf")},
            "lock": receipt.identity(self.source/"Cargo.lock")["sha256"]}))
        (self.root/".cargo/config.toml").write_text('[env]\n')
        self.before = receipt.inputs(self.root, self.source)
        self.tool = self.base/"tool"
        self.tool.write_bytes(b"tool identity fixture; never executed")
        self.tools = {"cargo": {"path": str(self.tool), **receipt.identity(self.tool), "version": "fixture"}}
        self.artifact, self.staged = self.base/"allpdf", self.base/"liballpdf.so"
        self.artifact.write_bytes(elf())
        self.staged.write_bytes(self.artifact.read_bytes())
        self.output = self.base/"receipts/arm64-v8a.json"

    def finish(self):
        receipt.finish(self.root, self.source, self.before, self.tools, self.artifact, self.staged,
                       "arm64-v8a", ["not executed by this test"], {}, self.output)

    def test_binds_exact_source_projection_tool_and_staged_elf(self):
        self.finish()
        result = json.loads(self.output.read_text())
        self.assertEqual(result["inputs"], self.before)
        self.assertEqual(result["binary"], receipt.identity(self.artifact))
        self.assertEqual(result["tools"], self.tools)
        self.assertEqual(list(self.output.parent.iterdir()), [self.output])

    def test_tool_version_keeps_dispatcher_invocation_name(self):
        dispatcher = self.base/"dispatcher"
        dispatcher.write_text('#!/bin/sh\nprintf "%s\\n" "$0"\n')
        dispatcher.chmod(0o755)
        for name in ("cargo", "rustc"):
            (self.base/name).symlink_to(dispatcher)
        observed = receipt.tools({"PATH": str(self.base)})
        for name, tool in observed.items():
            self.assertEqual(tool["version"], str(self.base/name))
            self.assertEqual(tool["resolved_path"], str(dispatcher))

    def test_changed_source_lock_patch_projection_or_config_refuses(self):
        paths = [self.root/x for x in ("native/pdf/src/main.rs", "native/pdf/Cargo.lock",
                                       "third_party/change.patch", ".cargo/config.toml")]
        paths += [self.source/("vendor/"+name+"/src/lib.rs") for name in ("pdf-extract", "lopdf")]
        for path in paths:
            with self.subTest(path=path):
                original = path.read_bytes()
                path.write_bytes(original + b"changed")
                with self.assertRaises(RuntimeError):
                    self.finish()
                self.assertFalse(self.output.exists())
                path.write_bytes(original)

    def test_added_source_and_missing_source_refuse(self):
        path = self.root/"native/pdf/src/extra.rs"
        path.write_bytes(b"extra")
        with self.assertRaisesRegex(RuntimeError, "inputs changed"):
            self.finish()
        path.unlink()
        (self.root/"native/pdf/src/main.rs").unlink()
        with self.assertRaisesRegex(RuntimeError, "inputs changed"):
            self.finish()
        self.assertFalse(self.output.exists())

    def test_changed_tool_and_staged_artifact_refuse_preserving_prior_receipt(self):
        self.finish()
        original = self.output.read_bytes()
        tool = self.tool.read_bytes()
        self.tool.write_bytes(b"changed tool")
        with self.assertRaisesRegex(RuntimeError, "tool changed"):
            self.finish()
        self.tool.write_bytes(tool)
        prior = self.staged.read_bytes()
        def corrupt_copy(source, destination):
            Path(destination).write_bytes(b"different artifact")
        with patch.object(receipt.shutil, "copy2", corrupt_copy):
            with self.assertRaisesRegex(RuntimeError, "differs"):
                self.finish()
        self.assertEqual(self.output.read_bytes(), original)
        self.assertEqual(self.staged.read_bytes(), prior)

    def test_abi_executable_and_alignment_independent_of_matching_digest(self):
        for value in (elf(machine=62), elf(executable=False), elf(alignment=4096)):
            with self.subTest(value=value[:20]):
                self.artifact.write_bytes(value)
                prior = self.staged.read_bytes()
                with self.assertRaises(RuntimeError):
                    self.finish()
                self.assertFalse(self.output.exists())
                self.assertEqual(self.staged.read_bytes(), prior)

    def test_mixed_prepared_app_lock_stamp_and_source_refuse(self):
        for name in ("Cargo.toml", "Cargo.lock", "prepared-source.json"):
            path = self.source/name
            saved = path.read_bytes()
            path.write_text('{}')
            with self.assertRaises(RuntimeError):
                receipt.inputs(self.root, self.source)
            path.write_bytes(saved)
        (self.source/"src").unlink()
        (self.source/"src").mkdir()
        with self.assertRaisesRegex(RuntimeError, "another app"):
            receipt.inputs(self.root, self.source)

    def test_target_wrapper_config_and_wrong_cwd_refuse(self):
        env = {"HOME": str(self.base)}
        with self.assertRaisesRegex(RuntimeError, "maintained repository"):
            receipt.configuration(self.root, env)
        previous = Path.cwd()
        try:
            os.chdir(self.root)
            self.assertIn(str(self.root/".cargo/config.toml"), receipt.configuration(self.root, env))
            for key in ("CARGO_BUILD_TARGET", "RUSTC_WRAPPER", "CARGO_BUILD_RUSTC"):
                with self.assertRaisesRegex(RuntimeError, "override"):
                    receipt.configuration(self.root, dict(env, **{key: "unreviewed"}))
            configurations = ['[build]\ntarget="other"']
            configurations += [f'[env]\n{key}={{value="other",force=true}}' for key in
                               ("RUSTC", "RUSTUP_HOME", "HOME", "CARGO_HOME", "PATH",
                                "LD_LIBRARY_PATH", "CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER")]
            for data in configurations:
                (self.root/".cargo/config.toml").write_text(data)
                with self.assertRaisesRegex(RuntimeError, "config"):
                    receipt.configuration(self.root, env)
        finally:
            os.chdir(previous)

    def test_cargo_artifact_is_from_current_successful_command_not_cache_guess(self):
        manifest = self.source/"Cargo.toml"
        artifact = self.base/"target/release/allpdf"
        artifact.parent.mkdir(parents=True)
        artifact.write_bytes(self.artifact.read_bytes())
        selected = {"reason": "compiler-artifact", "target": {"name": "allpdf", "kind": ["bin"], "crate_types": ["bin"]},
                    "profile": {"test": False}, "features": [], "fresh": False,
                    "manifest_path": str(manifest), "executable": str(artifact), "filenames": [str(artifact)]}
        def select(command):
            return receipt.cargo_executable(command, os.environ, manifest, target_dir=self.base/"target")
        done = {"reason": "build-finished", "success": True}
        def command(rows, code=0):
            text = "\n".join(json.dumps(row) for row in rows)
            return [sys.executable, "-c", f"print({text!r});raise SystemExit({code})"]
        self.assertEqual(select(command([selected, done])), artifact)
        wrong = dict(selected, manifest_path=str(self.root/"wrong/Cargo.toml"))
        for rows in ([done], [selected, selected, done], [wrong, done], [selected], ["bad", done]):
            with self.assertRaises(RuntimeError):
                select(command(rows))
        with self.assertRaises(receipt.subprocess.CalledProcessError):
            select(command([selected, done], 1))


    def test_lopdf_is_required_and_cannot_borrow_the_other_package_inventory(self):
        path = self.source/"vendor/lopdf/src/lib.rs"
        path.rename(path.with_name("different.rs"))
        with self.assertRaisesRegex(RuntimeError, "inventory mismatch"):
            self.finish()
        self.assertFalse(self.output.exists())
        (self.root/"third_party/lopdf.json").unlink()
        with self.assertRaises(FileNotFoundError):
            self.finish()


if __name__ == "__main__":
    unittest.main()
