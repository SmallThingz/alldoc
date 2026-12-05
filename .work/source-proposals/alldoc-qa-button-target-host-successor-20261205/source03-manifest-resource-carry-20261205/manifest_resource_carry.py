"""Derive one resource ZIP: old nonmanifest members plus one AAPT-compiled manifest.

No compiler, SDK tool, signing, installation, extraction or deletion is invoked.
The caller owns original command collection and subsequent AAPT dump readback.
"""

import argparse
import contextlib
import copy
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import zipfile


MANIFEST = "AndroidManifest.xml"
HOST = "smallthingz.ui.components.NativeMenuAccessibilityTestActivity"
HOST_ROWS = (
    "          E: activity",
    "            A: http://schemas.android.com/apk/res/android:theme(0x01010000)=@0x01030241",
    '            A: http://schemas.android.com/apk/res/android:name(0x01010003)="' + HOST + '" (Raw: "' + HOST + '")',
    "            A: http://schemas.android.com/apk/res/android:exported(0x01010010)=false",
)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def generation(s):
    return (s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns)


def hash_stream(stream):
    digest = hashlib.sha256()
    size = 0
    while True:
        chunk = stream.read(65536)
        if not chunk:
            break
        digest.update(chunk)
        size += len(chunk)
    return size, digest.hexdigest()


@contextlib.contextmanager
def checked_file(row):
    fd = os.open(row["path"], os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd, "rb") as stream:
        before = os.fstat(stream.fileno())
        require(stat.S_ISREG(before.st_mode), "Input must be a regular file")
        require(generation(os.stat(row["path"], follow_symlinks=False)) == generation(before), "Named input changed")
        require(hash_stream(stream) == (row["bytes"], row["sha256"]), "Input pin mismatch")
        stream.seek(0)
        try:
            yield stream
        finally:
            stream.seek(0)
            require(hash_stream(stream) == (row["bytes"], row["sha256"]), "Input bytes changed")
            require(generation(os.fstat(stream.fileno())) == generation(before), "Held input changed")
            require(generation(os.stat(row["path"], follow_symlinks=False)) == generation(before), "Input name changed")


def read_json(row):
    with checked_file(row) as stream:
        return json.load(stream)


def normalise_dump(raw):
    # Remove element source-line provenance only, never attribute values or IDs.
    lines = raw.decode("utf-8", errors="strict").splitlines()
    return [re.sub(r" \(line=\d+\)$", "", line) if line.lstrip().startswith("E: ") else line for line in lines]


def check_inventory(archive, expected):
    infos = archive.infolist()
    require(len(infos) == len(expected), "Unexpected or duplicate archive entries")
    require({info.filename for info in infos} == set(expected), "Archive member set differs")
    for info in infos:
        require(not info.is_dir(), "Unexpected directory entry")
        row = expected[info.filename]
        require(info.compress_type == row["compression"], "Compression method differs")
        with archive.open(info) as source:
            require(hash_stream(source) == (row["bytes"], row["sha256"]), "Member identity differs: " + info.filename)
        require(info.CRC == row["crc32"], "Member CRC differs")


def derive(plan_pin, output):
    plan = read_json(plan_pin)
    inspection = read_json(plan["oldInspection"])
    donor = read_json(plan["donorResult"])
    closure = read_json(plan["donorOriginalClosure"])
    comparison = read_json(plan["comparison"])
    require(inspection["packages"]["APP"] == plan["oldPackage"], "Old package association differs")
    old_dump = [r for r in inspection["commands"] if r["role"] == "APP" and r["mode"] == "manifest"]
    new_dump = [r for r in donor["commands"] if r["name"] == "manifest"]
    link = [r for r in donor["commands"] if r["name"] == "LINK_COMPLETE_QA_APP_PACKAGE"]
    require(len(old_dump) == len(new_dump) == len(link) == 1, "Ambiguous producer commands")
    for row, dump_pin, package_pin in ((old_dump[0], plan["oldManifestDump"], plan["oldPackage"]), (new_dump[0], plan["newManifestDump"], plan["donorPackage"])):
        require(row["exitCode"] == 0 and row["stdout"] == dump_pin, "Manifest dump association differs")
        require(row["argv"] == [inspection["tool"]["path"], "dump", "xmltree", "--file", MANIFEST, package_pin["path"]], "Manifest dump argv differs")
    require(link[0]["exitCode"] == 0 and link[0]["argv"][link[0]["argv"].index("-o") + 1] == plan["donorPackage"]["path"], "Compiled manifest producer differs")
    require(donor["linkedResources"] == plan["donorPackage"] and donor["comparison"] == plan["comparison"], "Donor artifact association differs")
    require(donor["inputBookendsMatch"] is True, "Donor inputs changed")
    require(closure["actualToolExitCode"] == 1 and closure["allAaptChildExitCodes"] == [0, 0, 0, 0], "Original failed-command identity differs")
    require(closure["result"] == plan["donorResult"] and closure["comparison"] == plan["comparison"] and closure["linkedPackage"] == plan["donorPackage"], "Original closure joins differ")
    require(closure["notSelectedAsQualifiedPackage"] is True, "Do not relabel original comparison as PASS")
    require(comparison["oldPackage"] == plan["oldPackage"] and comparison["newPackage"] == plan["donorPackage"], "Member-map package association differs")
    with checked_file(plan["oldManifestDump"]) as a, checked_file(plan["newManifestDump"]) as b:
        old_lines, new_lines = normalise_dump(a.read()), normalise_dump(b.read())
    require(not any(HOST in line for line in old_lines), "Host already declared in base")
    require(new_lines == old_lines + list(HOST_ROWS), "Manifest differs beyond one exact private host")
    app_refs = lambda lines: re.findall(r"@0x7f[0-9a-fA-F]{6}\b", "\n".join(lines))
    require(app_refs(old_lines) == app_refs(new_lines), "Manifest APP resource references differ")
    expected = dict(comparison["oldMembers"])
    require(len(expected) == 115 and "resources.arsc" in expected, "Unexpected base resource member set")
    expected[MANIFEST] = comparison["newMembers"][MANIFEST]
    destination = Path(output)
    protected = {Path(row["path"]).resolve() for row in (plan_pin, plan["oldPackage"], plan["donorPackage"])}
    require(destination.resolve() not in protected, "Output aliases an input")
    with checked_file(plan["oldPackage"]) as old_file, checked_file(plan["donorPackage"]) as donor_file:
        with zipfile.ZipFile(old_file) as old_zip, zipfile.ZipFile(donor_file) as donor_zip:
            check_inventory(old_zip, comparison["oldMembers"])
            require(len([x for x in donor_zip.infolist() if x.filename == MANIFEST]) == 1, "Duplicate or absent donor manifest")
            fd = os.open(destination, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
            with os.fdopen(fd, "wb") as out_file:
                with zipfile.ZipFile(out_file, "w") as out_zip:
                    for original in old_zip.infolist():
                        name = original.filename
                        source_zip = donor_zip if name == MANIFEST else old_zip
                        info = copy.copy(source_zip.getinfo(name))
                        digest = hashlib.sha256()
                        size = 0
                        with source_zip.open(name) as src, out_zip.open(info, "w") as dst:
                            while True:
                                chunk = src.read(65536)
                                if not chunk:
                                    break
                                digest.update(chunk)
                                size += len(chunk)
                                dst.write(chunk)
                        require((size, digest.hexdigest()) == (expected[name]["bytes"], expected[name]["sha256"]), "Selected member changed")
                out_file.flush()
                os.fsync(out_file.fileno())
        with destination.open("rb") as output_file:
            output_generation = generation(os.fstat(output_file.fileno()))
            with zipfile.ZipFile(output_file) as output_zip:
                check_inventory(output_zip, expected)
            output_file.seek(0)
            size, sha = hash_stream(output_file)
            require(generation(os.fstat(output_file.fileno())) == output_generation, "Output changed during readback")
            require(generation(os.stat(destination, follow_symlinks=False)) == output_generation, "Output name changed")
    directory_fd = os.open(destination.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(directory_fd)
    finally:
        os.close(directory_fd)
    with checked_file(plan_pin):
        pass
    for key in ("oldInspection", "donorResult", "donorOriginalClosure", "comparison", "oldManifestDump", "newManifestDump"):
        with checked_file(plan[key]):
            pass
    return {
        "kind": "DERIVED_QA_APP_RESOURCE_PACKAGE_MANIFEST_CARRY",
        "status": "MEMBER_IDENTITIES_VALIDATED_NOT_APK_NOT_RUNTIME",
        "plan": plan_pin,
        "oldPackage": plan["oldPackage"],
        "compiledManifestDonor": plan["donorPackage"],
        "compiledManifest": expected[MANIFEST],
        "output": {"path": str(destination), "bytes": size, "sha256": sha},
        "memberCount": len(expected),
        "nonManifestMembersByteIdentical": 114,
        "changedMembers": [MANIFEST],
        "allExistingManifestSemanticsAndAppResourceIdsUnchanged": True,
        "originalAaptWrapperExit1Preserved": True,
        "postDerivationAaptDumpReadback": None,
        "apkOrRuntimeQualified": False,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--plan", required=True)
    parser.add_argument("--plan-sha256", required=True)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    plan_path = Path(args.plan)
    print(json.dumps(derive({"path": str(plan_path), "bytes": plan_path.stat().st_size, "sha256": args.plan_sha256}, args.output), indent=2))
