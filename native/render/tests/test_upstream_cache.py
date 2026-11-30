"""A reused source cache must retain the normal pin and clean-tree checks."""
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location("upstream_cache_builder", ROOT / "native/render/build.py")
BUILDER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(BUILDER)


class UpstreamCacheTests(unittest.TestCase):
    def test_cli_defaults_to_repository_upstream(self):
        with patch("sys.argv", ["build.py"]):
            args, _ = BUILDER.parse_args()
        self.assertEqual(args.upstream_root, Path("upstream"))

    def test_cli_accepts_existing_cache_path(self):
        with patch("sys.argv", ["build.py", "--upstream-root", "/owned/cache/upstream"]):
            args, _ = BUILDER.parse_args()
        self.assertEqual(args.upstream_root, Path("/owned/cache/upstream"))

    def check_rejected_cache(self, revision, status, error):
        with tempfile.TemporaryDirectory(dir=ROOT / ".tmp") as directory:
            base = Path(directory)
            (base / "projection.json").write_text(
                '{"wordcraft":{"commit":"expected","patched":[],"added":[]}}'
            )
            cache = base / "reused-upstream"
            replies = [revision, status]
            with patch.object(BUILDER, "BASE", base), patch.object(
                BUILDER.subprocess, "check_output", side_effect=replies
            ) as git:
                with self.assertRaisesRegex(RuntimeError, error):
                    BUILDER.prepare(cache)
            for call in git.call_args_list:
                self.assertEqual(call.args[0][:3], ["git", "-C", str(cache / "wordcraft")])
            self.assertEqual(list((base / "vendor").iterdir()), [])

    def test_reused_cache_with_wrong_revision_is_rejected(self):
        self.check_rejected_cache("different\n", "", "pin changed")

    def test_reused_cache_with_local_changes_is_rejected(self):
        self.check_rejected_cache("expected\n", " M src/lib.rs\n", "must be clean")


if __name__ == "__main__":
    unittest.main()
