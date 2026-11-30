#!/usr/bin/env python3
"""Project the pinned AndroidSVG sources without modifying the submodule."""
import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import subprocess


def digest(data):
    return hashlib.sha256(data).hexdigest()


def relative(value):
    path = PurePosixPath(value)
    if path.is_absolute() or not path.parts or any(p in (".", "..") for p in path.parts):
        raise ValueError(f"Invalid relative path: {value}")
    return path


def regular_path(base, name):
    path = base
    for part in relative(name).parts:
        path = path / part
        if path.is_symlink():
            raise ValueError(f"Symlink in source projection: {path}")
    return path


def matches(path, expected_hash, expected_bytes):
    if not path.is_file():
        return False
    data = path.read_bytes()
    return len(data) == expected_bytes and digest(data) == expected_hash


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    root = args.root.resolve(strict=True)
    output = args.output.absolute()
    output_name = output.relative_to(root / "third_party/androidsvg/build")
    if not output_name.parts:
        raise ValueError("Output must be a generated directory beneath the module build directory")
    output = regular_path(root, output.relative_to(root).as_posix())
    manifest_bytes = (root / "third_party/androidsvg.json").read_bytes()
    manifest = json.loads(manifest_bytes)
    manifest_receipt = (digest(manifest_bytes) + "\n").encode("ascii")
    receipt_name = ".source-manifest.sha256"
    receipt = regular_path(output, receipt_name)
    build = manifest["sourceBuild"]
    source = regular_path(root, build["submodule"])
    commit = subprocess.check_output(
        ["git", "-C", str(source), "rev-parse", "HEAD"], text=True
    ).strip()
    if commit != build["commit"]:
        raise ValueError(f"AndroidSVG commit mismatch: {commit}")
    patch = regular_path(root, build["patch"]["path"])
    patch_data = patch.read_bytes()
    if digest(patch_data) != build["patch"]["sha256"]:
        raise ValueError("AndroidSVG patch hash mismatch")

    inputs = build["inputs"]
    destinations = [row["destination"] for row in inputs]
    if len(inputs) != 17 or len(set(destinations)) != 17:
        raise ValueError("Expected 15 Java sources, attrs.xml and LICENSE")
    java = {name for name in destinations if name.startswith("java/com/caverock/androidsvg/") and name.endswith(".java")}
    if len(java) != 15 or set(destinations) != java | {"res/values/attrs.xml", "LICENSE"}:
        raise ValueError("Unexpected AndroidSVG source projection")
    files = []
    for row in inputs:
        original = regular_path(source, row["path"])
        data = original.read_bytes()
        if len(data) != row["bytes"] or digest(data) != row["sha256"]:
            raise ValueError(f"AndroidSVG input mismatch: {row['path']}")
        destination = regular_path(output, row["destination"])
        files.append((destination, data, row.get("patchedSha256", row["sha256"]), row.get("patchedBytes", row["bytes"])))
    patched = {row["destination"].removeprefix("java/") for row in inputs if "patchedSha256" in row}
    old_paths = [line[6:].decode().strip() for line in patch_data.splitlines() if line.startswith(b"--- a/")]
    new_paths = [line[6:].decode().strip() for line in patch_data.splitlines() if line.startswith(b"+++ b/")]
    expected_patch = {f"com/caverock/androidsvg/{name}.java" for name in
                      ("CSSParser", "SVG", "SVGAndroidRenderer", "SVGParser")}
    if patched != expected_patch or old_paths != new_paths or len(new_paths) != len(expected_patch) or set(new_paths) != patched:
        raise ValueError("Patch must affect exactly the four declared Java sources")
    if output.exists():
        observed = set()
        for path in output.rglob("*"):
            if path.is_symlink():
                raise ValueError(f"Symlink in generated sources: {path}")
            if path.is_file():
                observed.add(path.relative_to(output).as_posix())
        unexpected = observed - set(destinations) - {receipt_name}
        if unexpected:
            raise ValueError(f"Unexpected generated source files: {sorted(unexpected)}")
    if (receipt.is_file() and receipt.read_bytes() == manifest_receipt and
            all(matches(path, sha, size) for path, _, sha, size in files)):
        print("AndroidSVG: verified 17 existing generated files and pinned inputs")
        return

    for destination, data, _, _ in files:
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(data)
    subprocess.run([
        "patch", "--batch", "--forward", "--fuzz=0", "--binary",
        "--no-backup-if-mismatch", "--reject-file=-", "-p1", "--input", str(patch)
    ], cwd=output / "java", check=True)
    for destination, _, expected_hash, expected_bytes in files:
        if not matches(destination, expected_hash, expected_bytes):
            raise ValueError(f"AndroidSVG generated source mismatch: {destination}")
    receipt.write_bytes(manifest_receipt)
    print("AndroidSVG: prepared and verified 17 generated files")


if __name__ == "__main__":
    main()
