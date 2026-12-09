"""Observed build/input binding, not a signature or permission to package a binary."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import tomllib
import sys

from verify_elf import verify_elf
from prepare_pdf_source import relative, package_configs, source_stamp


def identity(path):
    digest = hashlib.sha256()
    size = 0
    with Path(path).open("rb") as source:
        for chunk in iter(lambda: source.read(65536), b""):
            digest.update(chunk)
            size += len(chunk)
    return {"bytes": size, "sha256": digest.hexdigest()}


def inputs(root, prepared):
    root, prepared = Path(root), Path(prepared)
    configs = package_configs(root)
    for name in ("Cargo.toml", "Cargo.lock"):
        if identity(root/"native/pdf"/name) != identity(prepared/name):
            raise RuntimeError("mixed app and prepared PDF manifest/lock")
    if (prepared/"src").resolve(strict=True) != (root/"native/pdf/src").resolve(strict=True):
        raise RuntimeError("prepared PDF source belongs to another app")
    stamp = source_stamp(root, configs, prepared/"Cargo.lock")
    if json.loads((prepared/"prepared-source.json").read_text()) != stamp:
        raise RuntimeError("PDF projection stamp mismatch")
    projection = ["Cargo.toml", "Cargo.lock", "prepared-source.json"]
    for package_name, config in configs.items():
        package = prepared/"vendor"/package_name
        expected = {name: item["post"] for name, item in config["files"].items()}
        expected[config.get("noticeFile", "LICENSE-MIT-DECLARATION.txt")] = config["noticeSha256"]
        if {str(p.relative_to(package)) for p in package.rglob("*") if p.is_file()} != set(expected):
            raise RuntimeError("PDF projection inventory mismatch")
        if any(identity(package/relative(name))["sha256"] != digest for name, digest in expected.items()):
            raise RuntimeError("PDF projection postimage mismatch")
        projection += [str(p.relative_to(prepared)) for p in package.rglob("*") if p.is_file()]
    return {"app": app_inputs(root, configs),
            "prepared": {name: identity(prepared/name) for name in sorted(projection)}}


def app_inputs(root, configs=None):
    """Exact maintained source inventory, shared by producer and package consumer."""
    root = Path(root)
    configs = package_configs(root) if configs is None else configs
    names = ["native/build_pdf.py", "native/pdf_build_receipt.py", "native/verify_elf.py",
             "native/prepare_pdf_source.py", "native/pdf/Cargo.toml", "native/pdf/Cargo.lock"]
    for package_name, config in configs.items():
        for name in ("patch", "notice"):
            if identity(root/relative(config[name]))["sha256"] != config[name+"Sha256"]:
                raise RuntimeError("PDF projection input mismatch")
        names += ["third_party/"+package_name+".json", config["patch"], config["notice"]]
    names += [str(p.relative_to(root)) for p in (root/"native/pdf/src").rglob("*") if p.is_file()]
    for name in (".cargo/config", ".cargo/config.toml"):
        if (root/name).exists():
            names.append(name)
    return {name: identity(root/name) for name in sorted(set(names))}


def configuration(root, env):
    """The maintained builder's compiler/target selection must not be overridden."""
    if Path.cwd().resolve() != Path(root).resolve():
        raise RuntimeError("run the PDF builder from its maintained repository root")
    blocked = {"RUSTC_WRAPPER", "RUSTC_WORKSPACE_WRAPPER", "CARGO_BUILD_TARGET",
               "CARGO_BUILD_RUSTC", "CARGO_BUILD_RUSTC_WRAPPER", "CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER"}
    if any(env.get(name) for name in blocked):
        raise RuntimeError("unsupported PDF compiler/target override")
    home = Path(env.get("CARGO_HOME", str(Path(env.get("HOME", "~"))/".cargo"))).expanduser()
    directories = [Path.cwd(), *Path.cwd().parents]
    paths = [home/name for name in ("config", "config.toml")]
    paths += [directory/".cargo"/name for directory in directories for name in ("config", "config.toml")]
    result = {}
    for path in paths:
        if not path.exists():
            continue
        config = tomllib.loads(path.read_text())
        if set(config.get("build", {})) & {"target", "rustc", "rustc-wrapper", "rustc-workspace-wrapper"}:
            raise RuntimeError("unsupported PDF compiler/target config")
        tool_environment = blocked | {"RUSTC", "RUSTFLAGS", "CARGO_ENCODED_RUSTFLAGS", "HOME",
                                      "CARGO_HOME", "PATH", "LD_LIBRARY_PATH", "LD_PRELOAD"}
        configured = set(config.get("env", {}))
        if configured & tool_environment or any(name.startswith("RUSTUP_") or
                (name.startswith("CARGO_TARGET_") and name.endswith("_LINKER")) for name in configured):
            raise RuntimeError("unsupported PDF tool environment config")
        result[str(path.resolve())] = identity(path)
    return result


def producer_configuration(root, env):
    """Keep the PDF projection/profile selected by its maintained build inputs.

    Tool-only configuration() is also reused by the app builder, which retains
    its own stricter policy. Do not change that caller's exception contract.
    """
    if any(name.startswith("CARGO_PROFILE_") and value for name, value in env.items()):
        raise RuntimeError("unsupported PDF profile override")
    observed = configuration(root, env)
    for path in observed:
        data = tomllib.loads(Path(path).read_text())
        if set(data) & {"paths", "patch", "profile"}:
            raise RuntimeError("unsupported PDF source/profile Cargo config")
        configured = set(data.get("env", {}))
        if "CARGO_TARGET_DIR" in configured or any(name.startswith("CARGO_PROFILE_") for name in configured):
            raise RuntimeError("unsupported PDF output/profile environment config")
    return observed


def cargo_executable(command, env, manifest, *, target_dir, target=None, features=()):
    """Select this invocation's non-test worker for its exact target and features.

    Cached artifacts remain supported: Cargo's input checking and the surrounding
    source/tool receipt own that boundary. This does not claim a fresh link.
    """
    manifest = Path(manifest).resolve()
    target_dir = Path(target_dir).resolve()
    if target not in (None, "aarch64-linux-android", "x86_64-linux-android"):
        raise ValueError("unsupported PDF artifact target")
    expected = target_dir / target / "release" if target else target_dir / "release"
    enabled = sorted(features)
    if len(enabled) != len(set(enabled)) or not set(enabled) <= {"cold-phase-trace"}:
        raise ValueError("unsupported PDF artifact features")
    selected, finishes, malformed = [], [], False
    with subprocess.Popen(command, env=env, stdout=subprocess.PIPE, text=True) as child:
        for line in iter(lambda: child.stdout.readline(2 * 1024 * 1024), ""):
            try:
                row = json.loads(line)
                if not isinstance(row, dict):
                    raise ValueError("not an object")
                if row.get("reason") == "compiler-artifact":
                    output = row.get("target", {})
                    if not isinstance(output, dict):
                        raise ValueError("invalid Cargo target")
                    if output.get("name") != "allpdf":
                        continue
                    artifact = Path(row.get("executable", ""))
                    names = row.get("filenames", [])
                    if (output.get("kind") != ["bin"] or output.get("crate_types") != ["bin"]
                            or row.get("profile", {}).get("test") is not False
                            or not isinstance(row.get("features"), list)
                            or sorted(row["features"]) != enabled
                            or not isinstance(row.get("fresh"), bool)
                            or Path(row.get("manifest_path", "")).resolve() != manifest
                            or not artifact.is_absolute()
                            or artifact.resolve() != expected / "allpdf"
                            or not isinstance(names, list) or names.count(str(artifact)) != 1):
                        raise ValueError("PDF artifact does not match this build")
                    selected.append(artifact)
                elif row.get("reason") == "build-finished":
                    finishes.append(row.get("success") is True)
                elif row.get("reason") == "compiler-message":
                    rendered = row.get("message", {}).get("rendered")
                    if rendered:
                        print(rendered, end="", file=sys.stderr)
            except (ValueError, TypeError, AttributeError, OSError):
                # Keep draining this owned child even after malformed nested data.
                # Preserve the owned command's completion rather than abandoning its output.
                malformed = True
        if child.wait():
            raise subprocess.CalledProcessError(child.returncode, command)
    if malformed or finishes != [True] or len(selected) != 1:
        raise RuntimeError("Cargo did not report one matching non-test PDF executable")
    result = selected[0].resolve(strict=True)
    if not result.is_file():
        raise RuntimeError("Cargo PDF executable is not a regular file")
    return result


def tools(env, linker=None):
    result = {}
    selected = [("cargo", "cargo", "-vV"), ("rustc", env.get("RUSTC", "rustc"), "-vV")]
    if linker:
        selected.append(("linker", str(linker), "--version"))
    for name, executable, version in selected:
        # Keep the invocation name: rustup and compiler dispatchers may select
        # behavior from argv[0]. Hashing the resolved bytes must not change it.
        path = Path(shutil.which(executable, path=env.get("PATH")) or executable).absolute()
        result[name] = {"path": str(path), "resolved_path": str(path.resolve(strict=True)), **identity(path),
                        "version": subprocess.check_output([str(path), version], env=env, text=True).strip()}
    return result


def finish(root, prepared, before, tool_inputs, artifact, destination, abi, command, env, output, configs=None):
    """Called only after the original Cargo command succeeds. Never executes the output."""
    if inputs(root, prepared) != before:
        raise RuntimeError("PDF build inputs changed during compilation")
    for tool in tool_inputs.values():
        if identity(tool["path"]) != {key: tool[key] for key in ("bytes", "sha256")}:
            raise RuntimeError("PDF build tool changed during compilation")
    binary = identity(artifact)
    receipt = {"schema": 1, "abi": abi, "inputs": before, "tools": tool_inputs,
               "command": command, "rustflags": env.get("RUSTFLAGS", ""),
               "cargo_configs": configs,
               "binary": binary,
               "tool_scope": "Selected executable bytes/versions only; not complete compiler sysroot or package provenance.",
               "scope": "Successful builder input/output binding; not signature, package approval or runtime acceptance."}
    output, destination = Path(output), Path(destination)
    output.parent.mkdir(parents=True, exist_ok=True)
    destination.parent.mkdir(parents=True, exist_ok=True)
    fd, temporary = tempfile.mkstemp(prefix=".pdf-receipt-", dir=output.parent)
    staged = None
    try:
        binary_fd, staged = tempfile.mkstemp(prefix=".pdf-worker-", dir=destination.parent)
        os.close(binary_fd)
        shutil.copy2(artifact, staged)
        if identity(staged) != binary or identity(artifact) != binary:
            raise RuntimeError("staged PDF worker differs from the Cargo output")
        if abi != "host":
            verify_elf(Path(staged), abi, executable=True)
        if inputs(root, prepared) != before:
            raise RuntimeError("PDF build inputs changed during staging")
        with os.fdopen(fd, "w") as stream:
            fd = None
            json.dump(receipt, stream, sort_keys=True, indent=2)
            stream.write("\n")
        # All refusals precede replacement. Two renames are not a transaction:
        # interrupted publication requires a matching binary/receipt hash check.
        os.replace(staged, destination)
        os.replace(temporary, output)
    finally:
        if fd is not None:
            os.close(fd)
        if staged is not None:
            Path(staged).unlink(missing_ok=True)
        Path(temporary).unlink(missing_ok=True)


def verify_package(root, worker, output, abi, *, allow_diagnostics=False):
    """Read-only receipt binding, not a signature, rebuild or Android execution.

    Disposable vendor trees and the producer's absolute tool paths need not
    survive packaging. Their recorded postimages are compared to the maintained
    projection; only current app inputs and the staged worker are read here.
    """
    root, worker, output = Path(root), Path(worker), Path(output)
    targets = {"arm64-v8a": "aarch64-linux-android", "x86_64": "x86_64-linux-android"}
    if abi not in targets:
        raise RuntimeError("unsupported packaged PDF ABI")
    with output.open("rb") as stream:
        raw = stream.read(2 * 1024 * 1024 + 1)
    if len(raw) > 2 * 1024 * 1024:
        raise RuntimeError("oversized PDF build receipt")
    try:
        observed = json.loads(raw)
        if type(observed["schema"]) is not int or observed["schema"] != 1 or observed["abi"] != abi:
            raise RuntimeError("PDF receipt schema/ABI mismatch")
        configs = package_configs(root)
        if observed["inputs"]["app"] != app_inputs(root, configs):
            raise RuntimeError("rebuild PDF worker for current source inputs")
        projection = observed["inputs"]["prepared"]
        expected = {name: identity(root/"native/pdf"/name) for name in ("Cargo.toml", "Cargo.lock")}
        stamp = (json.dumps(source_stamp(root, configs, root/"native/pdf/Cargo.lock"), sort_keys=True) + "\n").encode()
        expected["prepared-source.json"] = {"bytes": len(stamp), "sha256": hashlib.sha256(stamp).hexdigest()}
        for name, config in configs.items():
            files = {key: value["post"] for key, value in config["files"].items()}
            files[config.get("noticeFile", "LICENSE-MIT-DECLARATION.txt")] = config["noticeSha256"]
            for path, digest in files.items():
                key = "vendor/" + name + "/" + relative(path).as_posix()
                value = projection[key]
                if (type(value["bytes"]) is not int or value["bytes"] < 0
                        or set(value) != {"bytes", "sha256"} or value["sha256"] != digest):
                    raise RuntimeError("PDF receipt projection postimage mismatch")
                expected[key] = value
        if projection != expected:
            raise RuntimeError("PDF receipt projection inventory mismatch")
        command = observed["command"]
        if not isinstance(command, list) or not all(isinstance(arg, str) for arg in command) or len(command) < 12:
            raise RuntimeError("invalid PDF producer command")
        if (command[0] != observed["tools"]["cargo"]["path"] or not Path(command[0]).is_absolute()
                or command[1:8] != ["build", "--locked", "--release", "--bin", "allpdf", "--no-default-features", "--manifest-path"]
                or not Path(command[8]).is_absolute() or Path(command[8]).name != "Cargo.toml"):
            raise RuntimeError("PDF producer command does not select the maintained worker")
        tail = command[9:]
        # Offline selects the dependency source, not the timing feature.
        offline = tail[:1] == ["--offline"]
        if offline:
            tail = tail[1:]
        diagnostic = tail[:2] == ["--features", "cold-phase-trace"]
        if diagnostic:
            if not offline or not allow_diagnostics or abi != "arm64-v8a":
                raise RuntimeError("diagnostic PDF worker is not allowed in this package")
            tail = tail[2:]
        if tail[:1] == ["-j"] and len(tail) >= 2:
            if not tail[1].isascii() or not tail[1].isdecimal() or int(tail[1]) < 1:
                raise RuntimeError("invalid PDF producer job count")
            tail = tail[2:]
        if tail != ["--target", targets[abi], "--message-format=json-render-diagnostics"]:
            raise RuntimeError("PDF producer target/features/profile mismatch")
        if observed["binary"] != identity(worker):
            raise RuntimeError("packaged PDF worker differs from its build receipt")
        verify_elf(worker, abi, executable=True)
        return {"abi": abi, "diagnostic": diagnostic, "binary": observed["binary"]}
    except (KeyError, TypeError, ValueError, AttributeError) as error:
        raise RuntimeError("invalid PDF build receipt") from error
