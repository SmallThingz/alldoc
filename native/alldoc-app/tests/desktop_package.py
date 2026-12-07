"""Packager/launcher contract tests, not Qt or application rendering evidence."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import unittest
from unittest.mock import patch

DESKTOP = Path(__file__).resolve().parents[1] / "desktop"
spec = importlib.util.spec_from_file_location("desktop_package", DESKTOP / "package.py")
package = importlib.util.module_from_spec(spec)
spec.loader.exec_module(package)


def sha(data):
    return hashlib.sha256(data).hexdigest()


class PackageTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        self.source = self.base / "source"
        self.source.mkdir()
        self.runtime = self.base / "runtime"
        self.runtime.mkdir()
        self.binary = self.base / "binary"
        self.binary.write_bytes(b"\x7fELF\x02\x01" + bytes(12) + b"\x3e\x00" + b"unit input")
        self.binary_hash = sha(self.binary.read_bytes())
        self.lib = self.runtime / "lib/sample.so"
        self.lib.parent.mkdir()
        self.lib.write_bytes(b"pinned runtime")
        for name in ("LICENSE", "NOTICE", "README.md", "run"):
            (self.source / name).write_text(name + "\n")
        manifest = {"members": {"lib/sample.so": {"bytes": self.lib.stat().st_size, "sha256": sha(self.lib.read_bytes())}},
                    "application_notices": {name: sha((self.source / name).read_bytes()) for name in ("LICENSE", "NOTICE")}}
        (self.source / "runtime-inputs.json").write_text(json.dumps(manifest))
        self.addCleanup(patch.stopall)
        patch.object(package, "HERE", self.source).start()

    def build(self, name="bundle.tgz"):
        output = self.base / name
        return output, package.package(self.binary, self.runtime, self.source, output, self.binary_hash)

    def test_deterministic_contents_and_modes(self):
        first, digest = self.build()
        second, other = self.build("second.tgz")
        self.assertEqual(digest, other)
        self.assertEqual(first.read_bytes(), second.read_bytes())
        with tarfile.open(first) as archive:
            self.assertEqual(archive.getnames(), sorted(archive.getnames()))
            self.assertTrue(all(x.mtime == 0 and x.uid == 0 and x.gid == 0 for x in archive))
            self.assertEqual(archive.getmember("alldoc-desktop/bin/alldoc-desktop").mode, 0o755)
            self.assertEqual(archive.extractfile("alldoc-desktop/lib/sample.so").read(), self.lib.read_bytes())

    def test_changed_pin_or_binary_refuses_before_output(self):
        self.lib.write_bytes(b"changed")
        with self.assertRaises(ValueError):
            self.build()
        self.assertFalse((self.base / "bundle.tgz").exists())
        self.lib.write_bytes(b"pinned runtime")
        self.binary.write_bytes(self.binary.read_bytes() + b"changed")
        with self.assertRaises(ValueError):
            self.build()

    def test_change_after_validation_removes_incomplete_archive(self):
        original = package.inputs
        def changed(*args):
            files = original(*args)
            self.lib.write_bytes(b"mutated runtime")
            return files
        with patch.object(package, "inputs", changed), self.assertRaisesRegex(ValueError, "while archiving"):
            self.build()
        self.assertFalse((self.base / "bundle.tgz").exists())

    def test_existing_output_is_not_replaced(self):
        output, digest = self.build()
        with self.assertRaises(FileExistsError):
            self.build()
        self.assertEqual(sha(output.read_bytes()), digest)


class LauncherTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        self.root = self.base / "installation with spaces"
        self.root.mkdir()
        names = list(json.loads((DESKTOP / "runtime-inputs.json").read_text())["members"])
        names += ["LICENSE", "NOTICE", "README.md", "bin/alldoc-desktop", "bin/qt.conf", "run", "runtime-inputs.json"]
        for name in names:
            f = self.root / name
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_text(name)
        shutil.copyfile(DESKTOP / "run", self.root / "run")
        # Shell stand-in observes exec's argument/environment contract only.
        binary = self.root / "bin/alldoc-desktop"
        binary.write_text('#!/bin/sh\nprintf "%s\\n" "$PWD" "$1" "$LD_LIBRARY_PATH" "$QT_PLUGIN_PATH"\n')
        binary.chmod(0o755)
        (self.root / "run").chmod(0o755)
        self.names = sorted(names)
        self.rehash()

    def rehash(self):
        (self.root / "runtime.sha256").write_text("".join(f"{sha((self.root / name).read_bytes())}  {name}\n" for name in self.names))

    def launch(self):
        env = dict(os.environ, LD_LIBRARY_PATH="/not-this-runtime", QT_PLUGIN_PATH="/not-these-plugins")
        return subprocess.run([str(self.root / "run"), "relative document.docx"], cwd=self.base,
                              env=env, capture_output=True, text=True)

    def test_relocation_spaces_cwd_args_and_ambient_paths(self):
        result = self.launch()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(), [str(self.base), "relative document.docx", str(self.root / "lib"), str(self.root / "plugins")])

    def test_missing_entry_and_matching_truncated_checksum_refuse(self):
        name = "lib/libQt6Gui.so.6"
        (self.root / name).unlink()
        self.names.remove(name)
        self.rehash()
        self.assertEqual(self.launch().returncode, 78)

    def test_extra_plugin_refuses(self):
        (self.root / "plugins/platforms/old.so").write_text("old")
        self.assertEqual(self.launch().returncode, 78)

    def test_precedent_qt6_configuration_refuses(self):
        (self.root / "bin/qt6.conf").write_text("[Paths]\nPlugins=/old/plugins\n")
        self.assertEqual(self.launch().returncode, 78)

    def test_loader_separator_paths_refuse(self):
        for delimiter in (":", ";", "$ORIGIN"):
            destination = self.base / ("install" + delimiter + "path")
            self.root.rename(destination)
            self.root = destination
            self.assertEqual(self.launch().returncode, 78)


if __name__ == "__main__":
    unittest.main()
