#!/usr/bin/env python3
"""Main-owned read-only R4 predecessor evidence; never installs or dispatches tests."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
import types

INSTALLER_SHA = 'cfe81dc552690406eab68280e8f15a70eb8926971332736e3f2ee9555c6d17fc'


def load_installer():
    path = Path(__file__).resolve().with_name('run.py')
    raw = path.read_bytes()
    if hashlib.sha256(raw).hexdigest() != INSTALLER_SHA:
        raise RuntimeError('Reviewed installer source differs')
    value = types.ModuleType('reviewed_final11_installer')
    value.__file__ = str(path)
    exec(compile(raw, str(path), 'exec'), value.__dict__)
    return value


def predecessor_admission(installer, adb, serial, binding, stage, root, expected_lease_json):
    require = installer.require
    caller_scene, packages, app_data = installer.caller_scene, installer.packages, installer.app_data
    strict_json, validate_expected_lease = installer.strict_json, installer.validate_expected_lease
    assert_live_lease = installer.assert_live_lease
    APP, TESTS, UIQA, PACKAGES = installer.APP, installer.TESTS, installer.UIQA, installer.PACKAGES
    record = {"mode": "READ_ONLY_PREDECESSOR_EVIDENCE", "status": "PREDECESSOR_EVIDENCE_INCOMPLETE",
              "caller": binding, "stage": str(stage), "commands": [], "errors": [],
              "predecessorEvidenceComplete": False, "installationPerformed": False,
              "instrumentationDispatched": False, "pairReady": False}
    prefix = [adb, "-H", "127.0.0.1", "-P", "5037", "-s", serial]

    def save():
        temporary = root / "RESULT.json.tmp"
        temporary.write_text(json.dumps(record, indent=2) + "\n", encoding="utf-8")
        temporary.replace(root / "RESULT.json")


    def command(label, *argv):
        stdout = root / (label + ".stdout")
        stderr = root / (label + ".stderr")
        with stdout.open("xb") as out, stderr.open("xb") as err:
            result = subprocess.run(prefix + list(argv), stdout=out, stderr=err, check=False)
        record["commands"].append({"label": label, "argv": argv, "exitCode": result.returncode,
                                   "stdout": stdout.name, "stderr": stderr.name})
        return result.returncode, stdout.read_bytes(), stderr.read_bytes()


    def read(label, *argv):
        status, out, err = command(label, *argv)
        require(status == 0 and out and not err, f"Incomplete readback {label}")
        return out.decode("utf-8", "strict")


    def registration(phase):
        return {name: sorted(read(f"{phase}-{name}-registration", "shell", "pm", "list", "instrumentation", name).splitlines())
                for name in (APP, TESTS, UIQA)}


    try:
        expected_lease = strict_json(expected_lease_json)
        validate_expected_lease(expected_lease)
        (root / "expected-lease.json").write_text(json.dumps(expected_lease, indent=2) + "\n", encoding="utf-8")
        scene = record["beforeScene"] = caller_scene(read, "before", binding)
        previous = packages(read, "before")
        for name, (_, digest) in PACKAGES.items():
            require(previous[name]["digest"] == digest, f"Installed predecessor differs for {name}")
        require(previous[APP]["signatures"] == previous[TESTS]["signatures"], "Installed app/test signers differ")
        data = app_data(read, "before")
        require(len(data) == 35, "Expected the current 35-file app-data snapshot")
        registrations = registration("before")
        record["beforeAppDataFiles"] = len(data)
        record["beforePackages"] = previous
        record["registrationSnapshot"] = registrations
        save()
        preinstall = caller_scene(read, "preinstall-target", binding)
        require(preinstall == scene, "Caller, ordered Recents, geometry or stable IME changed before install")
        record["readOnlySceneComparison"] = preinstall
        lease_root = root / "lease-target"
        lease_root.mkdir()
        record["leaseReceiptDirectory"] = lease_root.name
        assert_live_lease(lease_root, expected_lease, record)
        record["predecessorEvidenceComplete"] = True
        record["status"] = "PREDECESSOR_EVIDENCE_COMPLETE"
    except Exception as error:
        record["errors"].append(str(error))
    finally:
        save()
        manifest = [f"{hashlib.sha256(path.read_bytes()).hexdigest()}  {path.relative_to(root).as_posix()}"
                    for path in sorted(root.rglob("*")) if path.is_file() and path.name != "SHA256SUMS"]
        (root / "SHA256SUMS").write_text("\n".join(manifest) + "\n", encoding="utf-8")
    print(json.dumps({"receipts": str(root), "status": record["status"], "pairReady": False,
                      "errors": record["errors"]}), flush=True)
    return 0 if record["predecessorEvidenceComplete"] else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("adb_path")
    parser.add_argument("serial")
    parser.add_argument("stage", type=Path, help="Existing Main-owned direct RD.tmp receipt stage; no APKs required")
    parser.add_argument("--expected-caller", required=True)
    parser.add_argument("--expected-window", required=True)
    parser.add_argument("--caller-task", type=int, required=True)
    parser.add_argument("--expected-lease", required=True, help="Current Main own native lease object JSON, no secret token")
    args = parser.parse_args()
    installer = load_installer()
    require = installer.require
    require(Path(args.adb_path).is_absolute() and Path(args.adb_path).is_file(), "Use the parent's existing absolute adb path")
    require(re.fullmatch(r"[A-Za-z0-9_-]+", args.serial), "Use the parent's existing device serial")
    binding = installer.bind_external_caller(args.expected_caller, args.expected_window, args.caller_task)
    stage = args.stage
    RD_TMP = installer.RD_TMP
    require(stage.parent == RD_TMP and stage.is_dir() and not stage.is_symlink()
            and stage.resolve().parent == RD_TMP.resolve(), "Use an owned direct RD.tmp stage")
    root = Path(tempfile.mkdtemp(prefix="predecessor-admission-receipts-", dir=stage))
    return predecessor_admission(installer, args.adb_path, args.serial, binding, stage, root, args.expected_lease)


if __name__ == "__main__":
    raise SystemExit(main())
