"""Offline controls for the actual pinned package and build-time patch."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch

import prepare_pdf_source
from prepare_pdf_source import prepared_pdf

ROOT = Path(__file__).resolve().parents[1]


class PdfSourcePreparation(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.archive = Path(os.environ.get("PDF_EXTRACT_CRATE",
            str(ROOT / "build/native/pdf/pdf-extract-0.12.1.crate"))).resolve()
        if not cls.archive.is_file():
            raise FileNotFoundError("the exact cached pdf-extract crate is required")

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.base = Path(self.temporary.name)
        self.cache = self.base / "cache"
        self.root = self.base / "app"
        (self.root / "native").mkdir(parents=True)
        (self.root / "native/pdf").symlink_to(ROOT / "native/pdf", target_is_directory=True)
        for name in ("app", "client-test"):
            (self.root / name).symlink_to(ROOT / name, target_is_directory=True)
        self.config = self.root / "third_party/pdf-extract.json"
        self.config.parent.mkdir()
        shutil.copyfile(ROOT / "third_party/pdf-extract.json", self.config)
        self.data = json.loads(self.config.read_text())
        self.delta = self.root / self.data["patch"]
        self.delta.parent.mkdir(parents=True)
        shutil.copyfile(ROOT / self.data["patch"], self.delta)
        self.network = patch("urllib.request.urlopen", side_effect=AssertionError("unexpected network"))
        self.network.start()
        self.addCleanup(self.network.stop)

    def prepare(self, **kwargs):
        return prepared_pdf(self.root, self.cache, archive=kwargs.pop("archive", self.archive),
                            offline=True, **kwargs)

    def no_source(self):
        self.assertEqual(list(self.cache.glob("source-*")), [])

    def save_config(self):
        self.config.write_text(json.dumps(self.data))

    def test_exact_upstream_patch_lock_and_notice_without_checkout_mutation(self):
        lock = (ROOT / "native/pdf/Cargo.lock").read_bytes()
        with self.prepare() as source:
            self.assertEqual((source / "Cargo.lock").read_bytes(), lock)
            self.assertEqual((source / "Cargo.toml").read_bytes(), (ROOT / "native/pdf/Cargo.toml").read_bytes())
            self.assertEqual((source / "src").resolve(), (ROOT / "native/pdf/src").resolve())
            self.assertEqual((source.parent.parent / "app").resolve(), (ROOT / "app").resolve())
            for fixture in ("app/src/androidTest/assets/encrypted.pdf",
                            "client-test/src/androidTest/assets/space-password.pdf",
                            "app/src/main/assets/examples/office/office-guide.pdf"):
                actual = source.parent.parent / fixture
                self.assertTrue(actual.is_file(), fixture)
                self.assertEqual(actual.read_bytes(), (ROOT / fixture).read_bytes())
            package = source / "vendor/pdf-extract"
            for name, identity in self.data["files"].items():
                self.assertEqual(hashlib.sha256((package / name).read_bytes()).hexdigest(), identity["post"])
            self.assertEqual((package / "LICENSE-MIT-DECLARATION.txt").read_bytes(),
                             (ROOT / self.data["notice"]).read_bytes())
        self.assertFalse(source.exists())
        self.assertEqual((ROOT / "native/pdf/Cargo.lock").read_bytes(), lock)

    def test_archive_path_replacement_cannot_change_verified_parser_input(self):
        local = self.base / "original.crate"
        shutil.copyfile(self.archive, local)
        load = prepare_pdf_source.package_archive
        def replace_after_verification(*args):
            data = load(*args)
            local.write_bytes(b"no longer a tar file")
            return data
        with patch("prepare_pdf_source.package_archive", side_effect=replace_after_verification):
            with self.prepare(archive=local) as source:
                self.assertTrue((source / "vendor/pdf-extract/src/lib.rs").is_file())
        self.no_source()

    def test_bad_archive_refuses_without_removing_unrelated_cache(self):
        self.cache.mkdir()
        marker = self.cache / "other-owner"
        marker.write_bytes(b"preserve")
        bad = self.base / "bad.crate"
        bad.write_bytes(self.archive.read_bytes() + b"tampered")
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            with self.prepare(archive=bad): self.fail("unverified source issued")
        self.assertEqual(marker.read_bytes(), b"preserve")
        self.no_source()

    def test_offline_missing_archive_never_downloads(self):
        with self.assertRaises(FileNotFoundError):
            with self.prepare(archive=None): self.fail("missing source issued")
        self.no_source()

    def test_wrong_patch_digest_refuses(self):
        self.delta.write_bytes(self.delta.read_bytes() + b"tampered")
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            with self.prepare(): self.fail("wrong patch issued")
        self.no_source()

    def test_wrong_preimage_refuses_and_rolls_back(self):
        self.data["files"]["src/lib.rs"]["pre"] = "0" * 64
        self.save_config()
        with self.assertRaisesRegex(ValueError, "preimage mismatch"):
            with self.prepare(): self.fail("wrong preimage issued")
        self.no_source()

    def test_wrong_postimage_refuses_and_rolls_back(self):
        self.data["files"]["src/lib.rs"]["post"] = "0" * 64
        self.save_config()
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            with self.prepare(): self.fail("wrong postimage issued")
        self.no_source()

    def test_build_failure_removes_only_its_temporary_view(self):
        with self.assertRaisesRegex(RuntimeError, "compiler failure"):
            with self.prepare() as source:
                raise RuntimeError("compiler failure")
        self.assertFalse(source.exists())
        self.no_source()


if __name__ == "__main__":
    unittest.main()
