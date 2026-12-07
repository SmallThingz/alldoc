#!/usr/bin/env python3
"""Create a deterministic, relocatable internal desktop qualification bundle.

No download, system install, source-license override or release approval occurs.
The pinned runtime must already have been acquired and verified by its owner.
"""
import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
import tarfile

HERE = Path(__file__).resolve().parent


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def inputs(binary, runtime, repository, binary_sha256):
    manifest = json.loads((HERE / "runtime-inputs.json").read_text())
    with binary.open("rb") as source:
        header = source.read(20)
    if header[:6] != b"\x7fELF\x02\x01" or header[18:20] != b"\x3e\x00":
        raise ValueError("expected a Linux x86-64 ELF application")
    if digest(binary) != binary_sha256:
        raise ValueError("application differs from its qualified artifact digest")
    files = {"bin/alldoc-desktop": binary, "run": HERE / "run"}
    for name, expected in manifest["members"].items():
        path = runtime / name
        if path.stat().st_size != expected["bytes"] or digest(path) != expected["sha256"]:
            raise ValueError(f"runtime input differs: {name}")
        files[name] = path
    # Keep the actual app's upstream scope warnings; never replace with Apache-only.
    for name in ("LICENSE", "NOTICE"):
        files[name] = repository / name
        if digest(files[name]) != manifest["application_notices"][name]:
            raise ValueError(f"application attribution differs: {name}")
    files["runtime-inputs.json"] = HERE / "runtime-inputs.json"
    files["README.md"] = HERE / "README.md"
    return files


class HashedReader:
    def __init__(self, source):
        self.source, self.hash = source, hashlib.sha256()

    def read(self, size):
        data = self.source.read(size)
        self.hash.update(data)
        return data


def package(binary, runtime, repository, output, binary_sha256):
    files = inputs(binary, runtime, repository, binary_sha256)
    generated = {"bin/qt.conf": b"[Paths]\nPrefix=..\nLibraries=lib\nPlugins=plugins\n"}
    checks = {name: digest(path) for name, path in files.items()}
    pinned = json.loads((HERE / "runtime-inputs.json").read_text())
    checks.update((name, item["sha256"]) for name, item in pinned["members"].items())
    checks.update(pinned["application_notices"])
    checks["bin/alldoc-desktop"] = binary_sha256
    checks.update((name, hashlib.sha256(data).hexdigest()) for name, data in generated.items())
    generated["runtime.sha256"] = "".join(f"{value}  {name}\n" for name, value in sorted(checks.items())).encode()
    # New output only, and remove incomplete output on any failed read/write.
    with output.open("xb") as raw:
        try:
            with gzip.GzipFile(filename="", mode="wb", fileobj=raw, mtime=0) as compressed:
                with tarfile.open(fileobj=compressed, mode="w|") as archive:
                    for name in sorted(files.keys() | generated.keys()):
                        entry = tarfile.TarInfo("alldoc-desktop/" + name)
                        entry.mode = 0o755 if name in ("run", "bin/alldoc-desktop") else 0o644
                        if name in generated:
                            data = generated[name]
                            entry.size = len(data)
                            archive.addfile(entry, io.BytesIO(data))
                        else:
                            path = files[name]
                            entry.size = path.stat().st_size
                            with path.open("rb") as source:
                                reader = HashedReader(source)
                                archive.addfile(entry, reader)
                                if reader.hash.hexdigest() != checks[name]:
                                    raise ValueError(f"input changed while archiving: {name}")
            raw.flush()
        except BaseException:
            output.unlink(missing_ok=True)
            raise
    return digest(output)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binary", type=Path, required=True)
    parser.add_argument("--binary-sha256", required=True, help="digest from the qualified app artifact receipt")
    parser.add_argument("--runtime", type=Path, required=True)
    parser.add_argument("--repository", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    print(package(args.binary, args.runtime, args.repository, args.output, args.binary_sha256))
