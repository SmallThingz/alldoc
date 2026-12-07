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
from prepare_pdf_source import relative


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
    config = json.loads((root/"third_party/pdf-extract.json").read_text())
    for name in ("Cargo.toml", "Cargo.lock"):
        if identity(root/"native/pdf"/name) != identity(prepared/name):
            raise RuntimeError("mixed app and prepared PDF manifest/lock")
    if (prepared/"src").resolve(strict=True) != (root/"native/pdf/src").resolve(strict=True):
        raise RuntimeError("prepared PDF source belongs to another app")
    stamp = {"upstream_manifest": identity(root/"third_party/pdf-extract.json")["sha256"],
             "patch": config["patchSha256"], "crate": config["crateSha256"],
             "lock": identity(root/"native/pdf/Cargo.lock")["sha256"]}
    if json.loads((prepared/"prepared-source.json").read_text()) != stamp:
        raise RuntimeError("PDF projection stamp mismatch")
    for name in ("patch", "notice"):
        if identity(root/relative(config[name]))["sha256"] != config[name+"Sha256"]:
            raise RuntimeError("PDF projection input mismatch")
    package = prepared/"vendor/pdf-extract"
    expected = {name: item["post"] for name, item in config["files"].items()}
    expected["LICENSE-MIT-DECLARATION.txt"] = config["noticeSha256"]
    if {str(p.relative_to(package)) for p in package.rglob("*") if p.is_file()} != set(expected):
        raise RuntimeError("PDF projection inventory mismatch")
    if any(identity(package/relative(name))["sha256"] != digest for name, digest in expected.items()):
        raise RuntimeError("PDF projection postimage mismatch")
    names = ["native/build_pdf.py", "native/pdf_build_receipt.py", "native/verify_elf.py",
             "native/prepare_pdf_source.py", "native/pdf/Cargo.toml", "native/pdf/Cargo.lock",
             "third_party/pdf-extract.json", config["patch"], config["notice"]]
    names += [str(p.relative_to(root)) for p in (root/"native/pdf/src").rglob("*") if p.is_file()]
    for name in (".cargo/config", ".cargo/config.toml"):
        if (root/name).exists():
            names.append(name)
    projection = ["Cargo.toml", "Cargo.lock", "prepared-source.json"]
    projection += [str(p.relative_to(prepared)) for p in (prepared/"vendor/pdf-extract").rglob("*") if p.is_file()]
    return {"app": {name: identity(root/name) for name in sorted(names)},
            "prepared": {name: identity(prepared/name) for name in sorted(projection)}}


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


def cargo_executable(command, env, manifest):
    """Use this invocation's Cargo artifact message, never a guessed cache path."""
    selected, finished, malformed = [], False, False
    with subprocess.Popen(command, env=env, stdout=subprocess.PIPE, text=True) as child:
        for line in iter(lambda: child.stdout.readline(2 * 1024 * 1024), ""):
            try:
                row = json.loads(line)
                if not isinstance(row, dict):
                    raise ValueError("not an object")
            except ValueError:
                malformed = True
                continue  # Drain this owned command before reporting an invalid stream.
            if row.get("reason") == "compiler-artifact" and row.get("target", {}).get("name") == "allpdf":
                if "bin" in row["target"].get("kind", []):
                    if Path(row.get("manifest_path", "")).resolve() != Path(manifest).resolve() or not row.get("executable"):
                        malformed = True
                    else:
                        selected.append(Path(row["executable"]))
            elif row.get("reason") == "build-finished":
                finished = row.get("success") is True
            elif row.get("reason") == "compiler-message":
                rendered = row.get("message", {}).get("rendered")
                if rendered:
                    print(rendered, end="", file=sys.stderr)
        if child.wait():
            raise subprocess.CalledProcessError(child.returncode, command)
    if malformed or not finished or len(selected) != 1:
        raise RuntimeError("Cargo did not report one matching PDF executable")
    return selected[0].resolve(strict=True)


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
