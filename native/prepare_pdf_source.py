#!/usr/bin/env python3
"""Pinned upstream + reviewed patch; no compiler, dependency resolution or fork checkout."""
from contextlib import contextmanager
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import tarfile
import tempfile
import urllib.request

MAX_ARCHIVE = 2 * 1024 * 1024


def digest(data):
    return hashlib.sha256(data).hexdigest()


def checked(path, expected, limit=MAX_ARCHIVE):
    with path.open("rb") as source:
        data = source.read(limit + 1)
    if len(data) > limit:
        raise ValueError(f"oversized input: {path}")
    if digest(data) != expected:
        raise ValueError(f"source digest mismatch: {path}")
    return data


def relative(name):
    p = PurePosixPath(name)
    if p.is_absolute() or not p.parts or any(x in ("..", ".git") for x in p.parts):
        raise ValueError(f"invalid source path: {name}")
    return Path(*p.parts)


def package_archive(config, cache, archive, offline):
    if archive is not None:
        archive = Path(archive)
    else:
        archive = cache / (config["package"] + "-" + config["version"] + ".crate")
        if not archive.exists():
            if offline:
                raise FileNotFoundError(f"cached upstream package required: {archive}")
            # Only this pinned registry package is an allowed download source.
            expected = "https://static.crates.io/crates/pdf-extract/pdf-extract-0.12.1.crate"
            if config["source"] != expected:
                raise ValueError("unexpected upstream source")
            fd, name = tempfile.mkstemp(prefix=".pdf-extract-", dir=cache)
            part = Path(name)
            try:
                with os.fdopen(fd, "wb") as output, urllib.request.urlopen(expected, timeout=45) as response:
                    count = 0
                    while data := response.read(65536):
                        count += len(data)
                        if count > MAX_ARCHIVE:
                            raise ValueError("oversized upstream package")
                        output.write(data)
                checked(part, config["crateSha256"])
                os.replace(part, archive)
            finally:
                part.unlink(missing_ok=True)
    return checked(archive, config["crateSha256"])


@contextmanager
def prepared_pdf(root, cache, *, archive=None, offline=False):
    """Lend an isolated source view for the whole build; remove it even on failure.

    App source stays at its original path via symlinks. Only the upstream package
    is materialized and patched. Cargo sees the unchanged manifest and lockfile.
    No active view, checkout, unknown output or another caller's cache is removed.
    """
    root, cache = Path(root).resolve(), Path(cache).resolve()
    config_path = root / "third_party/pdf-extract.json"
    config_bytes = config_path.read_bytes()
    config = json.loads(config_bytes)
    if (config["schema"], config["package"], config["version"]) != (1, "pdf-extract", "0.12.1"):
        raise ValueError("unsupported upstream projection")
    patch = checked(root / relative(config["patch"]), config["patchSha256"])
    notice = checked(root / relative(config["notice"]), config["noticeSha256"])
    cache.mkdir(parents=True, exist_ok=True)
    archive_bytes = package_archive(config, cache, archive, offline)
    with tempfile.TemporaryDirectory(prefix="source-", dir=cache) as temporary:
        view = Path(temporary)
        base = view / "native/pdf"
        package = base / "vendor/pdf-extract"
        package.mkdir(parents=True)
        with tarfile.open(fileobj=io.BytesIO(archive_bytes), mode="r:gz") as tar:
            members = tar.getmembers()
            names = [m.name for m in members]
            if len(names) != len(set(names)) or sum(m.size for m in members) > MAX_ARCHIVE:
                raise ValueError("ambiguous or oversized upstream contents")
            if any(not (m.isfile() or m.isdir()) for m in members):
                raise ValueError("upstream links are not accepted")
            for name, identity in config["files"].items():
                destination = package / relative(name)
                member = "pdf-extract-0.12.1/" + relative(identity["member"]).as_posix()
                info = tar.getmember(member)
                if not info.isfile():
                    raise ValueError(f"not a source file: {member}")
                data = tar.extractfile(info).read()
                if digest(data) != identity["pre"]:
                    raise ValueError(f"upstream preimage mismatch: {name}")
                destination.parent.mkdir(parents=True, exist_ok=True)
                destination.write_bytes(data)
        env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        env.update(GIT_CEILING_DIRECTORIES=str(package.parent), GIT_CONFIG_NOSYSTEM="1")
        for args in (("--check",), ()):
            subprocess.run(["git", "apply", "--whitespace=error-all", *args, "-"],
                           input=patch, cwd=package, env=env, check=True)
        actual = {p.relative_to(package).as_posix() for p in package.rglob("*") if p.is_file()}
        if actual != set(config["files"]):
            raise ValueError("unexpected patched source inventory")
        for name, identity in config["files"].items():
            checked(package / name, identity["post"])
        (package / "LICENSE-MIT-DECLARATION.txt").write_bytes(notice)
        for name in ("Cargo.toml", "Cargo.lock"):
            shutil.copyfile(root / "native/pdf" / name, base / name)
        for name in ("src", "tests"):
            (base / name).symlink_to(root / "native/pdf" / name, target_is_directory=True)
        # Preserve the original worker tests' relative fixture locations.
        for name in ("app", "client-test"):
            (view / name).symlink_to(root / name, target_is_directory=True)
        (base / "prepared-source.json").write_text(json.dumps({
            "upstream_manifest": digest(config_bytes), "patch": config["patchSha256"],
            "crate": config["crateSha256"], "lock": digest((base / "Cargo.lock").read_bytes()),
        }, sort_keys=True) + "\n")
        yield base
