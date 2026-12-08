#!/usr/bin/env python3
"""Synthetic, process-free checks for mixed Git/crate source projections."""
import contextlib
import copy
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location("crate_projection_builder", ROOT / "native/render/build.py")
BUILDER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BUILDER)
REAL_RUN = subprocess.run


class CrateProjectionTests(unittest.TestCase):
    def setUp(self):
        self.stack = contextlib.ExitStack()
        self.addCleanup(self.stack.close)
        (ROOT / ".tmp").mkdir(exist_ok=True)
        self.root = Path(self.stack.enter_context(tempfile.TemporaryDirectory(
            prefix="projection-crates-test-", dir=ROOT / ".tmp")))
        previous = Path.cwd()
        os.chdir(self.root)
        self.stack.callback(os.chdir, previous)
        self.stack.enter_context(patch.object(BUILDER, "ROOT", self.root))
        self.stack.enter_context(patch.object(BUILDER, "BASE", Path("native/render")))
        self.cache = self.root / "owned-cargo"
        self.stack.enter_context(patch.dict(os.environ, {"CARGO_HOME": str(self.cache)}))
        self.stack.enter_context(patch.object(BUILDER.subprocess, "check_output", side_effect=self.git))
        self.stack.enter_context(patch.object(BUILDER.subprocess, "run", side_effect=self.process))
        self.commands = []
        self.failure = None
        self.after_compile = None
        self.base = self.root / "native/render"
        self.vendor = self.base / "vendor"
        self.stamp = self.root / "build/native/render/projection-stamp.json"
        self.crate = {
            "kind": "crate", "package": "sample_crate", "version": "0.3.0",
            "registry": "synthetic-registry", "sha256": "0" * 64,
            "files": ["Cargo.toml", "src/lib.rs", "LICENSE", "src/added.rs"],
            "added": ["src/added.rs"], "patched": ["src/lib.rs"],
        }
        self.original = {
            "Cargo.toml": b"[package]\nname='sample_crate'\nversion='0.3.0'\n",
            "src/lib.rs": b"crate source\n", "LICENSE": b"fixture license\n",
        }
        self.archive = self.cache / "registry/cache/synthetic-registry/sample_crate-0.3.0.crate"
        self.install_archive(self.entries())
        self.manifest = {
            "git-source": {"commit": "pinned-commit", "files": ["src/lib.rs", "src/added.rs"],
                           "added": ["src/added.rs"], "patched": ["src/lib.rs"]},
            "crate-source": self.crate,
        }
        for name, data in {
            "native/render/build.py": b"synthetic builder v1\n",
            "native/render/core/Cargo.toml": b"synthetic manifest\n",
            "native/render/core/Cargo.lock": b"synthetic lock\n",
            "native/render/core/src/lib.rs": b"synthetic renderer\n",
            "native/render/office-fonts/fixture.txt": b"synthetic font metadata\n",
            "native/runner/allrun.c": b"synthetic launcher\n",
            "upstream/git-source/src/lib.rs": b"git source\n",
            "native/render/patches/git-source.patch": b"patch-v1",
            "native/render/patches/crate-source.patch": b"patch-v1",
        }.items():
            self.write(name, data)
        for name in ("craft-libs", "craft-i18n"):
            self.manifest[name] = {"commit": "pinned-commit", "files": ["src/lib.rs"],
                                   "added": [], "patched": []}
            self.write(f"upstream/{name}/src/lib.rs", name.encode())
        corpus = b"synthetic named-entity corpus"
        table = b"synthetic generated table"
        source = {"package": "fixture_atoms", "version": "1.0", "registry": self.crate["registry"]}
        self.corpus_archive = self.archive.with_name("fixture_atoms-1.0.crate")
        with tarfile.open(self.corpus_archive, "w:gz") as archive:
            entry = tarfile.TarInfo("fixture_atoms-1.0/entities.rs")
            entry.size = len(corpus)
            archive.addfile(entry, io.BytesIO(corpus))
        source["sha256"] = BUILDER.digest(self.corpus_archive)
        self.entities = {
            "source": source, "member": "entities.rs", "memberSha256": hashlib.sha256(corpus).hexdigest(),
            "output": "src/named_tables.rs", "outputSha256": hashlib.sha256(table).hexdigest(),
        }
        self.manifest["html5ever"] = dict(self.crate, files=[*self.crate["files"], "src/named_tables.rs"],
                                        added=["src/added.rs", "src/named_tables.rs"], namedEntities=self.entities)
        self.write("native/render/patches/html5ever.patch", b"patch-v1")
        self.write("native/render/patches/generate-html-named-entities.py",
                   b"from pathlib import Path\nimport sys\n"
                   b"assert Path(sys.argv[1]).read_bytes() == b'synthetic named-entity corpus'\n"
                   b"Path(sys.argv[2]).write_bytes(b'synthetic generated table')\n")
        self.write(".cargo/config.toml", b"# synthetic config\n")
        self.write_manifest()
        self.stack.enter_context(patch.object(BUILDER, "diagram_source_hashes", return_value={}))
        authority = self.write("third_party/diagram-source-closure.json", b"{}")
        dependency = self.write("dependency.json", b"{}")
        pin = self.write("merman-pin.json", b"{}")
        self.link = {name: {} for name in ("recipe", "link_inputs", "tools", "configure_inputs", "headers_before")}
        self.link.update(linker="/fixture/cc", link_arguments=["backend.a"], header_roots={},
                         source_authority=BUILDER.file_identity(authority.relative_to(self.root)),
                         dependency_build=BUILDER.file_identity(dependency))
        self.stack.enter_context(patch.object(BUILDER, "DIAGRAM_RECORDS", {}))
        self.stack.enter_context(patch.object(BUILDER, "MERMAN_SOURCE_PIN", pin))

    def write(self, name, data):
        target = self.root / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        return target

    def write_manifest(self):
        self.write("native/render/projection.json", json.dumps(self.manifest).encode())

    def entries(self):
        return [("sample_crate-0.3.0/" + name, data, tarfile.REGTYPE)
                for name, data in self.original.items()]

    def install_archive(self, entries):
        buffer = io.BytesIO()
        with tarfile.open(fileobj=buffer, mode="w:gz", format=tarfile.GNU_FORMAT) as archive:
            for name, data, kind in entries:
                entry = tarfile.TarInfo(name)
                entry.type = kind
                entry.mode = 0o644
                entry.mtime = 0
                entry.size = len(data) if kind == tarfile.REGTYPE else 0
                if kind in (tarfile.SYMTYPE, tarfile.LNKTYPE):
                    entry.linkname = "sample_crate-0.3.0/src/lib.rs"
                archive.addfile(entry, io.BytesIO(data) if entry.size else None)
        data = buffer.getvalue()
        self.archive.parent.mkdir(parents=True, exist_ok=True)
        self.archive.write_bytes(data)
        self.crate["sha256"] = hashlib.sha256(data).hexdigest()

    def git(self, command, **kwargs):
        self.assertEqual(kwargs, {"text": True})
        self.assertEqual(command[:2], ["git", "-C"])
        self.assertIn(command[2], [f"upstream/{name}" for name in ("git-source", "craft-libs", "craft-i18n")])
        if command[3:] == ["rev-parse", "HEAD"]:
            return "pinned-commit\n"
        if command[3:] == ["status", "--porcelain"]:
            return ""
        self.fail(f"Unexpected Git request: {command}")

    def process(self, command, **kwargs):
        self.commands.append(list(command))
        if command[0] == "patch":
            self.assertEqual(command[:5], ["patch", "--batch", "--forward", "-p1", "-d"])
            self.assertEqual(command[6], "-i")
            self.assertEqual(len(command), 8)
            self.assertEqual(kwargs, {"check": True, "stdout": subprocess.DEVNULL})
            stage = Path(command[5]).resolve()
            self.assertTrue(stage.is_relative_to(self.root / "build/native/render"))
            patch_path = (stage / command[7]).resolve()
            self.assertEqual(patch_path.parent, self.base / "patches")
            name = patch_path.stem
            self.assertIn(name, ("git-source", "crate-source", "html5ever"))
            target = stage / name
            self.assertEqual((target / "src/lib.rs").read_bytes(),
                             b"git source\n" if name == "git-source" else b"crate source\n")
            self.assertFalse((target / "src/added.rs").exists())
            marker = patch_path.read_bytes()
            (target / "src/lib.rs").write_bytes(name.encode() + b":" + marker)
            (target / "src/added.rs").write_bytes(b"synthetic added member\n")
            if name == "crate-source" and self.failure == "patch":
                raise subprocess.CalledProcessError(1, command)
            if name == "crate-source" and self.failure == "inventory":
                (target / "unexpected.txt").write_bytes(b"unexpected")
        elif command[0] == sys.executable:
            self.assertEqual(command[1], Path("native/render/patches/generate-html-named-entities.py"))
            return REAL_RUN(command, **kwargs)
        elif command[0] == "cargo":
            self.assertEqual(command, BUILDER.cargo_command(None, "--features" in command, self.link) +
                             ["-C", f"link-arg=-Wl,-Map,{self.root}/build/native/render/.link-host.map"])
            self.assertTrue(kwargs["check"])
            self.assertEqual(kwargs["env"]["CARGO_HOME"], str(self.cache))
            self.assertEqual(kwargs["env"]["CARGO_TARGET_DIR"], str(self.root / "build/native/render/target"))
            self.write("build/native/render/target/release/render", b"inert renderer output")
            Path(command[-1].removeprefix("link-arg=-Wl,-Map,")).write_bytes(b"inert map\n")
        elif command[0] == "cc":
            self.assertEqual(kwargs, {"check": True})
            self.assertEqual(command[-3:], ["native/runner/allrun.c", "-o", str(self.root / "build/native/render/host/liballrun.so")])
            self.write(command[-1], b"inert launcher output")
            if self.after_compile:
                self.after_compile()
        else:
            self.fail(f"Unexpected process request: {command}")
        return subprocess.CompletedProcess(command, 0)

    def published(self):
        files = {str(p.relative_to(self.vendor)): p.read_bytes()
                 for p in self.vendor.rglob("*") if p.is_file()}
        return files, self.stamp.read_bytes() if self.stamp.exists() else None

    def assert_no_staging_left(self):
        self.assertEqual(list((self.root / "build/native/render").glob("projection-*")),
                         [self.stamp] if self.stamp.exists() else [])

    def test_default_git_kind_and_mixed_typed_pins(self):
        self.assertEqual(BUILDER.component_kind({"commit": "pin"}), "git")
        self.assertEqual(BUILDER.component_kind({"kind": "git"}), "git")
        self.assertEqual(BUILDER.component_kind(self.crate), "crate")
        with self.assertRaises(RuntimeError):
            BUILDER.component_kind({"kind": "unknown"})
        expected = {"git-source": "pinned-commit", "crate-source": {
            "kind": "crate", "package": "sample_crate", "version": "0.3.0",
            "archive_sha256": self.crate["sha256"],
        }}
        expected.update({name: "pinned-commit" for name in ("craft-libs", "craft-i18n")})
        expected["html5ever"] = {**expected["crate-source"], "namedEntities": self.entities}
        self.assertEqual(BUILDER.projection_pins(), expected)
        self.manifest = {"legacy": {"commit": "commit-only-fixture"}}
        self.write_manifest()
        self.assertEqual(BUILDER.projection_pins(), {"legacy": "commit-only-fixture"})

    def test_read_crate_returns_exact_members_without_extraction(self):
        before = self.archive.read_bytes()
        files_before = {p.relative_to(self.root) for p in self.root.rglob("*") if p.is_file()}
        path, checksum, members = BUILDER.read_crate(self.crate)
        self.assertEqual((path, checksum), (self.archive, hashlib.sha256(before).hexdigest()))
        self.assertEqual(members, self.original)
        self.assertNotIn("src/added.rs", members)
        self.assertEqual(self.archive.read_bytes(), before)
        self.assertEqual({p.relative_to(self.root) for p in self.root.rglob("*") if p.is_file()}, files_before)
        self.assertEqual(self.commands, [])

    def test_empty_cargo_home_uses_owned_home_cache(self):
        home = self.root / "owned-home"
        target = home / ".cargo/registry/cache/synthetic-registry/sample_crate-0.3.0.crate"
        target.parent.mkdir(parents=True)
        target.write_bytes(self.archive.read_bytes())
        with patch.dict(os.environ, {"CARGO_HOME": ""}), patch.object(Path, "home", return_value=home):
            path, _, members = BUILDER.read_crate(self.crate)
        self.assertEqual(path, target)
        self.assertEqual(members, self.original)

    def test_digest_and_cache_file_admission(self):
        original = self.archive.read_bytes()
        for digest in ("", "F" * 64, "0" * 63, "g" * 64, "0" * 64):
            with self.subTest(digest=digest):
                component = dict(self.crate, sha256=digest)
                with self.assertRaises(RuntimeError):
                    BUILDER.read_crate(component)
        self.archive.write_bytes(b"not even a gzip archive")
        with self.assertRaisesRegex(RuntimeError, "checksum"):
            BUILDER.read_crate(self.crate)
        self.archive.unlink()
        with self.assertRaises(FileNotFoundError):
            BUILDER.read_crate(self.crate)
        target = self.write("owned-cargo/real-archive", original)
        self.archive.symlink_to(target)
        with self.assertRaisesRegex(RuntimeError, "regular file"):
            BUILDER.read_crate(self.crate)
        self.assertEqual(target.read_bytes(), original)
        self.assertEqual(self.commands, [])

    def test_cache_identity_cannot_escape_owned_cache(self):
        for key in ("package", "version", "registry"):
            for value in ("", ".", "..", "../escape", "/absolute", "nested/name", "bad\\name"):
                with self.subTest(key=key, value=value):
                    with self.assertRaisesRegex(RuntimeError, "cache identity"):
                        BUILDER.read_crate(dict(self.crate, **{key: value}))

    def test_exact_member_inventory_and_duplicate_rejection(self):
        valid = self.entries()
        cases = {
            "missing": valid[:-1], "extra": valid + [("sample_crate-0.3.0/extra", b"x", tarfile.REGTYPE)],
            "duplicate": valid + [valid[0]],
            "added-in-archive": valid + [("sample_crate-0.3.0/src/added.rs", b"x", tarfile.REGTYPE)],
            "wrong-package": [("another-0.3.0/" + name, data, tarfile.REGTYPE)
                              for name, data in self.original.items()],
        }
        for name, entries in cases.items():
            with self.subTest(name=name):
                self.install_archive(entries)
                before = self.archive.read_bytes()
                with self.assertRaises(RuntimeError):
                    BUILDER.read_crate(self.crate)
                self.assertEqual(self.archive.read_bytes(), before)
        self.assertEqual(self.commands, [])

    def test_noncanonical_paths_and_nonregular_members_are_rejected(self):
        for name in ("", ".", "..", "../escape", "/absolute", "src/../escape", "src//lib.rs", "src/./lib.rs", "src\\lib.rs"):
            with self.subTest(name=name):
                self.install_archive(self.entries() + [("sample_crate-0.3.0/" + name, b"x", tarfile.REGTYPE)])
                with self.assertRaises(RuntimeError):
                    BUILDER.read_crate(self.crate)
        for kind in (tarfile.DIRTYPE, tarfile.SYMTYPE, tarfile.LNKTYPE, tarfile.FIFOTYPE, tarfile.GNUTYPE_SPARSE):
            with self.subTest(kind=kind):
                self.install_archive(self.entries() + [("sample_crate-0.3.0/extra", b"", kind)])
                with self.assertRaises(RuntimeError):
                    BUILDER.read_crate(self.crate)
        self.assertEqual(self.commands, [])
        self.assertFalse((self.root / "escape").exists())

    def test_manifest_inventory_invariants(self):
        cases = []
        for key, value in (("files", self.crate["files"] + ["LICENSE"]),
                           ("added", ["src/added.rs", "src/added.rs"]),
                           ("added", ["not-in-files"]), ("patched", ["not-in-files"]),
                           ("files", self.crate["files"] + ["../escape"])):
            component = copy.deepcopy(self.crate)
            component[key] = value
            cases.append(component)
        for component in cases:
            with self.subTest(component=component):
                with self.assertRaises(RuntimeError):
                    BUILDER.read_crate(component)

    def test_mixed_projection_publishes_exact_inventory_and_provenance(self):
        before = self.archive.read_bytes()
        BUILDER.prepare()
        files, _ = self.published()
        self.assertEqual(set(files), {
            "git-source/src/lib.rs", "git-source/src/added.rs", "crate-source/Cargo.toml",
            "crate-source/src/lib.rs", "crate-source/src/added.rs", "crate-source/LICENSE", "office-fonts/fixture.txt",
            "craft-libs/src/lib.rs", "craft-i18n/src/lib.rs", "html5ever/src/named_tables.rs",
            "html5ever/Cargo.toml", "html5ever/src/lib.rs", "html5ever/src/added.rs", "html5ever/LICENSE",
        })
        self.assertEqual(files["crate-source/src/lib.rs"], b"crate-source:patch-v1")
        self.assertEqual(files["git-source/src/lib.rs"], b"git-source:patch-v1")
        self.assertEqual(files["crate-source/Cargo.toml"], self.original["Cargo.toml"])
        self.assertEqual(files["crate-source/src/added.rs"], b"synthetic added member\n")
        stamp = json.loads(self.stamp.read_text())
        self.assertEqual(stamp["inputs"][str(self.archive)], hashlib.sha256(before).hexdigest())
        self.assertEqual(stamp["inputs"]["native/render/build.py"], BUILDER.digest(self.base / "build.py"))
        self.assertEqual(stamp["outputs"], {
            "native/render/vendor/" + name: hashlib.sha256(data).hexdigest() for name, data in files.items()})
        self.assertEqual(files["html5ever/src/named_tables.rs"], b"synthetic generated table")
        self.assertEqual(stamp["inputs"][str(self.corpus_archive)], self.entities["source"]["sha256"])
        self.assertEqual(self.archive.read_bytes(), before)
        self.assertEqual(len(self.commands), 4)
        self.assert_no_staging_left()

    def test_real_patches_apply_when_staging_directory_is_symlinked(self):
        staging = self.root / "build/native/render"
        staging.parent.mkdir(parents=True)
        # Put the target at a different depth, as with a build directory on /dev/shm.
        physical_staging = self.root / "scratch"
        physical_staging.mkdir()
        staging.symlink_to(physical_staging, target_is_directory=True)
        for name, original in (("git-source", "git source"), ("crate-source", "crate source"),
                               ("html5ever", "crate source")):
            self.write(f"native/render/patches/{name}.patch", (
                f"--- a/{name}/src/lib.rs\n"
                f"+++ b/{name}/src/lib.rs\n"
                f"@@ -1 +1 @@\n-{original}\n+patched {name}\n"
                f"--- /dev/null\n"
                f"+++ b/{name}/src/added.rs\n"
                "@@ -0,0 +1 @@\n+added by patch\n"
            ).encode())

        def run_patch(command, **kwargs):
            if command[0] == "patch":
                self.assertEqual(Path(command[5]).resolve().parent, physical_staging)
                return REAL_RUN(command, **kwargs)
            return self.process(command, **kwargs)

        with patch.object(BUILDER.subprocess, "run", side_effect=run_patch):
            BUILDER.prepare()

        files, stamp = self.published()
        for name in ("git-source", "crate-source", "html5ever"):
            self.assertEqual(files[f"{name}/src/lib.rs"], f"patched {name}\n".encode())
            self.assertEqual(files[f"{name}/src/added.rs"], b"added by patch\n")
        self.assertEqual(stamp, (physical_staging / self.stamp.name).read_bytes())
        self.assert_no_staging_left()

    def test_cache_hit_revalidates_archive_before_reusing_outputs(self):
        BUILDER.prepare()
        published = self.published()
        before = self.archive.read_bytes()
        self.commands.clear()
        with patch.object(BUILDER, "read_crate", wraps=BUILDER.read_crate) as reader:
            BUILDER.prepare()
        self.assertEqual([call.args[0] for call in reader.call_args_list],
                         [self.crate, self.manifest["html5ever"]])
        self.assertEqual(self.commands, [])
        self.assertEqual(self.published(), published)
        corpus = self.corpus_archive.read_bytes()
        self.corpus_archive.write_bytes(corpus + b"corruption")
        with self.assertRaisesRegex(RuntimeError, "checksum"):
            BUILDER.prepare()
        self.assertEqual(self.published(), published)
        self.corpus_archive.write_bytes(corpus)
        self.archive.write_bytes(before + b"corruption")
        with self.assertRaisesRegex(RuntimeError, "checksum"):
            BUILDER.prepare()
        self.assertEqual(self.published(), published)
        self.archive.unlink()
        with self.assertRaises(FileNotFoundError):
            BUILDER.prepare()
        self.assertEqual(self.published(), published)
        self.assertEqual(self.commands, [])
        self.assert_no_staging_left()

    def test_builder_and_patch_changes_invalidate_projection_stamp(self):
        BUILDER.prepare()
        files, original_stamp = self.published()
        self.commands.clear()
        self.write("native/render/build.py", b"synthetic builder v2\n")
        BUILDER.prepare()
        self.assertEqual(len(self.commands), 4)
        self.assertEqual(self.published()[0], files)
        self.assertNotEqual(self.published()[1], original_stamp)
        self.commands.clear()
        self.write("native/render/patches/crate-source.patch", b"patch-v2")
        BUILDER.prepare()
        self.assertEqual(len(self.commands), 4)
        self.assertEqual(self.published()[0]["crate-source/src/lib.rs"], b"crate-source:patch-v2")
        self.assert_no_staging_left()

    def test_failed_staging_preserves_published_files_and_stamp(self):
        BUILDER.prepare()
        before = self.published()
        archive = self.archive.read_bytes()
        self.write("native/render/patches/crate-source.patch", b"retry-marker")
        for failure, error in (("patch", subprocess.CalledProcessError), ("inventory", RuntimeError)):
            with self.subTest(failure=failure):
                self.failure = failure
                with self.assertRaises(error):
                    BUILDER.prepare()
                self.assertEqual(self.published(), before)
                self.assertEqual(self.archive.read_bytes(), archive)
                self.assert_no_staging_left()

    def test_source_hashes_keep_relative_keys_and_validate_archive(self):
        BUILDER.prepare()
        self.commands.clear()
        hashes = BUILDER.source_hashes()
        expected = {
            "native/render/core/Cargo.toml", "native/render/core/Cargo.lock", "native/render/core/src/lib.rs",
            "native/render/patches/git-source.patch", "native/render/patches/crate-source.patch",
            "native/render/office-fonts/fixture.txt", "native/render/projection.json", "native/render/build.py",
            "native/runner/allrun.c", ".cargo/config.toml", "native/render/patches/html5ever.patch",
            "native/render/patches/generate-html-named-entities.py",
        }
        expected.update(
            f"native/render/vendor/{name}/{path}"
            for name, component in self.manifest.items() for path in component["files"]
        )
        self.assertEqual(set(hashes), expected)
        self.assertTrue(all(not Path(name).is_absolute() for name in hashes))
        self.assertNotIn(str(self.archive), hashes)
        for name, digest in hashes.items():
            self.assertEqual(digest, hashlib.sha256((self.root / name).read_bytes()).hexdigest())
        self.archive.write_bytes(self.archive.read_bytes() + b"tampered")
        with self.assertRaisesRegex(RuntimeError, "checksum"):
            BUILDER.source_hashes()
        self.assertEqual(self.commands, [])

    def invoke_main(self):
        with patch("sys.argv", ["build.py", "--host", "--cargo-target-dir", "build/native/render/target"]), \
             patch.object(BUILDER, "prepare_merman"), \
             patch.object(BUILDER, "diagram_link", return_value=copy.deepcopy(self.link)), \
             contextlib.redirect_stdout(io.StringIO()):
            BUILDER.main(*BUILDER.parse_args())

    def test_inert_producer_receipt_binds_mixed_pins_and_schema(self):
        self.invoke_main()
        expected_sources = BUILDER.source_hashes()
        receipt = json.loads((self.root / "build/native/render/receipt-host.json").read_text())
        self.assertEqual(receipt["schema_version"], 4)
        self.assertEqual(receipt["pins"], BUILDER.projection_pins())
        self.assertEqual(receipt["sources_sha256"], expected_sources)
        self.assertEqual(receipt["builder_sha256"], expected_sources["native/render/build.py"])
        self.assertEqual(receipt["cargo_lock_sha256"], expected_sources["native/render/core/Cargo.lock"])
        self.assertEqual((receipt["producer"], receipt["diagnostic_enabled"], receipt["requested_features"]),
                         ("normal", False, []))
        self.assertEqual(receipt["cargo_argv"], next(command for command in self.commands if command[0] == "cargo"))
        self.assertEqual([command[0] for command in self.commands], ["patch", "patch", "patch", sys.executable, "cargo", "cc"])
        self.assertEqual(set(receipt["binaries"]), {"liballrender.so", "liballrun.so"})
        for name, identity in receipt["binaries"].items():
            data = (self.root / "build/native/render/host" / name).read_bytes()
            self.assertEqual(identity, {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()})

    def test_prepared_source_change_during_build_prevents_receipt(self):
        prepared = self.vendor / "git-source/src/lib.rs"
        self.after_compile = lambda: prepared.write_bytes(b"changed after preparation")
        with self.assertRaisesRegex(RuntimeError, "Renderer sources changed during build"):
            self.invoke_main()
        self.assertFalse((self.root / "build/native/render/receipt-host.json").exists())

    def test_archive_change_during_inert_producer_cannot_publish_receipt(self):
        self.after_compile = lambda: self.archive.write_bytes(self.archive.read_bytes() + b"changed")
        with self.assertRaisesRegex(RuntimeError, "checksum"):
            self.invoke_main()
        self.assertFalse((self.root / "build/native/render/receipt-host.json").exists())
        self.assertEqual([command[0] for command in self.commands], ["patch", "patch", "patch", sys.executable, "cargo", "cc"])


if __name__ == "__main__":
    unittest.main()
