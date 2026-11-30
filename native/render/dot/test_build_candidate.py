#!/usr/bin/env python3
"""Pure helper contracts: synthetic archives/cache metadata; no native tools or network.

Run from the checkout root, or set ALLDOC_TEST_TMPDIR to an owned .tmp directory.
One synthetic case calls main in-process with network and subprocesses trapped.
No external/native producer, real source archive, CMake or compiler is invoked.
"""
import contextlib
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import stat
import sys
import tarfile
import tempfile
import unittest
from unittest import mock

sys.dont_write_bytecode = True
BUILDER_PATH = Path(__file__).with_name("build_candidate.py")
SPEC = importlib.util.spec_from_file_location("alldoc_dot_builder_fixture", BUILDER_PATH)
builder = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(builder)
TEMP_ROOT = Path(os.environ.get("ALLDOC_TEST_TMPDIR", Path.cwd() / ".tmp/dot-builder-tests"))


def archive_bytes(entries, root="fixture-1"):
    """Each entry is (relative name, kind, bytes or link target, mode)."""
    output = io.BytesIO()
    with tarfile.open(fileobj=output, mode="w:gz", format=tarfile.PAX_FORMAT) as archive:
        directory = tarfile.TarInfo(root)
        directory.type, directory.mode = tarfile.DIRTYPE, 0o755
        archive.addfile(directory)
        for relative, kind, payload, mode in entries:
            item = tarfile.TarInfo(root + "/" + relative)
            item.mode = mode
            if kind == "file":
                item.size = len(payload)
                archive.addfile(item, io.BytesIO(payload))
            else:
                item.type = {"directory": tarfile.DIRTYPE, "symlink": tarfile.SYMTYPE,
                             "fifo": tarfile.FIFOTYPE}[kind]
                if kind == "symlink":
                    item.linkname = payload
                archive.addfile(item)
    return output.getvalue()


def component(payload, filename="fixture-1.tar.gz"):
    return {"id": "owned-fixture", "source": {
        "file": filename, "sha256": hashlib.sha256(payload).hexdigest(),
        "bytes": len(payload), "url": "https://example.invalid/" + filename,
    }}


def snapshot(directory):
    result = {}
    for path in sorted(directory.rglob("*")):
        info = path.lstat()
        if path.is_symlink():
            value = ("link", os.readlink(path))
        elif path.is_file():
            value = ("file", path.read_bytes())
        else:
            value = ("directory",)
        result[str(path.relative_to(directory))] = (value, stat.S_IMODE(info.st_mode),
                                                   info.st_ino, info.st_mtime_ns)
    return result


class BuilderHelperTest(unittest.TestCase):
    def setUp(self):
        TEMP_ROOT.mkdir(parents=True, exist_ok=True)
        self.stack = contextlib.ExitStack()
        self.addCleanup(self.stack.close)
        self.root = Path(self.stack.enter_context(
            tempfile.TemporaryDirectory(prefix="dot-builder-contract-", dir=TEMP_ROOT))).resolve()
        self.sources = self.root / "sources"
        self.sources.mkdir()
        self.urlopen = self.stack.enter_context(mock.patch.object(
            builder.urllib.request, "urlopen", side_effect=AssertionError("real network forbidden")))
        self.tool_calls = [self.stack.enter_context(mock.patch.object(
            builder.subprocess, name, side_effect=AssertionError("toolchain invocation forbidden")))
            for name in ("run", "check_output", "Popen")]
        self.addCleanup(self.assert_no_tools)
        self.payload = archive_bytes([
            ("configure", "file", b"# owned fixture; never execute\n", 0o755),
            ("include", "directory", None, 0o755),
            ("include/value.h", "file", b"#define OWNED_FIXTURE 1\n", 0o644),
            ("include/current.h", "symlink", "value.h", 0o777),
        ])
        self.item = component(self.payload)
        self.selected = {self.item["id"]: self.item}
        self.archive = self.sources / self.item["source"]["file"]
        self.projection = self.sources / "fixture-1"

    def assert_no_tools(self):
        for call in self.tool_calls:
            call.assert_not_called()

    def local_archive(self, payload=None):
        self.archive.write_bytes(self.payload if payload is None else payload)

    def materialize(self, offline=True):
        return builder.materialize_sources(self.sources, self.selected, offline=offline)

    def assert_no_staging(self):
        self.assertFalse(any(path.name.startswith((".dot-extract-", ".dot-download-"))
                             for path in self.sources.iterdir()))

    def test_local_archive_materializes_exact_files_links_and_executable(self):
        self.local_archive()
        identities = self.materialize()
        self.assertEqual(set(identities), set(self.selected))
        self.urlopen.assert_not_called()
        self.assertEqual((self.projection / "configure").read_bytes(), b"# owned fixture; never execute\n")
        self.assertTrue((self.projection / "configure").stat().st_mode & stat.S_IXUSR)
        self.assertEqual((self.projection / "include/value.h").read_bytes(), b"#define OWNED_FIXTURE 1\n")
        self.assertTrue((self.projection / "include/current.h").is_symlink())
        self.assertEqual(os.readlink(self.projection / "include/current.h"), "value.h")
        identity = builder.verify_projection(self.sources, self.item)
        self.assertEqual(identities[self.item["id"]], identity)
        self.assertEqual(identity["archiveSha256"], hashlib.sha256(self.payload).hexdigest())
        self.assertEqual(identity["entries"], 4)
        self.assert_no_staging()

    def test_exact_reuse_does_not_extract_fetch_or_rewrite_projection(self):
        self.local_archive()
        initial = self.materialize()
        before = snapshot(self.projection)
        original_archive = self.archive.stat()
        with mock.patch.object(tarfile.TarFile, "extractall", side_effect=AssertionError("unexpected extraction")):
            reused = self.materialize(offline=False)
        self.assertEqual(reused, initial)
        self.urlopen.assert_not_called()
        self.assertEqual(snapshot(self.projection), before)
        self.assertEqual(self.archive.stat().st_ino, original_archive.st_ino)
        self.assertEqual(self.archive.stat().st_mtime_ns, original_archive.st_mtime_ns)
        self.assert_no_staging()

    def test_missing_archive_offline_refuses_without_fetch_or_publication(self):
        with self.assertRaisesRegex(RuntimeError, "missing in offline mode"):
            self.materialize()
        self.urlopen.assert_not_called()
        self.assertFalse(self.archive.exists())
        self.assertFalse(self.projection.exists())
        self.assert_no_staging()

    def test_existing_archive_mismatch_is_preserved_not_replaced(self):
        self.local_archive(b"mismatched retained bytes")
        before = self.archive.read_bytes()
        with self.assertRaisesRegex(RuntimeError, "Existing source archive differs"):
            self.materialize(offline=False)
        self.urlopen.assert_not_called()
        self.assertEqual(self.archive.read_bytes(), before)
        self.assertFalse(self.projection.exists())
        self.assert_no_staging()

    def test_archive_symlink_is_refused_without_touching_target(self):
        retained = self.root / "retained-archive"
        retained.write_bytes(self.payload)
        self.archive.symlink_to(retained)
        with self.assertRaisesRegex(RuntimeError, "Existing source archive differs"):
            self.materialize(offline=False)
        self.assertTrue(self.archive.is_symlink())
        self.assertEqual(retained.read_bytes(), self.payload)
        self.urlopen.assert_not_called()
        self.assertFalse(self.projection.exists())

    def test_modified_or_extra_projection_is_refused_without_repair(self):
        self.local_archive()
        self.materialize()
        target = self.projection / "include/value.h"
        target.write_bytes(b"retained local changes")
        with self.assertRaisesRegex(RuntimeError, "Source file differs"):
            self.materialize()
        self.assertEqual(target.read_bytes(), b"retained local changes")
        target.write_bytes(b"#define OWNED_FIXTURE 1\n")
        extra = self.projection / "unexpected.o"
        extra.write_bytes(b"owned generated marker")
        with self.assertRaisesRegex(RuntimeError, "missing/extra entries"):
            self.materialize()
        self.assertEqual(extra.read_bytes(), b"owned generated marker")
        self.urlopen.assert_not_called()

    def test_missing_online_archive_uses_only_mocked_response_and_verifies_pin(self):
        self.urlopen.side_effect = None
        self.urlopen.return_value = io.BytesIO(self.payload)
        self.materialize(offline=False)
        self.assertEqual(self.urlopen.call_args.args, (self.item["source"]["url"],))
        self.urlopen.assert_called_once()
        self.assertEqual(self.archive.read_bytes(), self.payload)
        self.assertEqual((self.projection / "include/value.h").read_bytes(), b"#define OWNED_FIXTURE 1\n")
        self.assert_no_staging()

    def test_bad_mocked_download_is_not_published_and_temporary_is_removed(self):
        for payload, message in ((b"x" * len(self.payload), "does not match its pin"),
                                 (self.payload + b"overflow", "exceeds its pinned size")):
            with self.subTest(message=message):
                self.urlopen.side_effect = None
                self.urlopen.return_value = io.BytesIO(payload)
                with self.assertRaisesRegex(RuntimeError, message):
                    self.materialize(offline=False)
                self.assertFalse(self.archive.exists())
                self.assertFalse(self.projection.exists())
                self.assert_no_staging()

    def test_exclusive_download_publication_preserves_concurrent_winner(self):
        self.urlopen.side_effect = None
        self.urlopen.return_value = io.BytesIO(self.payload)
        winner = b"independently published winner"
        def publish_conflict(_temporary, destination):
            destination.write_bytes(winner)
            raise FileExistsError("synthetic concurrent publication")
        with mock.patch.object(builder.os, "link", side_effect=publish_conflict):
            with self.assertRaises(FileExistsError):
                self.materialize(offline=False)
        self.assertEqual(self.archive.read_bytes(), winner)
        self.assertFalse(self.projection.exists())
        self.assert_no_staging()

    def test_unsafe_archive_members_are_rejected_before_projection_publication(self):
        entries = (
            ("../outside", "file", b"not published", 0o644),
            ("external", "symlink", "../../outside", 0o777),
            ("pipe", "fifo", None, 0o644),
        )
        sentinel = self.root / "outside"
        sentinel.write_bytes(b"retained sentinel")
        for entry in entries:
            with self.subTest(kind=entry[1]):
                payload = archive_bytes([entry])
                self.item = component(payload)
                self.selected = {self.item["id"]: self.item}
                self.local_archive(payload)
                with self.assertRaises((RuntimeError, tarfile.FilterError)):
                    self.materialize()
                self.assertFalse(self.projection.exists())
                self.assertEqual(sentinel.read_bytes(), b"retained sentinel")
                self.assertEqual(self.archive.read_bytes(), payload)
                self.assert_no_staging()
        self.urlopen.assert_not_called()

    def test_wrong_archive_root_is_refused(self):
        payload = archive_bytes([("file", "file", b"owned", 0o644)], root="another-root")
        self.item = component(payload)
        self.selected = {self.item["id"]: self.item}
        self.local_archive(payload)
        with self.assertRaisesRegex(RuntimeError, "Unexpected source archive member"):
            self.materialize()
        self.assertFalse(self.projection.exists())
        self.assert_no_staging()

    def test_archive_root_must_materialize_as_a_directory(self):
        buffer = io.BytesIO()
        with tarfile.open(fileobj=buffer, mode="w:gz") as archive:
            root_file = tarfile.TarInfo("fixture-1")
            root_file.size = 6
            archive.addfile(root_file, io.BytesIO(b"a file"))
        payload = buffer.getvalue()
        self.item = component(payload)
        self.selected = {self.item["id"]: self.item}
        self.local_archive(payload)
        with self.assertRaises((RuntimeError, tarfile.FilterError, OSError)):
            self.materialize()
        self.assertFalse(self.projection.exists())
        self.assert_no_staging()

    def test_lost_executable_permission_is_refused_without_repair(self):
        self.local_archive()
        self.materialize()
        script = self.projection / "configure"
        script.chmod(0o644)
        with self.assertRaisesRegex(RuntimeError, "executable permission differs"):
            self.materialize()
        self.assertFalse(script.stat().st_mode & stat.S_IXUSR)
        self.assertEqual(script.read_bytes(), b"# owned fixture; never execute\n")

    def test_existing_projection_symlink_is_refused(self):
        self.local_archive()
        self.materialize()
        retained = self.root / "retained-projection"
        self.projection.rename(retained)
        before = snapshot(retained)
        self.projection.symlink_to(retained, target_is_directory=True)
        with self.assertRaisesRegex(RuntimeError, "not a directory"):
            self.materialize()
        self.assertTrue(self.projection.is_symlink())
        self.assertEqual(snapshot(retained), before)

    @staticmethod
    def write_cache(build, values):
        build.mkdir(parents=True, exist_ok=True)
        cache = build / "CMakeCache.txt"
        cache.write_text("# synthetic cache only\n// ignored comment\n" + "".join(
            str(key) + ":INTERNAL=" + str(value) + "\n" for key, value in values.items()))
        return cache

    def relocation_case(self, android=False):
        repo = self.root / "repo"
        source = repo / "native/render/dot"
        legacy = repo / ".tmp/native-substitution-20261117/dot-native"
        build = repo / "build/native/dot-candidate/host/worker"
        source.mkdir(parents=True)
        legacy.mkdir(parents=True)
        configuration = ({"CMAKE_TOOLCHAIN_FILE": repo / "ndk/build/cmake/android.toolchain.cmake",
                          "ANDROID_ABI": "arm64-v8a", "ANDROID_PLATFORM": "android-28",
                          "ANDROID_STL": "c++_static"} if android else
                         {"CMAKE_C_COMPILER": repo / "tools/cc",
                          "CMAKE_CXX_COMPILER": repo / "tools/cxx"})
        configuration = {"CMAKE_BUILD_TYPE": "Release", **configuration}
        values = {"CMAKE_HOME_DIRECTORY": legacy, "CMAKE_PROJECT_NAME": "AllDocDotCandidate",
                  "CMAKE_CACHEFILE_DIR": build, **configuration}
        self.write_cache(build, values)
        metadata = build / "CMakeFiles/4.0.0"
        metadata.mkdir(parents=True)
        for name in ("CMakeSystem.cmake", "CMakeCCompiler.cmake", "CMakeCXXCompiler.cmake"):
            (metadata / name).write_bytes(("owned synthetic " + name + "\n").encode())
        (metadata / "unrelated.log").write_bytes(b"not selected for preservation")
        for name in ("graphviz", "expat"):
            sibling = build.parent / name
            sibling.mkdir()
            (sibling / "retained-marker").write_bytes((name + " retained").encode())
        return repo, source, build, configuration, values

    def test_recognized_relocation_preserves_exact_metadata_and_reuses_snapshot(self):
        repo, source, build, configuration, values = self.relocation_case()
        before = snapshot(build)
        siblings = {name: snapshot(build.parent / name) for name in ("graphviz", "expat")}
        receipt = {}
        self.assertEqual(builder.worker_relocation(repo, source, build, receipt, configuration), ["--fresh"])
        self.assertEqual(snapshot(build), before)
        saved = build.parent / "worker-source-promotion-original"
        records = receipt["workerSourceRelocation"]["preserved"]
        self.assertEqual(len(records), 4)
        self.assertEqual(receipt["workerSourceRelocation"]["from"], str(values["CMAKE_HOME_DIRECTORY"]))
        self.assertEqual(receipt["workerSourceRelocation"]["to"], str(source))
        for record in records:
            original, copy = Path(record["path"]), Path(record["preserved"])
            self.assertEqual(copy, saved / original.relative_to(build))
            self.assertEqual(copy.read_bytes(), original.read_bytes())
            self.assertEqual(record["sha256"], hashlib.sha256(copy.read_bytes()).hexdigest())
            self.assertEqual(record["bytes"], len(copy.read_bytes()))
        self.assertFalse((saved / "CMakeFiles/4.0.0/unrelated.log").exists())
        saved_before = snapshot(saved)
        replay = {}
        self.assertEqual(builder.worker_relocation(repo, source, build, replay, configuration), ["--fresh"])
        self.assertEqual(replay, receipt)
        self.assertEqual(snapshot(saved), saved_before)
        for name, prior in siblings.items():
            self.assertEqual(snapshot(build.parent / name), prior)

    def test_same_source_and_absent_cache_need_no_refresh_or_snapshot(self):
        repo, source, build, configuration, values = self.relocation_case()
        values["CMAKE_HOME_DIRECTORY"] = source
        cache = self.write_cache(build, values)
        before = snapshot(build)
        receipt = {"prior": "retained"}
        self.assertEqual(builder.worker_relocation(repo, source, build, receipt, configuration), [])
        self.assertEqual(receipt, {"prior": "retained"})
        self.assertEqual(snapshot(build), before)
        self.assertFalse((build.parent / "worker-source-promotion-original").exists())
        cache.unlink()
        self.assertEqual(builder.worker_relocation(repo, source, build, receipt, configuration), [])
        self.assertFalse((build.parent / "worker-source-promotion-original").exists())

    def test_unknown_relocation_is_refused_before_snapshot(self):
        repo, source, build, configuration, values = self.relocation_case()
        for key, value in (("CMAKE_HOME_DIRECTORY", repo / "unknown-source"),
                           ("CMAKE_PROJECT_NAME", "OtherProject"),
                           ("CMAKE_CACHEFILE_DIR", build.parent / "another-worker"),
                           ("CMAKE_HOME_DIRECTORY", "")):
            with self.subTest(key=key, value=str(value)):
                self.write_cache(build, {**values, key: value})
                before, receipt = snapshot(build), {}
                with self.assertRaisesRegex(RuntimeError, "Unrecognized CMake worker source relocation"):
                    builder.worker_relocation(repo, source, build, receipt, configuration)
                self.assertEqual(snapshot(build), before)
                self.assertEqual(receipt, {})
                self.assertFalse((build.parent / "worker-source-promotion-original").exists())

    def test_host_configuration_change_is_refused_before_snapshot(self):
        repo, source, build, configuration, values = self.relocation_case()
        for key in configuration:
            with self.subTest(key=key):
                self.write_cache(build, {**values, key: repo / "other-tool"})
                receipt = {}
                with self.assertRaisesRegex(RuntimeError, "change its selected configuration: " + key):
                    builder.worker_relocation(repo, source, build, receipt, configuration)
                self.assertEqual(receipt, {})
                self.assertFalse((build.parent / "worker-source-promotion-original").exists())

    def test_android_configuration_is_retained_and_mismatches_refuse(self):
        repo, source, build, configuration, values = self.relocation_case(android=True)
        for key in configuration:
            with self.subTest(key=key):
                self.write_cache(build, {**values, key: "different"})
                with self.assertRaisesRegex(RuntimeError, "change its selected configuration: " + key):
                    builder.worker_relocation(repo, source, build, {}, configuration)
                self.assertFalse((build.parent / "worker-source-promotion-original").exists())
        self.write_cache(build, values)
        receipt = {}
        self.assertEqual(builder.worker_relocation(repo, source, build, receipt, configuration), ["--fresh"])
        self.assertEqual(receipt["workerSourceRelocation"]["verifiedConfiguration"],
                         {key: str(value) for key, value in configuration.items()})

    def test_changed_prior_preservation_is_refused_without_overwrite(self):
        repo, source, build, configuration, _values = self.relocation_case()
        builder.worker_relocation(repo, source, build, {}, configuration)
        saved = build.parent / "worker-source-promotion-original/CMakeCache.txt"
        saved.write_bytes(b"retained mismatched evidence")
        before = snapshot(build)
        with self.assertRaisesRegex(RuntimeError, "Prior CMake relocation evidence differs"):
            builder.worker_relocation(repo, source, build, {}, configuration)
        self.assertEqual(saved.read_bytes(), b"retained mismatched evidence")
        self.assertEqual(snapshot(build), before)

    def test_incomplete_preservation_copy_never_grants_refresh(self):
        repo, source, build, configuration, _values = self.relocation_case()
        before, receipt = snapshot(build), {}
        def incomplete_copy(_source, destination):
            destination.write(b"synthetic truncated copy")
        with mock.patch.object(builder.shutil, "copyfileobj", side_effect=incomplete_copy):
            with self.assertRaisesRegex(RuntimeError, "Preserved CMake metadata differs"):
                builder.worker_relocation(repo, source, build, receipt, configuration)
        self.assertEqual(snapshot(build), before)
        self.assertEqual(receipt, {})
        self.assertEqual((build.parent / "worker-source-promotion-original/CMakeCache.txt").read_bytes(),
                         b"synthetic truncated copy")

    def test_source_root_explicit_and_empty_default_do_not_search_or_create(self):
        repo, output = self.root / "repo", self.root / "output"
        chosen, why = builder.select_source_root(None, repo, output, {})
        self.assertEqual((chosen, why), (repo / "build/native/render/sources", "default"))
        self.assertFalse(repo.exists())
        self.write_cache(output / "expat", {"CMAKE_HOME_DIRECTORY": "unrecognized"})
        explicit = self.root / "chosen-cache"
        self.assertEqual(builder.select_source_root(explicit, repo, output, {}),
                         (explicit.resolve(), "explicit"))
        self.assertFalse(explicit.exists())

    def test_source_root_reuses_exact_expat_cache_then_verifies_synthetic_pin(self):
        repo, output, shared = self.root / "repo", self.root / "output", self.root / "shared"
        payload = archive_bytes([("source.h", "file", b"owned expat stand-in", 0o644)], root="expat-2.8.5")
        item = component(payload, "expat-2.8.5.tar.gz")
        selected = {"Expat-2.8.5": item}
        shared.mkdir()
        (shared / item["source"]["file"]).write_bytes(payload)
        expat_build = output / "expat"
        self.write_cache(expat_build, {"CMAKE_HOME_DIRECTORY": shared / "expat-2.8.5",
                                      "CMAKE_CACHEFILE_DIR": expat_build})
        before = snapshot(output)
        root, reason = builder.select_source_root(None, repo, output, selected)
        self.assertEqual((root, reason), (shared, "existing-expat-configuration"))
        self.assertEqual(snapshot(output), before)
        builder.materialize_sources(root, selected, offline=True)
        self.assertEqual((shared / "expat-2.8.5/source.h").read_bytes(), b"owned expat stand-in")
        self.urlopen.assert_not_called()

    def test_unknown_expat_cache_refuses_implicit_root_selection(self):
        repo, output = self.root / "repo", self.root / "output"
        build = output / "expat"
        selected = {"Expat-2.8.5": {"source": {"file": "expat-2.8.5.tar.gz"}}}
        values = {"CMAKE_HOME_DIRECTORY": self.root / "shared/expat-2.8.5", "CMAKE_CACHEFILE_DIR": build}
        for key, value in (("CMAKE_HOME_DIRECTORY", self.root / "wrong-name"),
                           ("CMAKE_CACHEFILE_DIR", output / "wrong-build"),
                           ("CMAKE_HOME_DIRECTORY", "")):
            with self.subTest(key=key):
                self.write_cache(build, {**values, key: value})
                before = snapshot(output)
                with self.assertRaisesRegex(RuntimeError, "needs explicit reconciliation"):
                    builder.select_source_root(None, repo, output, selected)
                self.assertEqual(snapshot(output), before)

    def test_main_relocation_mismatch_stops_before_any_tool_dispatch(self):
        repo, source, build, _configuration, values = self.relocation_case()
        for name in (*builder.WORKER_INPUTS, "dot_main.cc"):
            (source / name).write_text("owned synthetic input; never execute\n")
        selected = []
        for name, version in (("Graphviz", "16.1.0"), ("Expat", "2.8.5")):
            root_name = name.lower() + "-" + version
            payload = archive_bytes([("source.txt", "file", b"owned synthetic source", 0o644)], root=root_name)
            item = component(payload, root_name + ".tar.gz")
            item["id"] = name + "-" + version
            selected.append(item)
            (self.sources / item["source"]["file"]).write_bytes(payload)
        closure = repo / "third_party/diagram-source-closure.json"
        closure.parent.mkdir()
        closure.write_text(json.dumps({"components": selected}))
        values["CMAKE_C_COMPILER"] = repo / "tools/previous-cc"
        self.write_cache(build, values)
        retained = {name: snapshot(build.parent / name) for name in ("graphviz", "expat")}
        args = [str(BUILDER_PATH), "host", "--repo-root", str(repo),
                "--worker-source", str(source), "--source-root", str(self.sources),
                "--output", str(build.parent.parent), "--offline", "--evaluation-executable"]
        with mock.patch.object(sys, "argv", args), \
             mock.patch.dict(builder.os.environ, {"CC": "cc", "CXX": "cxx"}), \
             mock.patch.object(builder, "resolve_tool", side_effect=lambda name: str(repo / "tools" / Path(name).name)):
            with self.assertRaises(BaseExceptionGroup) as caught:
                builder.main()
        self.assertTrue(any(isinstance(error, RuntimeError) and
                            "change its selected configuration: CMAKE_C_COMPILER" in str(error)
                            for error in caught.exception.exceptions), repr(caught.exception))
        self.assert_no_tools()
        self.urlopen.assert_not_called()
        self.assertFalse((build.parent / "worker-source-promotion-original").exists())
        for name, before in retained.items():
            self.assertEqual(snapshot(build.parent / name), before)
        receipt = json.loads((build.parent / "build-current.json").read_text())
        self.assertEqual(receipt["status"], "failed")
        self.assertEqual(receipt["commands"], [])
        self.assertFalse(receipt["workerExecuted"])


if __name__ == "__main__":
    print("Builder source SHA256:", hashlib.sha256(BUILDER_PATH.read_bytes()).hexdigest(), flush=True)
    unittest.main(verbosity=2)
