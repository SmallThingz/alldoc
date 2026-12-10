"""Exercise build admission/receipts with inert compiler stubs, never a toolchain."""
import contextlib
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import test_projection_crates

ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location("alldoc_render_build", ROOT / "native/render/build.py")
BUILDER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BUILDER)


class BuildDiagnosticTests(unittest.TestCase):
    def test_normal_command_retains_original_arguments(self):
        expected = ["cargo", "rustc", "--locked", "--release", "--bin", "render",
                    "--manifest-path", "native/render/core/Cargo.toml"]
        link = {"linker": "/fixture/cc", "link_arguments": ["backend.a"]}
        tail = ["--", "-C", "linker=/fixture/cc", "-C", "link-arg=backend.a"]
        self.assertEqual(BUILDER.cargo_command(None, False, link), expected + tail)
        self.assertEqual(BUILDER.cargo_command("aarch64-linux-android", False, link),
                         expected + ["--target", "aarch64-linux-android"] + tail)
        self.assertEqual(BUILDER.cargo_command("aarch64-linux-android", True, link),
                         expected + ["--features", "raster-diagnostics", "--target", "aarch64-linux-android"] + tail)

    def test_source_identity_includes_builder_and_lockfile(self):
        fixture = test_projection_crates.CrateProjectionTests()
        self.addCleanup(fixture.doCleanups)
        fixture.setUp()
        test_projection_crates.BUILDER.prepare()
        hashes = test_projection_crates.BUILDER.source_hashes()
        for path in ("native/render/build.py", "native/render/core/Cargo.lock"):
            self.assertEqual(hashes[path], hashlib.sha256(Path(path).read_bytes()).hexdigest())

    def exercise(self, enabled, change_source=False, *, explicit_target=True):
        (ROOT / ".tmp").mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(prefix="diagnostic-builder-test-", dir=ROOT / ".tmp") as temporary:
            directory = Path(temporary)
            base = directory / "native/render"
            base.mkdir(parents=True)
            (base / "projection.json").write_text(json.dumps({"gridcraft": {"commit": "pinned"}}))
            identity = {"native/render/build.py": "builder", "native/render/core/Cargo.lock": "lock"}
            authority = Path("third_party/diagram-source-closure.json")
            (directory / authority).parent.mkdir()
            (directory / authority).write_text("{}")
            dependency = directory / "dependency.json"
            dependency.write_text("{}")
            pin = directory / "merman-pin.json"
            pin.write_text("{}")
            target = directory / ("assigned target" if explicit_target else "build/native/merman-feasibility/target")
            ambient = str(directory / "ambient build")
            expected_build_dir = str(target) if explicit_target else ambient
            calls = []

            def inert_compiler(command, **kwargs):
                calls.append(list(command))
                if command[:3] == ["cargo", "rustc", "--locked"]:
                    self.assertEqual(kwargs["env"]["CARGO_TARGET_DIR"], str(target))
                    self.assertEqual(kwargs["env"]["CARGO_BUILD_BUILD_DIR"], expected_build_dir)
                    output = target / "release/render"
                    output.parent.mkdir(parents=True)
                    output.write_bytes(b"inert renderer test fixture")
                    self.assertTrue(command[-1].startswith("link-arg=-Wl,-Map,"))
                    Path(command[-1].removeprefix("link-arg=-Wl,-Map,")).write_bytes(b"inert map\n")
                elif command[0] == "cc" and "-o" in command:
                    Path(command[command.index("-o") + 1]).write_bytes(b"inert launcher test fixture")
                else:
                    self.fail(f"Unexpected subprocess request: {command!r}")

            source_reads = [identity, {**identity, "native/render/build.py": "changed"}] if change_source else [identity, identity]
            argv = ["build.py", "--host"]
            if explicit_target:
                argv.extend(["--cargo-target-dir", target.name])
            if enabled:
                argv.append("--raster-diagnostics")
            saved = Path.cwd()
            try:
                os.chdir(directory)
                link = {key: {} for key in ("recipe", "link_inputs", "tools", "configure_inputs", "headers_before", "header_roots")}
                link.update(linker="/fixture/cc", link_arguments=["backend.a"],
                            source_authority=BUILDER.file_identity(authority),
                            dependency_build=BUILDER.file_identity(dependency))
                with patch.object(BUILDER, "ROOT", directory), patch.object(BUILDER, "prepare"), \
                     patch.object(BUILDER, "prepare_merman"), patch.object(BUILDER, "diagram_link", return_value=link), \
                     patch.object(BUILDER, "DIAGRAM_RECORDS", {}), patch.object(BUILDER, "MERMAN_SOURCE_PIN", pin), \
                     patch.object(BUILDER, "source_hashes", side_effect=source_reads), \
                     patch.object(BUILDER.subprocess, "run", side_effect=inert_compiler), \
                     patch.dict(os.environ, {"CARGO_BUILD_BUILD_DIR": ambient}), patch("sys.argv", argv), contextlib.redirect_stdout(io.StringIO()):
                    if change_source:
                        with self.assertRaisesRegex(RuntimeError, "sources changed"):
                            BUILDER.main(*BUILDER.parse_args())
                        self.assertFalse((directory / "build/native/render/receipt-host.json").exists())
                    else:
                        BUILDER.main(*BUILDER.parse_args())
                        receipt = json.loads((directory / "build/native/render/receipt-host.json").read_text())
                        self.assertEqual(receipt["diagnostic_enabled"], enabled)
                        self.assertEqual(receipt["producer"], "raster-diagnostics" if enabled else "normal")
                        self.assertEqual(receipt["requested_features"], ["raster-diagnostics"] if enabled else [])
                        self.assertEqual(receipt["cargo_argv"], calls[0])
                        self.assertEqual(receipt["build_environment"]["CARGO_BUILD_BUILD_DIR"], expected_build_dir)
                        self.assertEqual("--features" in calls[0], enabled)
                        self.assertEqual(receipt["builder_sha256"], identity["native/render/build.py"])
                        self.assertEqual(receipt["cargo_lock_sha256"], identity["native/render/core/Cargo.lock"])
                        self.assertEqual(receipt["sources_sha256"], identity)
                        self.assertEqual(receipt["binaries"]["liballrender.so"]["sha256"],
                                         hashlib.sha256(b"inert renderer test fixture").hexdigest())
            finally:
                os.chdir(saved)
            self.assertEqual(len(calls), 2)

    def test_default_build_receipt_matches_normal_invocation(self):
        self.exercise(False)

    def test_implicit_target_keeps_the_configured_intermediate_directory(self):
        self.exercise(False, explicit_target=False)

    def test_explicit_feature_receipt_matches_executed_invocation(self):
        self.exercise(True)

    def test_changed_builder_prevents_success_receipt(self):
        self.exercise(True, change_source=True)


if __name__ == "__main__":
    unittest.main()
