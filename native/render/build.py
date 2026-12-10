#!/usr/bin/env python3
"""Build AllDoc's pinned Craft readers. Run from the AllDoc project root."""
import argparse
import fcntl
import gzip
import struct
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import stat
import sys
import tarfile
import tempfile
import tomllib
import zlib

ROOT = Path.cwd()
BASE = Path("native/render")

def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def component_kind(component):
    kind = component.get("kind", "git")
    if kind not in ("git", "crate"):
        raise RuntimeError(f"Unsupported projection source kind: {kind}")
    return kind


def crate_archive(component):
    values = [component["package"], component["version"], component["registry"]]
    if any(not isinstance(value, str) or not value or value in (".", "..")
           or any(char not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-+" for char in value)
           for value in values):
        raise RuntimeError("Invalid crate cache identity")
    expected = component["sha256"]
    if not isinstance(expected, str) or len(expected) != 64 or any(c not in "0123456789abcdef" for c in expected):
        raise RuntimeError("Invalid crate archive digest")
    cache = Path(os.environ.get("CARGO_HOME") or Path.home() / ".cargo")
    path = cache / "registry/cache" / component["registry"] / f'{component["package"]}-{component["version"]}.crate'
    initial = path.lstat()
    if not stat.S_ISREG(initial.st_mode):
        raise RuntimeError("Pinned crate archive must be a regular file")
    canonical = path.resolve(strict=True)
    identity = lambda value: (value.st_dev, value.st_ino, value.st_size, value.st_mtime_ns, value.st_ctime_ns)
    descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(descriptor, "rb") as source:
        if identity(os.fstat(source.fileno())) != identity(initial):
            raise RuntimeError("Pinned crate archive changed before reading")
        data = source.read()
        if identity(os.fstat(source.fileno())) != identity(initial):
            raise RuntimeError("Pinned crate archive changed while reading")
    final = path.lstat()
    if not stat.S_ISREG(final.st_mode) or identity(final) != identity(initial) or path.resolve(strict=True) != canonical:
        raise RuntimeError("Pinned crate archive path changed while reading")
    if hashlib.sha256(data).hexdigest() != expected:
        raise RuntimeError("Pinned crate archive checksum mismatch")
    return path, expected, data


def crate_member(name):
    if not isinstance(name, str) or not name or "\\" in name:
        raise RuntimeError("Invalid crate member path")
    path = PurePosixPath(name)
    if not path.parts or path.is_absolute() or str(path) != name or any(part in (".", "..") for part in path.parts):
        raise RuntimeError("Invalid crate member path")
    return path


def read_crate(component):
    path, checksum, data = crate_archive(component)
    files, added = component["files"], component["added"]
    if len(files) != len(set(files)) or len(added) != len(set(added)) or not set(added) <= set(files):
        raise RuntimeError("Invalid crate projection inventory")
    for member in files:
        crate_member(member)
    if not set(component["patched"]) <= set(files):
        raise RuntimeError("Invalid crate patched-file inventory")
    expected = set(files) - set(added)
    prefix = f'{component["package"]}-{component["version"]}/'
    members = {}
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as archive:
        for entry in archive:
            if not entry.isfile() or entry.sparse is not None or not entry.name.startswith(prefix):
                raise RuntimeError("Crate archive contains a non-regular or unexpected member")
            name = entry.name[len(prefix):]
            crate_member(name)
            if name not in expected or name in members:
                raise RuntimeError("Crate archive membership mismatch")
            source = archive.extractfile(entry)
            if source is None:
                raise RuntimeError("Crate member data is missing")
            with source:
                content = source.read()
            if len(content) != entry.size:
                raise RuntimeError("Crate member length mismatch")
            members[name] = content
    if set(members) != expected:
        raise RuntimeError("Crate archive membership mismatch")
    return path, checksum, members


def generate_named_entities(staged, target, spec, data, generator):
    source = spec["source"]
    member = f'{source["package"]}-{source["version"]}/{crate_member(spec["member"])}'
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as archive:
        entry = archive.getmember(member)
        if not entry.isfile() or entry.sparse is not None:
            raise RuntimeError("Invalid HTML named-entity corpus member")
        with archive.extractfile(entry) as stream:
            corpus = stream.read()
    if hashlib.sha256(corpus).hexdigest() != spec["memberSha256"]:
        raise RuntimeError("HTML named-entity corpus checksum mismatch")
    output = target / crate_member(spec["output"])
    with tempfile.NamedTemporaryFile(dir=staged) as input_file:
        input_file.write(corpus)
        input_file.flush()
        subprocess.run([sys.executable, generator, input_file.name, output], check=True)
    if digest(output) != spec["outputSha256"]:
        raise RuntimeError("Generated HTML named-entity table checksum mismatch")


def projection_pins():
    pins = {}
    for name, component in json.loads((BASE / "projection.json").read_text()).items():
        if component_kind(component) == "git":
            pins[name] = component["commit"]
        else:
            pins[name] = {"kind": "crate", "package": component["package"], "version": component["version"],
                          "archive_sha256": component["sha256"]}
            if name == "html5ever":
                pins[name]["namedEntities"] = component["namedEntities"]
    return pins


def prepare(upstream_root=Path("upstream")):
    manifest = json.loads((BASE / "projection.json").read_text())
    patches = {name: BASE / "patches" / f"{name}.patch" for name, component in manifest.items()
               if component["patched"] or component["added"]}
    vendor = BASE / "vendor"
    vendor.mkdir(parents=True, exist_ok=True)
    archives = {}
    for name, component in manifest.items():
        if component_kind(component) == "crate":
            archives[name] = read_crate(component)
            continue
        upstream = Path(upstream_root) / name
        current = subprocess.check_output(["git", "-C", str(upstream), "rev-parse", "HEAD"], text=True).strip()
        if current != component["commit"]:
            raise RuntimeError(f"{name}: pin changed; review/rebase its mobile patch before building")
        if subprocess.check_output(["git", "-C", str(upstream), "status", "--porcelain"], text=True).strip():
            raise RuntimeError(f"{name}: upstream submodule must be clean")
    inputs = {str(path): digest(path) for path in (BASE / "office-fonts").rglob("*") if path.is_file()}
    inputs.update({str(path): digest(path) for path in patches.values()})
    inputs[str(BASE/"projection.json")] = digest(BASE/"projection.json")
    inputs[str(BASE/"build.py")] = digest(BASE/"build.py")
    inputs.update({str(path): checksum for path, checksum, _ in archives.values()})
    entity_table = manifest["html5ever"]["namedEntities"]
    corpus_path, corpus_hash, corpus_data = crate_archive(entity_table["source"])
    generator = BASE / "patches/generate-html-named-entities.py"
    inputs[str(corpus_path)] = corpus_hash
    inputs[str(generator)] = digest(generator)
    stamp = Path("build/native/render/projection-stamp.json")
    stamp.parent.mkdir(parents=True, exist_ok=True)
    if stamp.exists():
        saved = json.loads(stamp.read_text())
        if saved["inputs"] == inputs and all(Path(path).is_file() and digest(Path(path)) == value for path,value in saved["outputs"].items()):
            actual = {str(path) for path in vendor.rglob("*") if path.is_file() and path.relative_to(vendor).parts[0] != "merman"}
            if actual == set(saved["outputs"]):
                return
    with tempfile.TemporaryDirectory(prefix="projection-", dir=stamp.parent) as directory:
        staged = Path(directory)
        for name, component in manifest.items():
            upstream = Path(upstream_root) / name
            target = staged / name
            target.mkdir()
            if name in archives:
                for member, data in archives[name][2].items():
                    dest = target / member
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    with dest.open("xb") as output:
                        output.write(data)
            else:
                for member in component["files"]:
                    if member in component["added"]:
                        continue
                    src = upstream / member
                    dest = target / member
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(src, dest)
            if name in patches:
                subprocess.run(["patch", "--batch", "--forward", "-p1", "-d", str(staged), "-i", str(patches[name].resolve())], check=True, stdout=subprocess.DEVNULL)
            if name == "html5ever":
                generate_named_entities(staged, target, entity_table, corpus_data, generator)
        shutil.copytree(BASE / "office-fonts", staged / "office-fonts")
        prepared = {path.relative_to(staged): digest(path) for path in staged.rglob("*") if path.is_file()}
        expected = {Path(name) / member for name, component in manifest.items() for member in component["files"]}
        expected.update(Path("office-fonts") / path.relative_to(BASE / "office-fonts") for path in (BASE / "office-fonts").rglob("*") if path.is_file())
        if set(prepared) != expected:
            missing = sorted(str(path) for path in expected - set(prepared))
            extra = sorted(str(path) for path in set(prepared) - expected)
            raise RuntimeError(f"Patched source projection does not match its manifest: missing={missing}, extra={extra}")
        for member, value in prepared.items():
            target = vendor / member
            if not target.is_file() or digest(target) != value:
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(staged / member, target)
        for path in sorted(vendor.rglob("*"), reverse=True):
            if path.relative_to(vendor).parts[0] == "merman":
                continue
            if path.is_file() and path.relative_to(vendor) not in prepared:
                path.unlink()
            elif path.is_dir() and not any(path.iterdir()):
                path.rmdir()
        outputs = {str(vendor / member): value for member, value in prepared.items()}
        if {str(path): digest(path) for path in vendor.rglob("*") if path.is_file() and path.relative_to(vendor).parts[0] != "merman"} != outputs:
            raise RuntimeError("Source projection changed during synchronization")
        pending = stamp.with_suffix(".new")
        pending.write_text(json.dumps({"inputs": inputs, "outputs": outputs}, sort_keys=True))
        pending.replace(stamp)

def prepare_merman(source_root):
    """Materialize only the pinned maintained workspace, using the existing archive cache."""
    manifest_path = BASE / "merman-source.json"
    manifest = checked_record(*DIAGRAM_RECORDS["maintained_export"])
    destination = Path(manifest["destination"])
    if destination != BASE / "vendor/merman":
        raise RuntimeError("Unexpected maintained Merman destination")
    expected = manifest["exportFiles"]
    added = manifest.get("addedFiles", [])
    if not isinstance(added, list) or len(added) != len(set(added)) or not set(added) <= set(expected):
        raise RuntimeError("Invalid maintained Merman added-file declaration")
    if set(added).intersection(manifest["upstreamOverrides"]):
        raise RuntimeError("Added Merman files cannot have archive preimages")
    upstream = {relative: record for relative, record in expected.items() if relative not in added}
    if not set(manifest["upstreamOverrides"]) <= set(expected):
        raise RuntimeError("Unexpected Merman upstream override")
    upstream.update(manifest["upstreamOverrides"])
    for relative in expected:
        crate_member(relative)
    inputs = {str(manifest_path): digest(manifest_path), str(MERMAN_SOURCE_PIN): digest(MERMAN_SOURCE_PIN)}
    for ref in manifest["patches"]:
        path = Path(ref["path"])
        if path.parent != BASE / "patches" or file_identity(path)["sha256"] != ref["sha256"] or path.stat().st_size != ref["bytes"]:
            raise RuntimeError("Maintained Merman patch changed")
        inputs[str(path)] = ref["sha256"]
    def observed(directory):
        if directory.is_symlink():
            raise RuntimeError("Maintained source root must not be a symlink")
        files = {}
        for path in directory.rglob("*"):
            if path.is_symlink():
                raise RuntimeError("Unexpected maintained source symlink")
            if path.is_file():
                files[path.relative_to(directory).as_posix()] = {"sha256":digest(path),"bytes":path.stat().st_size}
        return files
    stamp = Path("build/native/render/merman-projection-stamp.json")
    stamp.parent.mkdir(parents=True, exist_ok=True)
    if destination.is_dir() and observed(destination) == expected:
        # Actual complete postimages, not an old build receipt, establish the warm state.
        contents = json.dumps({"inputs":inputs,"outputs":expected,"archive":manifest["archive"]},sort_keys=True).encode()
        try:
            current = stamp.lstat()
            if stat.S_ISREG(current.st_mode) and current.st_nlink == 1 and current.st_size == len(contents):
                with stamp.open("rb") as saved:
                    if saved.read(len(contents) + 1) == contents:
                        return
        except OSError:
            pass
        pending = stamp.with_suffix(".new")
        pending.write_bytes(contents)
        pending.replace(stamp)
        return
    pin = manifest["archive"]
    if Path(pin["file"]).name != pin["file"] or pin["prefix"] != "merman-" + manifest["commit"]:
        raise RuntimeError("Invalid maintained Merman archive identity")
    archive = source_root / pin["file"]
    if archive.is_symlink() or not archive.is_file() or archive.stat().st_size != pin["bytes"] or digest(archive) != pin["sha256"]:
        raise RuntimeError("Place the exact pinned Merman archive in the selected source cache")
    with tempfile.TemporaryDirectory(prefix="merman-projection-", dir=stamp.parent) as directory:
        staged = Path(directory)
        found = set()
        with tarfile.open(archive, "r:gz") as bundle:
            for entry in bundle:
                name = PurePosixPath(entry.name)
                if not name.parts or name.parts[0] != pin["prefix"] or ".." in name.parts or name.is_absolute():
                    raise RuntimeError("Unexpected Merman archive member")
                relative = PurePosixPath(*name.parts[1:]).as_posix()
                if relative in added:
                    raise RuntimeError("Declared added Merman member already exists in archive: " + relative)
                if relative not in upstream:
                    continue
                if relative in found or not entry.isfile() or entry.sparse is not None:
                    raise RuntimeError("Selected Merman archive member is not a unique regular file")
                with bundle.extractfile(entry) as stream:
                    data = stream.read()
                if {"sha256":hashlib.sha256(data).hexdigest(),"bytes":len(data)} != upstream[relative]:
                    raise RuntimeError("Selected Merman upstream member changed: " + relative)
                path = staged / crate_member(relative)
                path.parent.mkdir(parents=True, exist_ok=True)
                with path.open("xb") as stream:
                    stream.write(data)
                found.add(relative)
        if found != set(upstream) or digest(archive) != pin["sha256"]:
            raise RuntimeError("Pinned Merman archive membership or identity changed")
        for ref in manifest["patches"]:
            subprocess.run(["patch","--batch","--forward","-p1","-d",str(staged),"-i",str((ROOT / ref["path"]).resolve())],check=True,stdout=subprocess.DEVNULL)
        if observed(staged) != expected:
            raise RuntimeError("Maintained Merman postimages differ from the selected manifest")
        destination.mkdir(parents=True, exist_ok=True)
        for relative, record in expected.items():
            target = destination / relative
            if target.is_symlink():
                raise RuntimeError("Unexpected maintained source symlink")
            if not target.is_file() or {"sha256":digest(target),"bytes":target.stat().st_size} != record:
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(staged / relative,target)
        for path in sorted(destination.rglob("*"),reverse=True):
            if path.is_symlink():
                raise RuntimeError("Unexpected maintained source symlink")
            if path.is_file() and path.relative_to(destination).as_posix() not in expected:
                path.unlink()
            elif path.is_dir() and not any(path.iterdir()):
                path.rmdir()
        if observed(destination) != expected:
            raise RuntimeError("Maintained Merman source changed during synchronization")
    pending = stamp.with_suffix(".new")
    pending.write_text(json.dumps({"inputs":inputs,"outputs":expected,"archive":pin},sort_keys=True))
    pending.replace(stamp)


def verify_elf(path, abi):
    data = path.read_bytes()
    machine = 183 if abi == "arm64-v8a" else 62
    if data[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<HH", data, 16) != (3, machine):
        raise RuntimeError("Expected 64-bit Android PIE executable")
    offset = struct.unpack_from("<Q", data, 32)[0]
    size, count = struct.unpack_from("<HH", data, 54)
    for i in range(count):
        kind, flags, _, _, _, _, _, alignment = struct.unpack_from("<IIQQQQQQ", data, offset+i*size)
        if kind == 1 and alignment < 16384:
            raise RuntimeError("ELF load alignment below 16 KiB")
        if kind == 0x6474e551 and flags & 1:
            raise RuntimeError("Executable native stack")
    if b"/system/bin/linker64\0" not in data:
        raise RuntimeError("Missing Android linker")

# Maintained source recipes; generated current receipts belong under build/.
DIAGRAM_ROOT = BASE / "dot"
MERMAN_SOURCE_PIN = BASE / "merman-source.sha256"
DIAGRAM_RECORDS = {
    "recipe": (BASE / "diagram-link.json", "6a9086fb50c55f2c9cb2a9ffcd571af0ab1d262fc2b1091055b40153c435d69b"),
    "maintained_export": (BASE / "merman-source.json", MERMAN_SOURCE_PIN),
    "consumer_closure": (BASE / "merman-consumer/source.json", "ddfee95da7645687e3aff16430e52ec73925100adfbb294e6612acee16b238eb"),
}

def file_identity(path):
    path = Path(path)
    return {"path": str(path.resolve(strict=True)), "sha256": digest(path), "bytes": path.stat().st_size}


def map_stream_identity(source, output=None, limit=None):
    sha256 = hashlib.sha256()
    size = 0
    while chunk := source.read(256 * 1024):
        size += len(chunk)
        if limit is not None and size > limit:
            raise RuntimeError("Link map exceeds its recorded size")
        sha256.update(chunk)
        if output is not None:
            output.write(chunk)
    return {"sha256": sha256.hexdigest(), "bytes": size}


def check_map_stream(source, expected, output=None):
    identity = map_stream_identity(source, output, expected["bytes"])
    if identity != {key: expected[key] for key in ("sha256", "bytes")}:
        raise RuntimeError("Link map content differs from its recorded identity")


def published_renderer_matches(path, renderer):
    def identity(info):
        return (info.st_dev, info.st_ino, info.st_mode, info.st_nlink,
                info.st_size, info.st_mtime_ns, info.st_ctime_ns)

    try:
        current = path.lstat()
        if not (stat.S_ISREG(current.st_mode) and current.st_nlink == 1
                and stat.S_IMODE(current.st_mode) == 0o755
                and current.st_size == renderer["bytes"] and os.access(path, os.R_OK | os.W_OK)):
            return False
        expected = identity(current)
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | getattr(os, "O_NOATIME", 0))
        with os.fdopen(fd, "rb") as existing:
            return (identity(os.fstat(existing.fileno())) == expected
                    and map_stream_identity(existing) == renderer
                    and identity(os.fstat(existing.fileno())) == expected
                    and identity(path.lstat()) == expected)
    except OSError:
        return False


def retain_link_map(source, source_format, raw_identity, destination, map_format):
    def verified(file):
        if map_format == "gzip":
            with gzip.GzipFile(fileobj=file, mode="rb") as decoded:
                check_map_stream(decoded, raw_identity)
        else:
            check_map_stream(file, raw_identity)
        file.seek(0)
        return {"path": str(destination), **map_stream_identity(file)}

    if os.path.lexists(destination):
        if destination.is_symlink() or not destination.is_file():
            raise RuntimeError(f"Unexpected retained link map: {destination}")
        with destination.open("rb") as retained:
            return verified(retained)
    with tempfile.NamedTemporaryFile(dir=destination.parent, prefix=destination.name + ".") as pending:
        with source.open("rb") as incoming:
            if source_format == map_format:
                shutil.copyfileobj(incoming, pending, length=256 * 1024)
            elif map_format == "gzip":
                with gzip.GzipFile(filename="", fileobj=pending, mode="wb", compresslevel=1, mtime=0) as encoded:
                    shutil.copyfileobj(incoming, encoded, length=256 * 1024)
            else:
                with gzip.GzipFile(fileobj=incoming, mode="rb") as decoded:
                    check_map_stream(decoded, raw_identity, pending)
        pending.seek(0)
        identity = verified(pending)
        os.fchmod(pending.fileno(), stat.S_IMODE(source.stat().st_mode))
        os.link(pending.name, destination)
    return identity


def read_link_map(receipt, output):
    link = receipt["native_link"]
    stored = link["map"]
    version = receipt["schema_version"]
    with Path(stored["path"]).open("rb") as source:
        if version == 3:
            check_map_stream(source, stored, output)
        elif version == 4 and link["map_encoding"] == "gzip":
            check_map_stream(source, stored)
            source.seek(0)
            with gzip.GzipFile(fileobj=source, mode="rb") as decoded:
                check_map_stream(decoded, link["map_content"], output)
        else:
            raise RuntimeError(f"Unsupported link map receipt version or encoding: {version}")


def compiler_context_environment(env):
    return {key: value for key, value in env.items()
                    if key.startswith(("CARGO_PROFILE_", "CARGO_TARGET_", "CC_", "CXX_", "AR_", "CFLAGS_", "CXXFLAGS_"))
                    or key in ("CARGO_HOME", "CARGO_INCREMENTAL", "CARGO_BUILD_TARGET", "CARGO_BUILD_RUSTFLAGS",
                               "RUSTC", "RUSTC_WRAPPER", "RUSTC_WORKSPACE_WRAPPER", "RUSTUP_TOOLCHAIN", "PATH",
                               "CC", "CXX", "AR", "LD", "CFLAGS", "CXXFLAGS", "CPPFLAGS", "LDFLAGS")}


def link_map_context(command, sources, link, env):
    fields = ("recipe", "linker", "link_inputs", "tools", "configure_inputs", "headers_before", "source_authority")
    compiler_env = compiler_context_environment(env)
    profile = hashlib.sha256(json.dumps([command, compiler_env], sort_keys=True).encode()).hexdigest()
    # The checked manifest already binds the compiled Merman inputs.
    linked_sources = {path: checksum for path, checksum in sources.items()
                      if path not in (str(BASE / "build.py"), str(MERMAN_SOURCE_PIN), "native/runner/allrun.c")}
    body = [profile, linked_sources, {key: link[key] for key in fields}]
    # Preserve default contexts; bind the actual external producer for the opt-in experiment.
    if "executed_producer" in link:
        body.append(link["executed_producer"])
    context = hashlib.sha256(json.dumps(body, sort_keys=True).encode()).hexdigest()
    return profile, context


def cached_link_map(receipt, context, binary):
    try:
        link = receipt["native_link"]
        if link.get("map_context_sha256") != context or receipt["binaries"]["liballrender.so"] != binary:
            return None
        source = Path(link["map"]["path"])
        if source.is_symlink() or not source.is_file():
            return None
        read_link_map(receipt, None)
        return (source, link.get("map_encoding", "raw"), link.get("map_content", link["map"]),
                link["map_origin_path"], link["map"])
    except (KeyError, TypeError, ValueError, OSError, EOFError, RuntimeError, zlib.error):
        return None


def checked_record(path, expected):
    path = Path(path)
    if isinstance(expected, Path):
        info = expected.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_size not in (64, 65):
            raise RuntimeError(f"Missing or invalid diagram provenance pin: {expected}")
        fd = os.open(expected, os.O_RDONLY | os.O_NOFOLLOW)
        with os.fdopen(fd, "rb") as pin:
            value = pin.read(66).removesuffix(b"\n")
        if len(value) != 64 or any(byte not in b"0123456789abcdef" for byte in value):
            raise RuntimeError(f"Invalid lowercase SHA-256 pin: {expected}")
        expected = value.decode("ascii")
    if digest(path) != expected:
        raise RuntimeError(f"Diagram provenance changed: {path}")
    return json.loads(path.read_text())


def diagram_source_hashes():
    records = {name: checked_record(*pin) for name, pin in DIAGRAM_RECORDS.items()}
    paths = [MERMAN_SOURCE_PIN, *(pin[0] for pin in DIAGRAM_RECORDS.values())]
    export = records["maintained_export"]
    for relative, expected in export["exportFiles"].items():
        path = Path(export["destination"]) / crate_member(relative)
        if path.stat().st_size != expected["bytes"] or digest(path) != expected["sha256"]:
            raise RuntimeError(f"Maintained Merman source changed: {path}")
        paths.append(path)
    for ref in export["patches"]:
        path = Path(crate_member(ref["path"]))
        if path.stat().st_size != ref["bytes"] or digest(path) != ref["sha256"]:
            raise RuntimeError(f"Maintained Merman patch changed: {path}")
        paths.append(path)
    # The maintained consumer includes both the library and ordinary CLI source.
    for ref in records["consumer_closure"]["files"]:
        path = Path(crate_member(ref["path"]))
        if path.stat().st_size != ref["bytes"] or digest(path) != ref["sha256"]:
            raise RuntimeError(f"Maintained Merman consumer changed: {path}")
        paths.append(path)
    recipe = records["recipe"]
    authority = recipe["sourceAuthority"]
    path = Path(crate_member(authority["path"]))
    if path.stat().st_size != authority["bytes"] or digest(path) != authority["sha256"]:
        raise RuntimeError("Graphviz/Expat source authority changed")
    paths.append(path)
    paths.extend(Path(crate_member(path)) for path in recipe["runtimeSources"])
    paths.append(Path(crate_member(recipe["fontHeader"])))
    return {path.resolve(strict=True).relative_to(ROOT).as_posix(): digest(path) for path in sorted(set(paths))}


def selected_header_inputs(roots):
    paths = set()
    for directory, recursive in roots.items():
        root = Path(directory)
        paths.update(root.rglob("*.h") if recursive else root.glob("*.h"))
    return {path.resolve(strict=True).relative_to(ROOT).as_posix(): file_identity(path)
            for path in sorted(paths) if path.is_file()}


def diagram_link(abi, args, env, log):
    recipe = checked_record(*DIAGRAM_RECORDS["recipe"])
    selected = recipe["architectures"][abi]
    def expand(value):
        return value.replace("${ROOT}", str(ROOT)).replace("${NDK}", str(Path(args.ndk).resolve()))
    linker = expand(selected["explicitCargoLinker"])
    dependency_builder = ROOT / recipe["dependencyBuilder"]
    dependency_command = ["python3", str(dependency_builder), abi, "--repo-root", str(ROOT),
                          "--output", str(ROOT / "build/native/dot-candidate"),
                          "--worker-source", str(ROOT / DIAGRAM_ROOT), "--ndk", str(Path(args.ndk).resolve())]
    if args.diagram_source_root is not None:
        dependency_command += ["--source-root", str(args.diagram_source_root.resolve())]
    if args.cmake is not None:
        dependency_command += ["--cmake", args.cmake]
    if args.jobs is not None:
        dependency_command += ["--jobs", str(args.jobs)]
    subprocess.run(dependency_command, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
    dependency_path = ROOT / "build/native/dot-candidate" / abi / "build-current.json"
    dependency_ref = file_identity(dependency_path)
    dependency = json.loads(dependency_path.read_text())
    if dependency["status"] != "built-unexecuted" or dependency["target"] != abi or dependency["failures"]:
        raise RuntimeError("Normal native dependency build did not complete")
    source_authority = file_identity(ROOT / recipe["sourceAuthority"]["path"])
    if any(source_authority[key] != recipe["sourceAuthority"][key] or
           source_authority[key] != dependency["sourceClosure"][key] for key in ("sha256", "bytes")):
        raise RuntimeError("Current Graphviz/Expat source authority changed")
    if dependency["sourcesBefore"] != dependency["sourcesAfter"]:
        raise RuntimeError("Dependency sources changed during their normal build")
    commands = dependency["commands"][-2:]
    if len(commands) != 2 or any(command["exitCode"] != 0 for command in commands):
        raise RuntimeError("Production backend commands are incomplete")
    configure = commands[0]["argv"]
    definitions = dict(arg[2:].split("=", 1) for arg in configure if arg.startswith("-D") and "=" in arg)
    for key, value in (("ALLDOC_DOT_EVALUATION_EXECUTABLE", "OFF"),
                       ("ALLDOC_DOT_MANAGED_FONT_FIXTURE", "OFF"),
                       ("ALLDOC_DOT_MANAGED_FONTS", "ON")):
        if definitions.get(key) != value:
            raise RuntimeError("Normal native dependency build selected an unexpected target mode")
    if "alldoc_dot_backend" not in commands[1]["argv"]:
        raise RuntimeError("Normal native dependency build did not select its backend archive")
    worker = ROOT / "build/native/dot-candidate" / abi / "worker"
    backend = Path(expand(selected["backendArchive"]))
    if backend != worker / "liballdoc_dot_backend.a" or file_identity(backend) != dependency["artifact"]:
        raise RuntimeError("Current backend artifact differs from its generated receipt")
    graphviz = worker.parent / "graphviz"
    arguments = [expand(arg) for arg in selected["explicitCargoNativeLinkArguments"]]
    if any(arg.startswith("-Wl,-Map,") for arg in arguments):
        raise RuntimeError("The builder supplies the final link map path")
    required = dependency["requiredFinalLink"]
    if required["options"] != ["-Wl,--wrap=gv_fopen"]:
        raise RuntimeError("Unexpected current Graphviz wrapper contract")
    dependency_inputs = {}
    for relative, expected in dependency["staticArchives"].items():
        path = worker.parent / relative if relative.startswith("expat/") else graphviz / relative
        actual = file_identity(path)
        if any(actual[key] != expected[key] for key in ("sha256", "bytes")):
            raise RuntimeError(f"Current native archive changed after dependency build: {path}")
        dependency_inputs[str(path)] = actual
    required_archives = required["rescanArchivesInOrder"]
    if [arg for arg in arguments if arg in set(required_archives)] != required_archives:
        raise RuntimeError("Final link changed the current native rescan order")
    if any(option not in arguments for option in required["options"]):
        raise RuntimeError("Final link omitted the current native wrapper contract")
    config = file_identity(graphviz / "config.h")
    if any(config[key] != dependency["graphvizConfig"][key] for key in ("sha256", "bytes")):
        raise RuntimeError("Current Graphviz configuration changed")
    compiler = dependency["compileEnvironment"]["CXX"]
    tool_paths = [configure[0], linker, compiler, shutil.which("cargo"), shutil.which("rustc"), shutil.which("make")]
    if abi != "host":
        tool_paths += [str(Path(args.ndk) / "toolchains/llvm/prebuilt/linux-x86_64/bin" / name)
                       for name in ("llvm-ar", "llvm-ranlib", "llvm-strip")]
    tool_inputs = {str(path): file_identity(path) for path in tool_paths}
    header_roots = {str(Path(definitions["ALLDOC_GRAPHVIZ_SOURCE"]) / "lib"): True,
                    definitions["EXPAT_INCLUDE_DIR"]: True,
                    str(graphviz): False, str(graphviz / "lib/cgraph"): False}
    headers = selected_header_inputs(header_roots)
    link_inputs = {arg: file_identity(arg) for arg in arguments if Path(arg).is_absolute()}
    for path, expected in dependency_inputs.items():
        if link_inputs.get(path) != expected:
            raise RuntimeError("Final link must use every exact current native archive")
    configure_inputs = {str(graphviz / "config.h"): config}
    for argument in configure:
        if argument.startswith("-DCMAKE_TOOLCHAIN_FILE="):
            path = argument.split("=", 1)[1]
            configure_inputs[path] = file_identity(path)
    return {"recipe": file_identity(DIAGRAM_RECORDS["recipe"][0]),
            "dependency_build": dependency_ref, "dependency_command": dependency_command,
            "commands": [{"argv":command["argv"],"cwd":command["cwd"],"returncode":command["exitCode"]} for command in commands],
            "source_authority": source_authority, "header_roots": header_roots,
            "headers_before": headers,
            "header_scope": "Current selected source/generated header bookends around the final Cargo link; the current normal C build separately binds dependency sources, configuration and archives. No per-object byte attribution is inferred.",
            "graphviz_config": config, "linker": linker, "link_arguments": arguments,
            "link_inputs": link_inputs, "tools": tool_inputs, "configure_inputs": configure_inputs,
            "tool_identity_scope": "Executable/launcher file identities; cargo/rustc may resolve to rustup shims, not the selected underlying toolchain binaries",
            "evaluation_executable": False, "managed_font_fixture": False}


def source_hashes():
    manifest = json.loads((BASE / "projection.json").read_text())
    for component in manifest.values():
        if component_kind(component) == "crate":
            crate_archive(component)
            if "namedEntities" in component:
                crate_archive(component["namedEntities"]["source"])
    paths = [p for base in [BASE/"core", BASE/"patches", BASE/"office-fonts"] for p in base.rglob("*") if p.is_file()]
    paths += [BASE/"projection.json", BASE/"build.py", Path("native/runner/allrun.c")]
    paths.append(Path(".cargo/config.toml"))
    for name, component in manifest.items():
        paths.extend(BASE / "vendor" / name / member for member in component["files"])
    sources = {str(path): digest(path) for path in sorted(paths)}
    sources.update(diagram_source_hashes())
    return sources

def cargo_command(triple, raster_diagnostics, link, *, host_vello_cpu_opt3=False):
    if host_vello_cpu_opt3 and (triple or raster_diagnostics):
        raise ValueError("The mixed Vello profile is normal host-only")
    command = ["cargo", "rustc", "--locked", "--release", "--bin", "render", "--manifest-path", str(BASE / "core/Cargo.toml")]
    if host_vello_cpu_opt3:
        command += ["--config", "profile.release.package.vello_cpu.opt-level=3"]
    if raster_diagnostics:
        command += ["--features", "raster-diagnostics"]
    if triple:
        command += ["--target", triple]
    command += ["--", "-C", "linker=" + link["linker"]]
    for argument in link["link_arguments"]:
        command += ["-C", "link-arg=" + argument]
    return command

def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abis", nargs="+", choices=["arm64-v8a", "x86_64"], default=["arm64-v8a"])
    parser.add_argument("--ndk", default=str(Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or Path.home()/".android/sdk")/"ndk/30.0.16248370"))
    parser.add_argument("--host", action="store_true")
    parser.add_argument("--host-vello-cpu-opt3", action="store_true",
                        help="Opt-in normal host experiment: release=s with only vello_cpu=3")
    parser.add_argument("--prepare-only", action="store_true")
    parser.add_argument("--upstream-root", type=Path, default=Path("upstream"),
                        help="Reuse clean pinned Craft checkouts from an existing source cache")
    parser.add_argument("--raster-diagnostics", action="store_true",
                        help="Build the opt-in worksheet input-capture diagnostic producer")
    parser.add_argument("--jobs", type=int, default=None)
    parser.add_argument("--cargo-target-dir", type=Path,
                        help="Place Cargo products and intermediate files here (default target: build/native/merman-feasibility/target)")
    parser.add_argument("--link-map-prefix", type=Path,
                        help="Optional retained map name prefix; existing maps are never overwritten")
    parser.add_argument("--link-map-format", choices=("raw", "gzip"), default="gzip",
                        help="Retained map format for this build (default: gzip)")
    parser.add_argument("--read-link-map", type=Path, metavar="RECEIPT",
                        help="Stream the plaintext map from a raw or gzip build receipt to stdout")
    parser.add_argument("--merman-source-root", type=Path, default=Path("build/native/render/sources"),
                        help="Existing cache containing the exact pinned Merman archive when materialization is needed")
    parser.add_argument("--diagram-source-root", type=Path, default=None,
                        help="Reuse an explicit Graphviz/Expat source cache; otherwise the C builder reuses its current cache")
    parser.add_argument("--cmake", default=None, help="CMake executable for the ordinary native dependency builder")
    return parser.parse_args(), parser


def storage_check_command(*, host_vello_cpu_opt3=False, source_root=None):
    script = Path(__file__).resolve(strict=True)
    command = ['python3', str(script.parents[2] / 'scripts/workspace-storage.py')]
    if host_vello_cpu_opt3:
        command += ['--root', str((ROOT if source_root is None else Path(source_root)).resolve(strict=True))]
    return command


def executed_producer_identity(source_root=None):
    script = Path(__file__).resolve(strict=True)
    command = storage_check_command(host_vello_cpu_opt3=True, source_root=source_root)
    return {"script": file_identity(script),
            "storage_hook": file_identity(command[1]),
            "storage_root": command[-1], "storage_argv": command}


def validate_host_profile(args, env):
    if not getattr(args, "host_vello_cpu_opt3", False):
        return
    if not args.host or args.raster_diagnostics or args.prepare_only or args.read_link_map:
        raise ValueError("The mixed Vello profile requires a normal host build")
    expected = {"opt-level": 3, "lto": "thin", "codegen-units": 1,
                "panic": "unwind", "strip": "symbols",
                "package": {"merman-render": {"opt-level": 2}}}
    if tomllib.loads((BASE / "core/Cargo.toml").read_text()).get("profile", {}).get("release") != expected:
        raise ValueError("Mixed host profile requires the unchanged release settings and merman-render=2")
    overrides = {k: v for k, v in env.items() if k.startswith("CARGO_PROFILE_")}
    if overrides != {"CARGO_PROFILE_RELEASE_OPT_LEVEL": "s"} or env.get("CARGO_INCREMENTAL") != "0":
        raise ValueError("Mixed host profile requires only release=s and incremental=0")


def main(args, parser):
    validate_host_profile(args, os.environ)
    mixed = getattr(args, "host_vello_cpu_opt3", False)
    executed = executed_producer_identity() if mixed else None
    if executed is not None and getattr(args, "executed_producer_before", executed) != executed:
        raise RuntimeError("Executed host producer changed before build")
    if args.jobs is not None and args.jobs <= 0:
        parser.error("jobs must be positive")
    if not args.host and not args.prepare_only and any(abi != "arm64-v8a" for abi in args.abis):
        parser.error("The selected diagram archive recipe supports host and arm64-v8a only")
    prepare(args.upstream_root)
    prepare_merman(args.merman_source_root)
    if args.prepare_only:
        print("Pinned source projection ready")
        return
    cache = (ROOT / "build/native/render").resolve()
    cache.mkdir(parents=True, exist_ok=True)
    tools = Path(args.ndk).resolve() / "toolchains/llvm/prebuilt/linux-x86_64/bin"
    env = os.environ.copy()
    target_dir = (args.cargo_target_dir or Path("build/native/merman-feasibility/target")).resolve()
    env["CARGO_TARGET_DIR"] = str(target_dir)
    if args.cargo_target_dir is not None:
        # Cargo may otherwise put intermediates on a different filesystem.
        env["CARGO_BUILD_BUILD_DIR"] = str(target_dir)
    if args.jobs is not None:
        env["CARGO_BUILD_JOBS"] = str(args.jobs)
    for key in ["RUSTFLAGS", "CARGO_ENCODED_RUSTFLAGS", "CRAFT_FONTS_DIR", "CRAFT_FONTS_REQUIRED", "CRAFT_HOST_TEST_NOTO_CJK", "CRAFT_I18N_DIR", "CRAFT_I18N_REQUIRED", "CRAFT_PROOF_EMBED"]:
        env.pop(key, None)
    env["CRAFT_I18N_DIR"] = str((ROOT / BASE / "vendor/craft-i18n").resolve())
    env["CRAFT_I18N_REQUIRED"] = "1"
    env["CRAFT_PROOF_EMBED"] = "de,pl,pt,it,ru"
    if args.host:
        targets = [("host", None)]
    else:
        targets = [(abi, "aarch64-linux-android" if abi == "arm64-v8a" else "x86_64-linux-android") for abi in args.abis]
    before = source_hashes()
    for abi, triple in targets:
        receipt_path = cache / f"receipt-{abi}.json"
        pending_receipt = receipt_path.with_suffix(".json.new")
        if os.path.lexists(pending_receipt) or receipt_path.is_symlink():
            raise RuntimeError(f"Unresolved renderer receipt at {receipt_path}")
        previous = json.loads(receipt_path.read_text()) if receipt_path.exists() else {}
        bindings = previous.get("native_link", {}).get("map_bindings", {})
        slots = [cache / f".link-{abi}.map", cache / f".link-{abi}-recovery.map"]
        if all(os.path.lexists(path) for path in slots):
            raise RuntimeError(f"Unresolved {abi} link maps at {slots}")
        requested = None
        if args.link_map_prefix is not None:
            requested = Path(f"{args.link_map_prefix}-{abi}.map")
            requested = requested.parent.resolve() / requested.name
            for path in (requested, requested.with_suffix(".map.gz")):
                if path in slots or os.path.lexists(path):
                    raise RuntimeError(f"Choose a new link-map prefix; preserving {path}")
        binary = target_dir / triple / "release/render" if triple else target_dir / "release/render"
        if triple:
            target_key = triple.replace("-", "_")
            env["CARGO_TARGET_" + target_key.upper() + "_LINKER"] = str(tools / (triple + "28-clang"))
            env["CC_" + target_key] = str(tools / (triple + "28-clang"))
            env["CXX_" + target_key] = str(tools / (triple + "28-clang++"))
            env["AR_" + target_key] = str(tools / "llvm-ar")
        with (cache / f"build-{abi}.log").open("w") as log:
            link = diagram_link(abi, args, env, log)
            if executed is not None:
                link["executed_producer"] = executed
            base_command = cargo_command(triple, args.raster_diagnostics, link,
                                         host_vello_cpu_opt3=mixed)
            profile, context = link_map_context(base_command, before, link, env)
            previous_map = bindings.get(profile, {})
            if previous_map.get("native_link", {}).get("map_path") == str(slots[1]):
                slots.reverse()
            for map_path in slots:
                if os.path.lexists(map_path):
                    continue  # A previous failed or interrupted link may own it.
                map_argument = f"-Wl,-Map,{map_path}"
                command = [*base_command, "-C", f"link-arg={map_argument}"]
                subprocess.run(command, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
                renderer = {name: value for name, value in file_identity(binary).items() if name != "path"}
                working_map = None
                if os.path.lexists(map_path):
                    working_map = map_path.lstat()
                    if not stat.S_ISREG(working_map.st_mode) or not working_map.st_size:
                        raise RuntimeError(f"Invalid final render link map: {map_path}")
                    with map_path.open("rb") as raw:
                        raw_identity = map_stream_identity(raw)
                    captured = (map_path, "raw", raw_identity, str(map_path), None)
                else:
                    captured = cached_link_map(previous_map, context, renderer)
                if captured is not None:
                    break
                print(f"No verified map for the cached {abi} renderer from {map_path}", file=log, flush=True)
            else:
                raise RuntimeError(f"No verified {abi} link map; preserving scratch slots {slots}")
        map_source, source_format, raw_identity, origin, cached_identity = captured
        link.update(map_path=str(map_path), map_origin_path=origin, map_context_sha256=context,
                    requested_map_prefix=str(args.link_map_prefix) if requested is not None else None,
                    map_capture="linked" if working_map is not None else "cached")
        link["link_arguments"].append(map_argument)
        for path, expected in {**link["link_inputs"], **link["tools"], **link["configure_inputs"], link["dependency_build"]["path"]: link["dependency_build"]}.items():
            if file_identity(path) != expected:
                raise RuntimeError(f"Native link input/tool changed during build: {path}")
        link["headers_after"] = selected_header_inputs(link["header_roots"])
        if link["headers_after"] != link["headers_before"]:
            raise RuntimeError("Selected DOT compile headers changed during build")
        if file_identity("third_party/diagram-source-closure.json") != link["source_authority"]:
            raise RuntimeError("Diagram source authority changed during build")
        destination = Path("app/src/main/jniLibs") / abi if triple else cache / "host"
        destination.mkdir(parents=True, exist_ok=True)
        renderer_path = destination / "liballrender.so"
        if (previous.get("binaries", {}).get("liballrender.so") != renderer
                or not published_renderer_matches(renderer_path, renderer)):
            shutil.copy2(binary, renderer_path)
        compiler = str(tools / (triple + "28-clang")) if triple else "cc"
        flags = ["-std=c11", "-O2", "-DNDEBUG", "-fPIE", "-pie", "-fstack-protector-strong", "-D_FORTIFY_SOURCE=2", "-ffunction-sections", "-fdata-sections", "-Wall", "-Wextra", "-Werror", "-Wl,--gc-sections,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384"]
        subprocess.run([compiler, *flags, "native/runner/allrun.c", "-o", str(destination / "liballrun.so")], check=True)
        if triple:
            subprocess.run([str(tools / "llvm-strip"), "--strip-unneeded", str(destination / "liballrun.so")], check=True)
        if stat.S_IMODE(renderer_path.stat().st_mode) != 0o755:
            renderer_path.chmod(0o755)
        (destination / "liballrun.so").chmod(0o755)
        if source_hashes() != before:
            raise RuntimeError("Renderer sources changed during build")
        if executed is not None and executed_producer_identity() != executed:
            raise RuntimeError("Executed host producer changed during build")
        if triple:
            for name in ["liballrender.so", "liballrun.so"]:
                verify_elf(destination/name, abi)
        receipt = {"abi": abi, "sources_sha256": before, "binaries": {name: {"bytes": (destination/name).stat().st_size, "sha256": digest(destination/name)} for name in ["liballrender.so", "liballrun.so"]}, "pins": projection_pins()}
        if receipt["binaries"]["liballrender.so"] != renderer:
            raise RuntimeError("Published renderer differs from the linker-map binding")
        diagram_provenance = {name: file_identity(pin[0]) for name, pin in DIAGRAM_RECORDS.items()}
        diagram_provenance["maintained_export_pin"] = file_identity(MERMAN_SOURCE_PIN)
        receipt.update({"schema_version": 4 if args.link_map_format == "gzip" else 3,
                        "producer": "raster-diagnostics" if args.raster_diagnostics else "normal",
                        "diagnostic_enabled": args.raster_diagnostics,
                        "requested_features": ["raster-diagnostics"] if args.raster_diagnostics else [],
                        "cargo_argv": command,
                        "builder_sha256": executed["script"]["sha256"] if executed else before[str(BASE / "build.py")],
                        "cargo_lock_sha256": before[str(BASE / "core/Cargo.lock")],
                        "cargo_target_dir": str(target_dir),
                        "build_environment": {key: value for key, value in env.items()
                                              if key in ("CARGO_TARGET_DIR", "CARGO_BUILD_BUILD_DIR", "CARGO_BUILD_JOBS", "CRAFT_I18N_DIR", "CRAFT_I18N_REQUIRED", "CRAFT_PROOF_EMBED")
                                              or (triple and key in ("CC_" + target_key, "CXX_" + target_key, "AR_" + target_key,
                                                                     "CARGO_TARGET_" + target_key.upper() + "_LINKER"))},
                        "diagram_provenance": diagram_provenance,
                        "native_link": link})
        if executed is not None:
            receipt["executed_producer"] = executed
        if requested is None and working_map is None and source_format == args.link_map_format:
            link["map"] = cached_identity
        else:
            retained = requested or cache / f"managed-diagram-{abi}-{raw_identity['sha256']}.map"
            if args.link_map_format == "gzip":
                retained = retained.with_suffix(".map.gz")
            if requested is not None and os.path.lexists(retained):
                raise RuntimeError(f"Retained link map already exists: {retained}")
            retained.parent.mkdir(parents=True, exist_ok=True)
            link["map"] = retain_link_map(map_source, source_format, raw_identity, retained, args.link_map_format)
        if args.link_map_format == "gzip":
            link["map_encoding"] = "gzip"
            link["map_content"] = {key: raw_identity[key] for key in ("sha256", "bytes")}
        # Retain one verified map binding for each Cargo configuration used in this ABI.
        bindings[profile] = {"schema_version": receipt["schema_version"], "binaries": {"liballrender.so": renderer},
                             "native_link": {key: link[key] for key in ("map_context_sha256", "map_origin_path", "map_path",
                                                                        "map", "map_encoding", "map_content") if key in link}}
        link["map_bindings"] = bindings
        with pending_receipt.open("x") as pending:
            pending.write(json.dumps(receipt, indent=2)+"\n")
        pending_receipt.replace(receipt_path)
        if working_map is not None:
            current_map = map_path.lstat()
            if (current_map.st_dev, current_map.st_ino, current_map.st_ctime_ns) != (
                working_map.st_dev, working_map.st_ino, working_map.st_ctime_ns
            ):
                raise RuntimeError(f"Working link map changed; preserving {map_path}")
            map_path.unlink()
        print(json.dumps(receipt), flush=True)

if __name__ == "__main__":
    args, parser = parse_args()
    validate_host_profile(args, os.environ)
    if args.host_vello_cpu_opt3:
        args.executed_producer_before = executed_producer_identity()
    if args.read_link_map is not None:
        read_link_map(json.loads(args.read_link_map.read_text()), sys.stdout.buffer)
    else:
        subprocess.run(storage_check_command(host_vello_cpu_opt3=args.host_vello_cpu_opt3), check=True)
        cache = Path("build/native/render")
        cache.mkdir(parents=True, exist_ok=True)
        with (cache/"build.lock").open("w") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            main(args, parser)
