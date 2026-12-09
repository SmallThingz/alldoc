"""Offline controls for the actual pinned package and build-time patch."""
import hashlib
import io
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
        cls.lopdf_archive = Path(os.environ.get("LOPDF_CRATE",
            str(ROOT / "build/native/pdf/lopdf-0.47.0.crate"))).resolve()
        if not cls.archive.is_file() or not cls.lopdf_archive.is_file():
            raise FileNotFoundError("both exact cached upstream crates are required")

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
        other = json.loads((ROOT / "third_party/lopdf.json").read_text())
        shutil.copyfile(ROOT / "third_party/lopdf.json", self.config.with_name("lopdf.json"))
        other_delta = self.root / other["patch"]
        other_delta.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / other["patch"], other_delta)
        self.network = patch("urllib.request.urlopen", side_effect=AssertionError("unexpected network"))
        self.network.start()
        self.addCleanup(self.network.stop)

    def prepare(self, **kwargs):
        return prepared_pdf(self.root, self.cache, archive=kwargs.pop("archive", self.archive),
                            lopdf_archive=kwargs.pop("lopdf_archive", self.lopdf_archive), offline=True, **kwargs)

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
            lopdf = json.loads((self.root/"third_party/lopdf.json").read_text())
            for name, identity in lopdf["files"].items():
                self.assertEqual(hashlib.sha256((source/"vendor/lopdf"/name).read_bytes()).hexdigest(), identity["post"])
            self.assertFalse((source/"vendor/lopdf/LICENSE-MIT-DECLARATION.txt").exists())
            self.assertEqual((source/"vendor/lopdf/LICENSE").read_bytes(), (ROOT/lopdf["notice"]).read_bytes())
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

    def test_separate_work_directory_keeps_pinned_cache_and_cleans_only_its_view(self):
        work = self.base / "assigned volume"
        work.mkdir()
        other = work / "unrelated"
        other.write_text("keep")
        self.cache.mkdir()
        archives = {"pdf-extract-0.12.1.crate": self.archive, "lopdf-0.47.0.crate": self.lopdf_archive}
        for name, archive in archives.items():
            shutil.copyfile(archive, self.cache / name)
        with self.assertRaisesRegex(RuntimeError, "interrupted build"):
            with prepared_pdf(self.root, self.cache, offline=True, work_dir=work) as source:
                self.assertTrue(source.is_relative_to(work))
                self.assertTrue((source / "vendor/lopdf/Cargo.toml").is_file())
                self.assertFalse(list(self.cache.glob("source-*")))
                raise RuntimeError("interrupted build")
        self.assertEqual(list(work.iterdir()), [other])
        self.assertEqual(other.read_text(), "keep")
        for name, archive in archives.items():
            self.assertEqual((self.cache / name).read_bytes(), archive.read_bytes())

    def test_build_failure_removes_only_its_temporary_view(self):
        with self.assertRaisesRegex(RuntimeError, "compiler failure"):
            with self.prepare() as source:
                raise RuntimeError("compiler failure")
        self.assertFalse(source.exists())
        self.no_source()


    def test_each_pinned_registry_download_is_verified_and_cached_atomically(self):
        for name, archive in (("pdf-extract", self.archive), ("lopdf", self.lopdf_archive)):
            config = json.loads((self.root/"third_party"/(name+".json")).read_text())
            cache = self.base/("download-"+name)
            cache.mkdir()
            payload = archive.read_bytes()
            with patch("urllib.request.urlopen", return_value=io.BytesIO(payload)) as fetch:
                self.assertEqual(prepare_pdf_source.package_archive(config, cache, None, False), payload)
                fetch.assert_called_once_with(config["source"], timeout=45)
            self.assertEqual([x.name for x in cache.iterdir()], [name+"-"+config["version"]+".crate"])
            # The outer deny-network mock confirms reuse does not request a second download.
            self.assertEqual(prepare_pdf_source.package_archive(config, cache, None, False), payload)
            for failure in ("wrong-url", "oversized"):
                bad_cache = self.base/(name+"-"+failure)
                bad_cache.mkdir()
                bad = dict(config)
                if failure == "wrong-url":
                    bad["source"] = "https://example.invalid/unpinned.crate"
                    with self.assertRaisesRegex(ValueError, "unexpected upstream source"):
                        prepare_pdf_source.package_archive(bad, bad_cache, None, False)
                else:
                    with patch("urllib.request.urlopen", return_value=io.BytesIO(b"x"*(prepare_pdf_source.MAX_ARCHIVE+1))):
                        with self.assertRaisesRegex(ValueError, "oversized"):
                            prepare_pdf_source.package_archive(bad, bad_cache, None, False)
                self.assertEqual(list(bad_cache.iterdir()), [])

    def test_lopdf_archive_patch_and_lookup_postimage_are_independent(self):
        bad = self.base/"bad-lopdf.crate"
        bad.write_bytes(self.lopdf_archive.read_bytes() + b"tampered")
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            with self.prepare(lopdf_archive=bad): self.fail("wrong lopdf issued")
        self.no_source()
        path = self.config.with_name("lopdf.json")
        original = path.read_bytes()
        data = json.loads(original)
        data["files"]["src/encodings/glyphnames.rs"]["post"] = "0" * 64
        path.write_text(json.dumps(data))
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            with self.prepare(): self.fail("wrong glyph table issued")
        self.no_source()
        path.write_bytes(original)
        delta = self.root/data["patch"]
        delta.write_bytes(delta.read_bytes() + b"tampered")
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            with self.prepare(): self.fail("wrong lopdf patch issued")
        self.no_source()


if __name__ == "__main__":
    unittest.main()
