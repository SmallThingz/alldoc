#!/usr/bin/env python3
"""Collect exact-source Android renderer notices without building or networking.

Example (writes only under --output):
  python native/collect_render_notices.py --root . --output .tmp/render-notices
A staged root may use --projection, --provenance-root and --source-fence.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import tarfile
import tomllib

I18N_NOTICE_REV = '1e515422afdda2f317af430c1f9d68a5f83935b4'
I18N_PATTERN_NOTICES = [('language-data/de/hyphenation.pat', '374ad1ce3263f8a2791ec070ef9b516c532dae64456f3fb656e617e8ae53a9d3', '11a8104dffebf7b6178a94f41fd36ba1e7ab8ae9a78828cd723293b67dc6d4ef', 2841), ('language-data/pl/hyphenation.pat', '83ddbbd21bc06a44bc4f4a4c49c38782e809cff5f026b764c044daa29e818843', '79306ff1d6bf6f186b91238e422c9e5ebae0f841b050f166ec558b48555b3e86', 3548), ('language-data/pt/hyphenation.pat', 'c110a39e501db372d1d755e1c64464321a2efa7d8e9617f66001000389b941f2', 'b97287be8d51f6de6c1f007f18741d574ea1adce4c4084ff7c4fc4917312bcb4', 3278), ('language-data/it/hyphenation.pat', '6ce56ed6ed2ca7c0688838e366e6595e0429f984f4fc6e96ec045cebb1e76a47', 'a0b140b91a8599bdeffc4af2dea64c6d95baf19c8b2528fec7541e2772f23c24', 3251), ('language-data/en-us/hyphenation.pat', '0ad447633731c6c9faaf02ac1b327934eaac8aab23f658624d6c67ffe44b88b8', 'b7f21f4cc4e36d9f42ac3a187b9603cfef83d542f54cb2a0d39fe5aee1df8527', 340)]

TARGETS = ("aarch64-linux-android", "x86_64-linux-android")
REGISTRY = "registry+https://github.com/rust-lang/crates.io-index"
# These published subcrates omit repository notices. Root licenses are pinned to
# packaged VCS revisions; referenced third-party texts retain their own sources.
SUPPLEMENTS = {
    ("alloc-stdlib", "0.2.4"): {
        "revision": "ae42d22078b98549e987d2f03d12df7b984fde47",
        "license": "BSD-3-Clause",
        "file": "alloc-stdlib-0.2.4-LICENSE",
        "sha256": "c0c56f26d9c051cac4d200c34c84e7ae9aaa853e01a982a1df08b09931e518ae",
        "source": "https://raw.githubusercontent.com/dropbox/rust-alloc-no-stdlib/ae42d22078b98549e987d2f03d12df7b984fde47/LICENSE",
    },
    ("wuff", "0.2.9"): {
        "revision": "78e67f52713c0a2c36bd083fea18ba029565c9ec",
        "license": "MIT",
        "file": "wuff-0.2.9-LICENSE",
        "sha256": "4b373ba4395e35d44ba1f41202c179b57ca3c5ba5e4a1aaafa1547aede7e1eb7",
        "source": "https://raw.githubusercontent.com/nicoburns/wuff/78e67f52713c0a2c36bd083fea18ba029565c9ec/LICENSE",
    },
}
RATEX_REVISION = "9085bdd60c67d5fa1efeb1f46e9b3dcebebf7e54"
RATEX_SOURCE = "https://raw.githubusercontent.com/erweixin/RaTeX/" + RATEX_REVISION + "/"
RATEX_SUPPLEMENT = {
    "revision": RATEX_REVISION,
    "license": "MIT",
    "file": "ratex-0.1.16-LICENSE",
    "sha256": "f65e10eaa978c50a58c5e792110b4be5014b865edcb2ade49076bfcc98fa92b0",
    "source": RATEX_SOURCE + "LICENSE",
    "noticeBasis": "Published code subcrates omit repository notices. Original repository and source-referenced third-party texts are retained. Embedded KaTeX font binaries are attributed separately by ratex-katex-fonts and its packaged FONT_NOTICE.txt/OFL.txt; external/system Unicode font discovery does not imply bundled fallback font files. The omitted metrics-generator input prevents identifying its exact KaTeX generation version.",
    "additionalNotices": [
        {"file": "ratex-0.1.16-THIRD_PARTY_NOTICES.txt", "sourcePath": "repository:THIRD_PARTY_NOTICES.txt",
         "sha256": "e3cf753ddd8012543a3297b62b4cf5450db1d5a3ae7ddd7afae593db927c2980", "source": RATEX_SOURCE + "THIRD_PARTY_NOTICES.txt"},
        {"file": "ratex-0.1.16-KaTeX-fonts-NOTICE.txt", "sourcePath": "repository:licenses/KaTeX-fonts-NOTICE.txt",
         "sha256": "d6a72bca243df26026696902d865dc3b099222d1da50559fe9e60a3f19973833", "source": RATEX_SOURCE + "licenses/KaTeX-fonts-NOTICE.txt"},
        {"file": "ratex-0.1.16-SIL-OFL-1.1.txt", "sourcePath": "repository:licenses/SIL-OFL-1.1.txt",
         "sha256": "8eea8287e5876b539670cadb82e99f9a7afddec6f6730811be1daf25d2e9bcfd", "source": RATEX_SOURCE + "licenses/SIL-OFL-1.1.txt"},
        {"file": "ratex-0.1.16-KaTeX-LICENSE", "sourcePath": "KaTeX:LICENSE",
         "sha256": "766ccc1f306c885aa45542a9846bbd0a505b27a0374f146778171c2254ce18e3",
         "source": "https://raw.githubusercontent.com/KaTeX/KaTeX/90de97946bb60aa82108d6dbb217cf10602d8709/LICENSE"},
        {"file": "ratex-0.1.16-mhchem-NOTICE", "sourcePath": "repository:tools/mhchem_reference.js:1-44",
         "sha256": "4d12246782ec803c0563b2f12ee0de3f6b953622a80923264a4da95e0d60d5db", "source": RATEX_SOURCE + "tools/mhchem_reference.js",
         "sourceFileSha256": "2e59e02033d60c110e5ba70a42f9259c8597bb19dbd03c542e2e5860394376fd", "sourceLines": [1, 44]},
        {"file": "ratex-0.1.16-mhchem-LICENSE-APACHE", "sourcePath": "Apache:LICENSE-2.0.txt",
         "sha256": "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30", "source": "https://www.apache.org/licenses/LICENSE-2.0.txt"},
    ],
}
for _ratex_crate in ("ratex-font", "ratex-layout", "ratex-lexer", "ratex-parser", "ratex-types",
                     "ratex-font-loader", "ratex-svg", "ratex-unicode-font"):
    SUPPLEMENTS[(_ratex_crate, "0.1.16")] = RATEX_SUPPLEMENT
NOTICE_NAME = re.compile(r"license|licence|copyright|copying|notice|authors|unlicense|attribution", re.I)
FONT_NOTICES = {"ofl.txt", "ufl.txt", "hack-regular.txt", "egui-icons.txt"}
NON_RUNTIME = {"tests", "test", "benches", "examples", "docs", ".github"}
HEADER = """AllDoc native renderer - current third-party notices

WordCraft, DeckCraft and GridCraft selected code uses the MIT option where dual-licensed.
Original upstream notices are retained in full; their asset lists can describe assets not shipped by AllDoc.
Merman local packages retain their declared licenses and source-specific attributions.
Font-specific licenses follow. System fonts are read from Android, not bundled.
ZFM-derived adapter provenance and its unresolved upstream license declarations remain documented in NOTICE.
Identical full license texts are grouped under their attribution filenames.

"""


def digest(data):
    return hashlib.sha256(data).hexdigest()


def json_bytes(value):
    return (json.dumps(value, indent=2, ensure_ascii=True) + "\n").encode()


def notice_path(path):
    path = PurePosixPath(path)
    return not NON_RUNTIME.intersection(path.parts[:-1]) and (
        NOTICE_NAME.search(path.name) is not None or path.name.lower() in FONT_NOTICES or
        path.name.upper().startswith("OFL-"))


def run(args, cwd):
    return subprocess.check_output(args, cwd=cwd)


def verified_crate_files(cargo_home, name, version, checksum):
    data = None
    for path in sorted((cargo_home / "registry/cache").glob(f"*/{name}-{version}.crate")):
        candidate = path.read_bytes()
        if digest(candidate) == checksum:
            data = candidate
            break
    if data is None:
        raise RuntimeError(f"Missing checksum-verified archive: {name} {version}")
    files = {}
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as archive:
        for entry in archive:
            parts = PurePosixPath(entry.name).parts
            if (not entry.isfile() or len(parts) < 2 or parts[0] != f"{name}-{version}"
                    or ".." in parts):
                continue
            relative = "/".join(parts[1:])
            if relative in files:
                raise RuntimeError(f"Duplicate archive entry: {entry.name}")
            files[relative] = archive.extractfile(entry).read()
    return data, files


def verify_fence(root, fence):
    if fence is None:
        return
    for name, expected in json.loads(fence.read_bytes())["files"].items():
        if digest((root / name).read_bytes()) != expected:
            raise RuntimeError(f"Source fence mismatch: {name}")


def verify_projection(root, projection):
    for name, component in sorted(projection.items()):
        directory = root / "native/render/vendor" / name
        declared = set(component["files"])
        actual = {path.relative_to(directory).as_posix() for path in directory.rglob("*") if path.is_file()}
        if len(declared) != len(component["files"]):
            raise RuntimeError(f"Duplicate projected file declaration: {name}")
        if declared != actual:
            raise RuntimeError(f"Projected file set mismatch for {name}: "
                               f"declared-only={sorted(declared - actual)}; source-only={sorted(actual - declared)}")


def source_snapshot(root):
    # Bind metadata, current local code/assets and manifests, excluding build output.
    base = root / "native/render"
    config = root / ".cargo/config.toml"
    if not config.is_file():
        raise RuntimeError("Missing pinned proof-data Cargo configuration")
    return {str(p.relative_to(root)): digest(p.read_bytes())
            for directory in (base / "core/src", base / "vendor")
            for p in sorted(directory.rglob("*"))
            if p.is_file() and not {"target", ".git", "__pycache__"}.intersection(p.relative_to(directory).parts)} | {
                str(p.relative_to(root)): digest(p.read_bytes())
                for p in (base / "core/Cargo.toml", base / "core/Cargo.lock", base / "core/build.rs", config)
                if p.exists()}


def resolve(root):
    manifest = root / "native/render/core/Cargo.toml"
    packages, targets, evidence = {}, {}, {}
    for target in TARGETS:
        metadata_bytes = run([
            "cargo", "metadata", "--locked", "--offline", "--manifest-path", str(manifest),
            "--format-version", "1", "--filter-platform", target], root)
        metadata = json.loads(metadata_bytes)
        nodes = {node["id"]: node for node in metadata["resolve"]["nodes"]}
        todo, seen = [metadata["resolve"]["root"]], set()
        while todo:
            key = todo.pop()
            if key in seen:
                continue
            seen.add(key)
            todo.extend(dep["pkg"] for dep in nodes[key]["deps"]
                        if any(kind["kind"] != "dev" for kind in dep["dep_kinds"]))
        selected = {(p["name"], p["version"]): p for p in metadata["packages"] if p["id"] in seen}
        if len(selected) != len(seen):
            raise RuntimeError("Ambiguous package name/version across distinct sources")
        # Metadata can retain optional dependency edges beyond this build's feature
        # selection. Cargo tree selects normal/build dependencies; metadata binds
        # their source identities. Preserve the difference as evidence, not notices.
        # https://doc.rust-lang.org/cargo/commands/cargo-tree.html#feature-unification
        tree = run([
            "cargo", "tree", "--locked", "--offline", "--manifest-path", str(manifest),
            "--target", target, "--edges", "normal,build", "--prefix", "none", "--format", "{p}"], root)
        tree_keys = set()
        for line in tree.decode().splitlines():
            match = re.match(r"^(\S+) v(\S+)(?: |$)", line)
            if not match:
                raise RuntimeError(f"Unexpected cargo tree output: {line}")
            tree_keys.add(match.groups())
        root_package = next(p for p in metadata["packages"] if p["id"] == metadata["resolve"]["root"])
        if (root_package["name"], root_package["version"]) not in tree_keys:
            raise RuntimeError(f"Cargo tree omitted the selected root for {target}")
        if tree_keys - selected.keys():
            raise RuntimeError(f"Cargo tree packages missing from metadata closure for {target}: "
                               f"{sorted(tree_keys - selected.keys())}")
        metadata_only = [selected[key] for key in sorted(selected.keys() - tree_keys)]
        selected = {key: selected[key] for key in sorted(tree_keys)}
        targets[target] = sorted(f"{name}@{version}" for name, version in selected)
        evidence[target] = {
            "packageCount": len(selected), "selection": "cargo tree --edges normal,build",
            "allTreePackagesHaveMetadata": True,
            "nonDevMetadataMatchesCargoTree": not metadata_only,
            "metadataOnlyPackages": [{key: package[key] for key in ("id", "name", "version", "source")}
                                     for package in metadata_only],
            "metadataSha256": digest(metadata_bytes), "treeSha256": digest(tree),
        }
        for key, package in selected.items():
            previous = packages.get(key)
            if previous is not None and previous["id"] != package["id"]:
                raise RuntimeError(f"Conflicting package identities across targets: {key}")
        packages.update(selected)
    return packages, targets, evidence


def merman_notice_sources(root, packages):
    # This finite map binds the maintained export outside the engine projection.
    # Root aggregate originals are guarded, but only selected package notices ship.
    map_name = "native/render/merman-notice-sources.json"
    map_bytes = (root / map_name).read_bytes()
    source_map = json.loads(map_bytes)
    if source_map["schema"] != 1:
        raise RuntimeError("Unsupported Merman notice-source schema")
    snapshots = {map_name: digest(map_bytes)}
    originals = {}

    def relative_path(value):
        relative = PurePosixPath(value)
        if relative.is_absolute() or ".." in relative.parts or relative.as_posix() != value:
            raise RuntimeError("Invalid Merman notice-source path: " + value)
        return relative

    export_relative = relative_path(source_map["exportRoot"])
    export_root = root / export_relative

    def capture(record, exported=False):
        relative = relative_path(record["path"])
        path = root / relative
        if path.resolve(strict=True) != path:
            raise RuntimeError("Merman notice source uses an indirect path: " + str(path))
        if exported:
            source_relative = relative.relative_to(export_relative).as_posix()
            expected = {key: record[key] for key in ("sha256", "bytes")}
            if export["exportFiles"].get(source_relative) != expected:
                raise RuntimeError("Merman notice source differs from retained export: " + str(relative))
        data = path.read_bytes()
        if len(data) != record["bytes"] or digest(data) != record["sha256"]:
            raise RuntimeError("Merman notice source identity changed: " + str(relative))
        snapshots[str(relative)] = record["sha256"]
        originals[str(relative)] = data
        return data

    export = json.loads(capture(source_map["sourceExport"]))
    if export["commit"] != source_map["upstreamCommit"]:
        raise RuntimeError("Merman notice-source upstream identity changed")
    declared = {row["name"]: row for row in source_map["packages"]}
    if len(declared) != len(source_map["packages"]):
        raise RuntimeError("Duplicate Merman notice-source package")
    selected = {}
    for package in packages.values():
        if package["source"] is not None:
            if package["name"] in declared:
                raise RuntimeError("Selected Merman package is no longer local: " + package["name"])
            continue
        manifest = Path(package["manifest_path"]).resolve(strict=True)
        if not manifest.is_relative_to(export_root) and package["name"] not in declared:
            continue
        row = declared.get(package["name"])
        if (row is None or (package["version"], package["license"]) != (row["version"], row["license"])
                or manifest != root / relative_path(row["manifest"]["path"])):
            raise RuntimeError("Unmapped or changed selected Merman package: " + package["name"])
        capture(row["manifest"], exported=True)
        if not row["requiredLegalFiles"]:
            raise RuntimeError("Merman package has no required original notices: " + package["name"])
        for notice in row["requiredLegalFiles"]:
            capture(notice, exported=True)
        selected[(package["name"], package["version"])] = row
    for record in source_map["rootAggregate"]["legalFiles"] + source_map["rootAggregate"]["attributionMetadata"]:
        capture(record, exported=True)
    return source_map, selected, originals, snapshots


def static_native_notice_sources(root):
    # Explicit C/runtime link inputs are not Cargo dependency targets.
    map_path = root / "native/render/static-native-notice-sources.json"
    map_bytes = map_path.read_bytes()
    source_map = json.loads(map_bytes)
    if source_map["schema"] != 1:
        raise RuntimeError("Unsupported static-native notice-source schema")
    roots = {"project": root, "ndk": Path(source_map["ndkRoot"])}
    snapshots = {str(map_path): digest(map_bytes)}
    originals = {}

    def capture(record):
        relative = PurePosixPath(record["path"])
        if relative.is_absolute() or ".." in relative.parts or str(relative) != record["path"]:
            raise RuntimeError("Invalid static-native notice-source path")
        path = roots[record["root"]] / relative
        if not path.is_absolute() or path.resolve(strict=True) != path:
            raise RuntimeError("Indirect static-native notice source: " + str(path))
        data = path.read_bytes()
        if len(data) != record["bytes"] or digest(data) != record["sha256"]:
            raise RuntimeError("Static-native notice source identity changed: " + str(path))
        if str(path) in snapshots and snapshots[str(path)] != record["sha256"]:
            raise RuntimeError("Conflicting static-native source identities: " + str(path))
        snapshots[str(path)] = record["sha256"]
        return data

    recipe = json.loads(capture(source_map["recipe"]))
    for record in source_map["sourceMetadata"]:
        capture(record)
    architecture = recipe["architectures"][source_map["recipeArchitecture"]]
    arguments = architecture["explicitCargoNativeLinkArguments"]
    actual = {arg for arg in arguments if arg.endswith(".a") and arg != architecture["backendArchive"]}
    declared = [path for component in source_map["components"] for path in component["linkInputs"]]
    if len(set(declared)) != len(declared) or set(declared) != actual:
        raise RuntimeError("Unmapped or changed explicit static-native archive inputs")
    if (source_map["excludedFirstPartyArchive"] != architecture["backendArchive"]
            or source_map["unresolvedLibrarySearchArguments"] != [arg for arg in arguments if arg.startswith("-l")]
            or source_map["dynamicLibraryArguments"] != [arg for arg in arguments if arg.endswith(".so")]):
        raise RuntimeError("Static-native recipe input classification changed")
    names = [(component["name"], component["version"]) for component in source_map["components"]]
    if len(set(names)) != len(names):
        raise RuntimeError("Duplicate static-native notice component")
    for component in source_map["components"]:
        if not component["notices"] or not component["linkInputs"]:
            raise RuntimeError("Static-native component lacks input or notice attribution")
        for notice in component["notices"]:
            data = capture(notice["source"])
            if "byteRange" in notice:
                span = notice["byteRange"]
                if not 0 <= span["start"] < span["end"] <= len(data):
                    raise RuntimeError("Invalid static-native original notice section")
                data = data[span["start"]:span["end"]]
                if len(data) != span["bytes"] or digest(data) != span["sha256"]:
                    raise RuntimeError("Static-native original notice section changed")
            key = (component["name"], component["version"], notice["suffix"])
            if key in originals:
                raise RuntimeError("Duplicate static-native notice heading")
            originals[key] = data
    return source_map, originals, snapshots


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", required=True, type=Path, help="source checkout/candidate root")
    parser.add_argument("--output", required=True, type=Path, help="private generated tree (never the source root)")
    parser.add_argument("--projection", type=Path, help="engine map; defaults to ROOT/native/render/projection.json")
    parser.add_argument("--provenance-root", type=Path, help="checkout containing historical provenance and upstream git objects")
    parser.add_argument("--upstream-notices", type=Path, help="checksum-pinned supplemental upstream files")
    parser.add_argument("--source-fence", type=Path, help="optional immutable candidate files/hash JSON")
    args = parser.parse_args()
    root, output = args.root.resolve(), args.output.resolve()
    if root == output or root.is_relative_to(output):
        parser.error("--output must be separate from and must not contain the source root")
    provenance_root = (args.provenance_root or root).resolve()
    projection_path = args.projection or root / "native/render/projection.json"
    supplement_root = args.upstream_notices or root / "native/render/upstream-notices"
    projection_data = projection_path.read_bytes()
    projection = json.loads(projection_data)
    verify_projection(root, projection)
    verify_fence(root, args.source_fence)
    before = source_snapshot(root)
    packages, targets, resolution = resolve(root)
    merman_sources, merman_selected, merman_originals, merman_before = merman_notice_sources(root, packages)
    static_sources, static_originals, static_before = static_native_notice_sources(root)
    locked = {(p["name"], p["version"]): p for p in tomllib.loads(
        (root / "native/render/core/Cargo.lock").read_text())["package"]}
    cargo_home = Path(os.environ.get("CARGO_HOME", Path.home() / ".cargo"))
    generated, notice_hashes, crates, components, local, fonts, missing = {}, {}, [], [], [], [], []
    notice_aliases = {}

    def add_notice(filename, data, source_path, reuse=False):
        data.decode("utf-8")
        path = "native/render/notices/" + filename
        sha256 = digest(data)
        if path in notice_aliases:
            alias = notice_aliases[path]
            if alias["sha256"] != sha256 or generated[alias["file"]] != data:
                raise RuntimeError(f"Notice attribution collision: {path}")
            return {"file": alias["file"], "sha256": sha256,
                    "sourcePath": source_path, "logicalFile": path}
        if path in generated and generated[path] != data:
            raise RuntimeError(f"Notice filename collision: {path}")
        physical = path
        if reuse and path not in generated:
            for existing, expected in notice_hashes.items():
                if expected == sha256 and generated[existing] == data:
                    physical = existing
                    break
        if physical == path:
            generated[path] = data
            notice_hashes[path] = sha256
        result = {"file": physical, "sha256": sha256, "sourcePath": source_path}
        if reuse:
            notice_aliases[path] = {"file": physical, "sha256": sha256}
            result["logicalFile"] = path
        return result

    for (name, version), package in sorted(packages.items()):
        package_targets = [t for t in TARGETS if f"{name}@{version}" in targets[t]]
        if package["source"] is None:
            path = Path(package["manifest_path"]).resolve()
            local.append({"name": name, "version": version, "manifest": str(path.relative_to(root)),
                          "sha256": digest(path.read_bytes()), "targets": package_targets})
            continue
        lock = locked[(name, version)]
        if lock.get("source") != REGISTRY or package["source"] != REGISTRY:
            raise RuntimeError(f"Unreviewed non-crates.io source: {name} {version}")
        data, files = verified_crate_files(cargo_home, name, version, lock["checksum"])
        item = {"crate": name, "version": version, "file": f"{name}-{version}.crate",
                "crate_sha256": lock["checksum"], "bytes": len(data),
                "source": f"https://static.crates.io/crates/{name}/{name}-{version}.crate",
                "license": package["license"], "notices": [], "targets": package_targets}
        manifest_data = files["Cargo.toml.orig"]
        original = tomllib.loads(manifest_data.decode())
        archived_package = tomllib.loads(files["Cargo.toml"].decode())["package"]
        if (archived_package["name"], archived_package["version"], archived_package.get("license")) != (name, version, package["license"]):
            raise RuntimeError(f"Metadata differs from verified package manifest: {name} {version}")
        vcs = json.loads(files.get(".cargo_vcs_info.json", b"{}"))
        item["revision"] = vcs.get("git", {}).get("sha1")
        item["manifestSha256"] = digest(manifest_data)
        for path, data in sorted(files.items()):
            if notice_path(path) or path == archived_package.get("license-file"):
                item["notices"].append(add_notice(f"{name}-{version}-" + path.replace("/", "_"), data, path))
        if not item["notices"]:
            supplement = SUPPLEMENTS.get((name, version))
            if (supplement and item["revision"] == supplement["revision"] and package["license"] == supplement["license"]
                    and (supplement_root / supplement["file"]).is_file()):
                data = (supplement_root / supplement["file"]).read_bytes()
                if digest(data) != supplement["sha256"]:
                    raise RuntimeError(f"Supplement checksum mismatch: {name} {version}")
                item["notices"].append(add_notice(supplement["file"], data, "repository:LICENSE"))
                item["noticeBasis"] = supplement.get("noticeBasis", "Published subcrate omits repository-root license; original file from exact packaged VCS revision.")
                item["noticeSource"] = supplement["source"]
                generated["native/render/upstream-notices/" + supplement["file"]] = data
                for extra in supplement.get("additionalNotices", []):
                    data = (supplement_root / extra["file"]).read_bytes()
                    if digest(data) != extra["sha256"]:
                        raise RuntimeError(f"Supplement checksum mismatch: {extra['file']}")
                    notice = add_notice(extra["file"], data, extra["sourcePath"])
                    notice.update({key: extra[key] for key in ("source", "sourceFileSha256", "sourceLines") if key in extra})
                    item["notices"].append(notice)
                    generated["native/render/upstream-notices/" + extra["file"]] = data
            else:
                missing.append({"crate": name, "version": version, "source": item["source"],
                                "crate_sha256": lock["checksum"], "license": package["license"],
                                "repository": package.get("repository"), "revision": item["revision"],
                                "manifestSha256": item["manifestSha256"],
                                "authors": original.get("package", {}).get("authors", [])})
        if (name, version) == ("ratex-katex-fonts", "0.1.16"):
            if item["revision"] != RATEX_SUPPLEMENT["revision"] or package["license"] != "MIT":
                raise RuntimeError("RaTeX embedded-font wrapper software identity changed")
            font_notices = {"fonts/FONT_NOTICE.txt": "752ba9eff7a281f5ad789528ea078b46149b10e72296625108c26a94695ad03e",
                            "fonts/OFL.txt": "f19c674290e5dc79f02e8efe16139ab56a06a7128876f5b1579ffd0db5bc897e"}
            if len(item["notices"]) != 2 or {n["sourcePath"]: n["sha256"] for n in item["notices"]} != font_notices:
                raise RuntimeError("RaTeX embedded-font original notices changed")
            code_license = (supplement_root / RATEX_SUPPLEMENT["file"]).read_bytes()
            if digest(code_license) != RATEX_SUPPLEMENT["sha256"]:
                raise RuntimeError("RaTeX embedded-font wrapper software license changed")
            code_notice = add_notice(f"{name}-{version}-LICENSE", code_license, "repository:LICENSE", reuse=True)
            code_notice.update(license="MIT", source=RATEX_SUPPLEMENT["source"],
                               noticeScope="Rust wrapper software; bundled font notices remain separate.")
            item["notices"].append(code_notice)
        if name == "epaint_default_fonts":
            font_source = root / "native/render/vendor/deckcraft/crates/fonts/src"
            if not any("UBUNTU_LIGHT" in p.read_text() for p in font_source.rglob("*.rs")):
                raise RuntimeError("Re-audit font usage: DeckCraft no longer references UBUNTU_LIGHT")
            data = files["fonts/Ubuntu-Light.ttf"]
            notice = next(n for n in item["notices"] if n["sourcePath"] == "fonts/UFL.txt")
            fonts.append({"component": f"{name}/Ubuntu-Light.ttf", "file": "crate:fonts/Ubuntu-Light.ttf",
                          "crate": name, "version": version, "embedded": True,
                          "embeddingBasis": "UBUNTU_LIGHT referenced by selected DeckCraft fonts source; binary embedding not asserted",
                          "bytes": len(data), "sha256": digest(data), "license": "Ubuntu-Font-1.0",
                          "notice": notice["file"], "notice_sha256": notice["sha256"]})
        crates.append(item)

    # A patched registry crate is local to Cargo, but its original notices are
    # still required. Bind them to both the declared projection and its archive.
    for directory_name, engine in sorted(projection.items()):
        if engine.get("kind") != "crate":
            continue
        selected = [p for p in local if (p["name"], p["version"]) == (engine["package"], engine["version"])]
        if not selected:
            continue
        if len(selected) != 1:
            raise RuntimeError(f"Ambiguous projected crate: {directory_name}")
        package = selected[0]
        declared_manifest = root / "native/render/vendor" / directory_name / "Cargo.toml"
        if (root / package["manifest"]).resolve(strict=True) != declared_manifest.resolve(strict=True):
            raise RuntimeError(f"Selected crate is outside its declared projection: {directory_name}")
        name, version = package["name"], package["version"]
        _, files = verified_crate_files(cargo_home, name, version, engine["sha256"])
        original = tomllib.loads(files["Cargo.toml"].decode())["package"]
        current = tomllib.loads((root / package["manifest"]).read_text())["package"]
        if (original["name"], original["version"], original.get("license")) != (name, version, current.get("license")):
            raise RuntimeError(f"Projected crate identity/license differs: {directory_name}")
        notices = []
        for relative in engine["files"]:
            if not notice_path(relative) and relative != original.get("license-file"):
                continue
            data = (root / "native/render/vendor" / directory_name / relative).read_bytes()
            if data != files.get(relative):
                raise RuntimeError(f"Projected notice differs from verified original: {directory_name}/{relative}")
            notices.append(add_notice(f"{name}-{version}-" + relative.replace("/", "_"), data, relative))
        if not notices:
            raise RuntimeError(f"Projected crate has no original notices: {directory_name}")
        package.update(license=original.get("license"), notices=notices,
                       noticeBasis="Locally patched crate projection; unchanged original notices from its checksum-verified registry archive.",
                       upstreamSource={"archive": f"https://static.crates.io/crates/{name}/{name}-{version}.crate",
                                       "sha256": engine["sha256"],
                                       "revision": json.loads(files.get(".cargo_vcs_info.json", b"{}")).get("git", {}).get("sha1")})

    for name, engine in sorted(projection.items()):
        if engine.get("kind", "git") != "git":
            continue
        directory = root / "native/render/vendor" / name
        item = {"component": "Storytold/" + name, "upstream": engine["url"], "commit": engine["commit"],
                "license": "MIT OR Apache-2.0 for selected code; assets have separate notices",
                "license_choice": "MIT for selected code; original Apache-2.0/MIT texts preserved; asset-specific licences retained",
                "notices": []}
        projected_files = set(engine["files"]) | set(engine.get("added", []))
        for path in sorted(directory.rglob("*")):
            relative = path.relative_to(directory).as_posix()
            if not path.is_file() or not notice_path(relative):
                continue
            if relative not in projected_files:
                raise RuntimeError(f"Notice missing from projection inventory: {name}/{relative}")
            data = path.read_bytes()
            if relative not in engine.get("added", []):
                upstream = run(["git", "-C", str(provenance_root / "upstream" / name),
                                "show", engine["commit"] + ":" + relative], root)
                if data != upstream:
                    if relative not in engine.get("patched", []):
                        raise RuntimeError(f"Undeclared projected notice patch: {name}/{relative}")
                    original = add_notice("storytold-" + name + "-upstream-" + relative.replace("/", "_"),
                                          upstream, engine["url"] + "/blob/" + engine["commit"] + "/" + relative)
                    original["sourceVerification"] = "Unmodified original at exact upstream Git commit"
                    item["notices"].append(original)
                    basis = "Current projected notice; declared patch to upstream; unmodified upstream original retained separately"
                else:
                    basis = "Exact upstream Git commit"
            else:
                # Added retained license files must match a verified resolved
                # registry notice byte-for-byte; no projection-authored substitutes.
                if digest(data) not in notice_hashes.values():
                    raise RuntimeError(f"Added notice lacks verified registry source: {name}/{relative}")
                basis = "Exact notice from checksum-verified resolved registry archive"
            # Avoid making a nested asset's version look like a crate version to
            # the existing LicenseCatalog filename parser.
            display_path = re.sub(r"-(?=\d+\.\d+)", "_", relative.replace("/", "_"))
            notice = add_notice("storytold-" + name + "-" + display_path, data,
                                "native/render/vendor/" + name + "/" + relative)
            notice["sourceVerification"] = basis
            item["notices"].append(notice)
        for required in engine.get("required_notices", ("ATTRIBUTION.md", "LICENSE-APACHE", "LICENSE-MIT", "NOTICE")):
            if not any(n["sourcePath"].endswith("/" + required) for n in item["notices"]):
                raise RuntimeError(f"Missing required engine notice: {name}/{required}")
        for path in sorted((directory / "assets/fonts").glob("*.ttf")):
            font_source = directory / "crates/fonts/src"
            if not any(path.name in p.read_text() and "include_bytes!" in p.read_text() for p in font_source.rglob("*.rs")):
                raise RuntimeError(f"Re-audit projected font embedding: {name}/{path.name}")
            family = path.name.split("-")[0]
            license_path = directory / "assets/fonts" / f"OFL-{family}.txt"
            notice = next(n for n in item["notices"] if n["sourcePath"].endswith("/" + license_path.name))
            data = path.read_bytes()
            fonts.append({"component": name + "/" + path.name, "file": str(path.relative_to(root)),
                          "embedded": True, "embeddingBasis": "Selected fonts source include_bytes; binary embedding not asserted",
                          "bytes": len(data), "sha256": digest(data), "license": "OFL-1.1",
                          "notice": notice["file"], "notice_sha256": notice["sha256"]})
        if name == "craft-i18n":
            if engine["commit"] != I18N_NOTICE_REV:
                raise RuntimeError("Re-audit language-data notices for the new pin")
            for relative, source_sha, header_sha, length in I18N_PATTERN_NOTICES:
                data = (directory / relative).read_bytes()
                upstream = run(["git", "-C", str(provenance_root / "upstream" / name), "show", engine["commit"] + ":" + relative], root)
                if data != upstream or digest(data) != source_sha or digest(data[:length]) != header_sha:
                    raise RuntimeError("Pattern notice identity changed: " + relative)
                notice = add_notice("storytold-craft-i18n-" + relative.replace("/", "_") + "-NOTICE", data[:length], relative + ":header")
                notice.update(sourceVerification="Original notice prefix at exact Git commit", sourceFileSha256=source_sha)
                item["notices"].append(notice)
        components.append(item)

    office_license = root / "native/render/vendor/office-fonts/LICENSE"
    office_path = "native/render/office-fonts/LICENSE"
    generated[office_path] = office_license.read_bytes()
    notice_hashes[office_path] = digest(generated[office_path])
    office_notice = {"file": office_path, "sha256": notice_hashes[office_path],
                     "sourcePath": str(office_license.relative_to(root))}
    for package in local:
        if package["name"] == "zfm-office-fonts":
            package["notices"] = [office_notice]
    for package in local:
        source = merman_selected.get((package["name"], package["version"]))
        if source is None:
            continue
        notices = []
        for record in source["requiredLegalFiles"]:
            relative = PurePosixPath(record["path"]).relative_to(PurePosixPath(source["manifest"]["path"]).parent)
            filename = package["name"] + "-" + package["version"] + "-" + str(relative).replace("/", "_")
            notice = add_notice(filename,
                                merman_originals[record["path"]], record["path"], reuse=True)
            notice["sourceVerification"] = "Pinned original legal file in retained maintained export"
            notices.append(notice)
        package.update(license=source["license"], notices=notices,
                       noticeBasis="Selected local package source attribution; not proof of linked artifact contents.",
                       upstreamSource={"commit": merman_sources["upstreamCommit"],
                                       "export": merman_sources["sourceExport"]})
    static_components = []
    for component in static_sources["components"]:
        notices = []
        for record in component["notices"]:
            key = (component["name"], component["version"], record["suffix"])
            source_path = record["source"]["root"] + ":" + record["source"]["path"]
            if "byteRange" in record:
                source_path += ":bytes[" + str(record["byteRange"]["start"]) + "," + str(record["byteRange"]["end"]) + ")"
            notice = add_notice("-".join(key), static_originals[key], source_path, reuse=True)
            notice["originalSource"] = record
            notices.append(notice)
        static_components.append({**component, "notices": notices})
    historical = provenance_root / "native/render/zfm-provenance.json"
    historical_bytes = historical.read_bytes()
    inventory = {"schema": 1,
                 "scope": "Locked Android cargo-tree-selected normal/build closure plus separately pinned explicit static recipe inputs and original legal sources; not proof of linked artifact contents.",
                 "targets": targets,
                 "inputs": {name: value for name, value in before.items() if name.endswith("Cargo.toml") or name in ("native/render/core/Cargo.lock", ".cargo/config.toml")} | {
                     "native/render/projection.json": digest(projection_data)} | merman_before | static_before,
                 "projectionSha256": digest(projection_data),
                 "sourceTreeSha256": digest(json_bytes(before | merman_before | static_before)),
                 "historicalProvenance": {"file": "native/render/zfm-provenance.json", "sha256": digest(historical_bytes),
                                          "scope": "Original ZFM adapter/core evidence; old engine pins are historical, not the current dependency inventory."},
                 "resolution": resolution, "crates": crates, "components": components, "localPackages": local,
                 "fonts": fonts, "artifactEmbeddingQualified": False, "notices": dict(sorted(notice_hashes.items())),
                 "localNoticeSourcePreservation": merman_sources["rootAggregate"],
                 "noticeAliases": dict(sorted(notice_aliases.items())),
                 "staticNativeDependencies": {**static_sources, "components": static_components,
                                              "verifiedSourceInputs": dict(sorted(static_before.items())),
                                              "currentLinkageQualified": False},
                 "missingLicenses": missing}
    if args.source_fence:
        inventory["sourceFenceSha256"] = digest(args.source_fence.read_bytes())
    grouped = {}
    for path in sorted(notice_hashes):
        grouped.setdefault(generated[path], set()).add(path)
    for logical, alias in sorted(notice_aliases.items()):
        physical = alias["file"]
        if physical not in notice_hashes or notice_hashes[physical] != alias["sha256"]:
            raise RuntimeError("Notice attribution lacks its exact physical body: " + logical)
        data = generated[physical]
        if digest(data) != alias["sha256"] or (logical in generated and generated[logical] != data):
            raise RuntimeError("Notice attribution body collision: " + logical)
        grouped[data].add(logical)
    bundle = HEADER + "\n\n".join("\n".join(sorted(paths)) + "\n\n" + data.decode("utf-8").replace("\r\n", "\n").rstrip("\n")
                                            for data, paths in grouped.items()) + "\n"
    inventory["bundleSha256"] = digest(bundle.encode())
    inventory["displayNormalization"] = "CRLF rendered as LF; final display separator omitted. Original source notices and their hashes are unchanged."
    if source_snapshot(root) != before or projection_path.read_bytes() != projection_data or historical.read_bytes() != historical_bytes:
        raise RuntimeError("Source changed while collecting notices")
    for name, expected in merman_before.items():
        path = root / name
        if path.resolve(strict=True) != path or digest(path.read_bytes()) != expected:
            raise RuntimeError("Merman notice source changed while collecting: " + name)
    for name, expected in static_before.items():
        path = Path(name)
        if path.resolve(strict=True) != path or digest(path.read_bytes()) != expected:
            raise RuntimeError("Static-native notice source changed while collecting: " + name)
    verify_fence(root, args.source_fence)
    output.mkdir(parents=True, exist_ok=True)
    (output / "missing-licenses.json").write_bytes(json_bytes(missing))
    if missing:
        raise RuntimeError(f"Missing original notices for {len(missing)} dependencies; see {output / 'missing-licenses.json'}")
    generated["native/render/dependencies-upstream.json"] = json_bytes(inventory)
    generated["app/src/main/assets/render-notices.txt"] = bundle.encode()
    for path, data in sorted(generated.items()):
        destination = output / path
        destination.parent.mkdir(parents=True, exist_ok=True)
        if not destination.exists() or destination.read_bytes() != data:
            destination.write_bytes(data)
    for path in (output / "native/render/notices").iterdir():
        if path.is_file() and path.relative_to(output).as_posix() not in generated:
            path.unlink()
    print(f"{len(crates)} verified registry crates, {len(local)} local packages, {len(notice_hashes)} original notices, {len(bundle.encode())} bundled bytes")


if __name__ == "__main__":
    main()
