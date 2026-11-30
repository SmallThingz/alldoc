#!/usr/bin/env python3
"""Regenerate semantic-reader notices from checksum-verified locked Cargo packages."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tarfile
import tomllib

ROOT = Path(__file__).resolve().parent.parent
BASE = ROOT / "native/documents"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def main():
    lock = tomllib.loads((BASE / "Cargo.lock").read_text())
    locked = {(p["name"], p["version"]): p for p in lock["package"] if p.get("source")}
    metadata = json.loads(subprocess.check_output([
        "cargo", "metadata", "--locked", "--offline", "--manifest-path",
        str(BASE / "Cargo.toml"), "--format-version", "1"], cwd=ROOT))
    packages = {(p["name"], p["version"]): p for p in metadata["packages"] if p["source"]}
    if packages.keys() != locked.keys():
        raise RuntimeError("Resolved packages differ from the complete locked dependency inventory")
    cargo_home = Path(os.environ.get("CARGO_HOME", Path.home() / ".cargo"))
    output = {}
    inventory = []
    for (name, version), package in sorted(packages.items()):
        item = locked[(name, version)]
        if item["source"] != "registry+https://github.com/rust-lang/crates.io-index":
            raise RuntimeError(f"Unreviewed dependency source: {name} {version}")
        archives = list((cargo_home / "registry/cache").glob(f"*/{name}-{version}.crate"))
        archive = next((p for p in archives if digest(p.read_bytes()) == item["checksum"]), None)
        if archive is None:
            raise RuntimeError(f"Missing checksum-verified archive: {name} {version}; run cargo fetch --locked")
        found = []
        with tarfile.open(archive, "r:gz") as source:
            for entry in source.getmembers():
                parts = Path(entry.name).parts
                if (not entry.isfile() or len(parts) != 2 or parts[0] != f"{name}-{version}"
                        or not parts[1].upper().startswith(("LICENSE", "COPYING", "COPYRIGHT", "NOTICE", "AUTHORS"))):
                    continue
                filename = f"doc-{name}-{version}-{parts[1]}"
                if not filename.endswith(".txt"):
                    filename += ".txt"
                data = source.extractfile(entry).read()
                data.decode("utf-8")
                if filename in output:
                    raise RuntimeError(f"Duplicate notice: {filename}")
                output[filename] = data
                found.append(filename)
        if not found:
            raise RuntimeError(f"No packaged license notice: {name} {version}")
        for filename in sorted(found):
            inventory.append({
                "crate": name, "version": version, "crate_sha256": item["checksum"],
                "source": f"https://static.crates.io/crates/{name}/{name}-{version}.crate",
                "license": package["license"], "notice": f"native/documents/notices/{filename}",
                "notice_sha256": digest(output[filename]),
            })
    bundle_path = ROOT / "app/src/main/assets/document-notices.txt"
    previous = bundle_path.read_text()
    first = re.search(r"(?m)^doc-[^\n]+\n={72}\n", previous)
    if first is None:
        raise RuntimeError("Existing document-origin attribution header is missing")
    bundle = previous[:first.start()] + "\n\n".join(
        filename + "\n" + "=" * 72 + "\n\n" + data.decode("utf-8")
        for filename, data in sorted(output.items())) + "\n"
    notices = BASE / "notices"
    notices.mkdir(exist_ok=True)
    for filename, data in sorted(output.items()):
        path = notices / filename
        if not path.exists() or path.read_bytes() != data:
            path.write_bytes(data)
    for path in notices.glob("doc-*"):
        if path.is_file() and path.name not in output:
            path.unlink()
    (BASE / "dependencies-upstream.json").write_text(json.dumps(inventory, indent=2) + "\n")
    bundle_path.write_text(bundle)
    print(f"{len(packages)} locked dependencies, {len(output)} verified notices")


if __name__ == "__main__":
    main()
