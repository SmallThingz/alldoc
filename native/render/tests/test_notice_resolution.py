"""Notice selection follows target build edges without losing source identity."""
from pathlib import Path
import copy
import json
import runpy
import unittest
from unittest.mock import patch


COLLECTOR = Path(__file__).resolve().parents[3] / "native/collect_render_notices.py"
RESOLVE = runpy.run_path(str(COLLECTOR))["resolve"]
TARGETS = RESOLVE.__globals__["TARGETS"]


def metadata(display=False):
    root_id, reader_id, writer_id = "path:root", "registry:reader", "registry:writer"
    def package(name, identity):
        return {"id": identity, "name": name, "version": "1.0.0", "source": "registry:test"}
    def edge(name, identity):
        return {"name": name, "pkg": identity, "dep_kinds": [{"kind": None, "target": None}]}
    reader = package("reader", reader_id)
    reader["features"] = {"parse": [], "std": ["writer?/std"], "display": ["dep:writer"]}
    reader["dependencies"] = [{"name": "writer", "optional": True, "uses_default_features": False}]
    return {"packages": [package("root", root_id), reader, package("writer", writer_id)],
            "resolve": {"root": root_id, "nodes": [
                {"id": root_id, "features": [], "deps": [edge("reader", reader_id)]},
                {"id": reader_id, "features": ["parse", "std"] + (["display"] if display else []),
                 "deps": [edge("writer", writer_id)]},
                {"id": writer_id, "features": ["alloc", "std"], "deps": []}]}}


def tree(*names):
    return "".join(f"{name} v1.0.0\n" for name in names).encode()


class NoticeResolutionTests(unittest.TestCase):
    def resolve(self, graphs, trees):
        calls = []
        def run(argv, cwd):
            self.assertIn("--locked", argv)
            self.assertIn("--offline", argv)
            if argv[1] == "metadata":
                target = argv[argv.index("--filter-platform") + 1]
                calls.append(("metadata", target))
                return json.dumps(graphs[target]).encode()
            self.assertEqual(argv[1], "tree")
            self.assertEqual(argv[argv.index("--edges") + 1], "normal,build")
            target = argv[argv.index("--target") + 1]
            calls.append(("tree", target))
            return trees[target]
        with patch.dict(RESOLVE.__globals__, {"run": run}):
            result = RESOLVE(Path("/source"))
        self.assertEqual(calls, [(kind, target) for target in TARGETS for kind in ("metadata", "tree")])
        return result

    def test_inactive_weak_optional_is_recorded_but_not_selected_for_either_abi(self):
        packages, targets, evidence = self.resolve(
            {target: metadata() for target in TARGETS},
            {target: tree("root", "reader") for target in TARGETS})
        self.assertEqual(set(packages), {("root", "1.0.0"), ("reader", "1.0.0")})
        for target in TARGETS:
            self.assertEqual(targets[target], ["reader@1.0.0", "root@1.0.0"])
            self.assertFalse(evidence[target]["nonDevMetadataMatchesCargoTree"])
            self.assertEqual([p["id"] for p in evidence[target]["metadataOnlyPackages"]], ["registry:writer"])
            self.assertTrue(evidence[target]["allTreePackagesHaveMetadata"])

    def test_active_optional_stays_selected_on_its_abi_and_in_notice_union(self):
        left, right = TARGETS
        packages, targets, evidence = self.resolve(
            {left: metadata(), right: metadata(display=True)},
            {left: tree("root", "reader"), right: tree("root", "reader", "writer")})
        self.assertIn(("writer", "1.0.0"), packages)
        self.assertNotIn("writer@1.0.0", targets[left])
        self.assertIn("writer@1.0.0", targets[right])
        self.assertEqual(evidence[right]["metadataOnlyPackages"], [])
        self.assertTrue(evidence[right]["nonDevMetadataMatchesCargoTree"])

    def test_tree_only_package_without_metadata_remains_an_error(self):
        with self.assertRaisesRegex(RuntimeError, "packages missing from metadata"):
            self.resolve({target: metadata() for target in TARGETS},
                         {target: tree("root", "reader", "unknown") for target in TARGETS})

    def test_distinct_sources_with_the_same_name_and_version_remain_an_error(self):
        graph = metadata()
        duplicate = copy.deepcopy(graph["packages"][1])
        duplicate.update(id="other:reader", source="registry:other")
        graph["packages"].append(duplicate)
        graph["resolve"]["nodes"].append({"id": "other:reader", "features": [], "deps": []})
        graph["resolve"]["nodes"][0]["deps"].append(
            {"name": "other_reader", "pkg": "other:reader", "dep_kinds": [{"kind": None, "target": None}]})
        with self.assertRaisesRegex(RuntimeError, "Ambiguous package name/version"):
            self.resolve({target: graph for target in TARGETS},
                         {target: tree("root", "reader") for target in TARGETS})

    def test_targets_cannot_merge_different_sources_under_one_notice_key(self):
        left, right = TARGETS
        changed = metadata()
        for package in changed["packages"]:
            if package["id"] == "registry:reader":
                package.update(id="other:reader", source="registry:other")
        for node in changed["resolve"]["nodes"]:
            if node["id"] == "registry:reader":
                node["id"] = "other:reader"
            for edge in node["deps"]:
                if edge["pkg"] == "registry:reader":
                    edge["pkg"] = "other:reader"
        with self.assertRaisesRegex(RuntimeError, "Conflicting package identities across targets"):
            self.resolve({left: metadata(), right: changed},
                         {target: tree("root", "reader") for target in TARGETS})

    def test_tree_cannot_silently_omit_the_selected_root(self):
        with self.assertRaisesRegex(RuntimeError, "omitted the selected root"):
            self.resolve({target: metadata() for target in TARGETS},
                         {target: tree("reader") for target in TARGETS})


if __name__ == "__main__":
    unittest.main()
