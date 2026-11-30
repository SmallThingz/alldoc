#!/usr/bin/env python3
# /// script
# requires-python = ">=3.10"
# dependencies = ["jsonschema>=4.23,<5"]
# ///
"""Qualify an installed release through the optional cross-UID test client.

Prepare only: python scripts/check-release.py --prepare-only
Run after installation: uv run scripts/check-release.py --serial DEVICE
Select one check: uv run scripts/check-release.py --case sample.pdf --format png
Runs use managed .tmp/runs leases; generated fixtures are shared across runs.
Never installs, uninstalls, clears app data or changes device settings.
"""
import argparse
import fcntl
import hashlib
import io
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import time
import zipfile
import zlib

PACKAGE = "app.smallthingz.alldoc"
ROOT = Path(__file__).resolve().parent.parent
OFFICE = ROOT / "app/src/androidTest/assets/office"
CORPUS = ROOT / ".tmp/release-smoke-fixtures"


def pdf_bytes():
    objects = [b"<< /Type /Catalog /Pages 2 0 R >>",
               b"<< /Type /Pages /Kids [3 0 R 5 0 R] /Count 2 >>"]
    for page in range(2):
        contents = f"BT /F1 20 Tf 20 330 Td (AllDoc release PDF page {page + 1}) Tj ET".encode()
        objects += [b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 400] /Resources << /Font << /F1 7 0 R >> >> /Contents " + str(4 + page * 2).encode() + b" 0 R >>",
                    b"<< /Length " + str(len(contents)).encode() + b" >>\nstream\n" + contents + b"\nendstream"]
    objects.append(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
    data = bytearray(b"%PDF-1.4\n")
    offsets = []
    for index, obj in enumerate(objects, 1):
        offsets.append(len(data)); data.extend(f"{index} 0 obj\n".encode() + obj + b"\nendobj\n")
    start = len(data)
    data.extend(f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode())
    for offset in offsets: data.extend(f"{offset:010} 00000 n \n".encode())
    data.extend(f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{start}\n%%EOF\n".encode())
    return bytes(data)


def fixture_bytes(path, data):
    # One shared deterministic corpus; never silently replace a changed fixture.
    if path.exists():
        if path.is_symlink() or not path.is_file() or path.read_bytes() != data:
            raise AssertionError(f"Release fixture identity changed: {path}")
    else:
        with path.open("xb") as target:
            target.write(data)


def fixture_text(path, text):
    fixture_bytes(path, text.encode("utf-8"))


def archive(path, parts):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as package:
        for name, data in parts.items():
            info = zipfile.ZipInfo(name, (2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_STORED if name == "mimetype" else zipfile.ZIP_DEFLATED
            package.writestr(info, data)
    fixture_bytes(path, output.getvalue())


def fixture_path(directory, name):
    if name in ("sample.docx", "sample.xlsx", "sample.pptx"):
        return OFFICE / name
    if name == "sample.doc":
        return ROOT / "scripts/fixtures/simple.doc"
    return directory / name


def prepare(directory):
    directory.mkdir(parents=True, exist_ok=True)
    if directory.is_symlink():
        raise RuntimeError("Shared release corpus must be a real directory")
    if (directory / ".lock").is_symlink():
        raise RuntimeError("Shared release corpus lock must be a regular file")
    with (directory / ".lock").open("a+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        return prepare_locked(directory)


def prepare_locked(directory):
    legacy = ROOT / "scripts/fixtures/simple.doc"
    if digest(legacy.read_bytes()) != "4876e828e62d490fa188c7c4e47013e2e0dfdf02f5903dfd374bc0d2b2049ca1":
        raise AssertionError("Legacy Word fixture checksum changed")
    fixture_text(directory / "sample.md", "# AllDoc release Markdown\n\nRead **formatted content** in one continuous document.\n\n- First item\n- Second item\n\nUnicode: café, हिन्दी, 日本語.\n")
    fixture_text(directory / "sample.fb2", '<?xml version="1.0" encoding="UTF-8"?><FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0"><body><title><p>AllDoc release FictionBook</p></title><section><p>A short chapter for the reader.</p></section></body></FictionBook>')
    pdf = pdf_bytes()
    fixture_bytes(directory / "sample.pdf", pdf)
    archive(directory / "sample.odt", {
        "mimetype": "application/vnd.oasis.opendocument.text",
        "META-INF/manifest.xml": '<manifest:manifest xmlns:manifest="urn:oasis:names:tc:opendocument:xmlns:manifest:1.0"><manifest:file-entry manifest:full-path="/" manifest:media-type="application/vnd.oasis.opendocument.text"/><manifest:file-entry manifest:full-path="content.xml" manifest:media-type="text/xml"/></manifest:manifest>',
        "content.xml": '<office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0" xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0" office:version="1.2"><office:body><office:text><text:p>AllDoc release OpenDocument</text:p></office:text></office:body></office:document-content>',
    })
    archive(directory / "sample.epub", {
        "mimetype": "application/epub+zip",
        "META-INF/container.xml": '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles></container>',
        "OEBPS/package.opf": '<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="book"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>AllDoc release EPUB</dc:title><dc:identifier id="book">alldoc-release-smoke</dc:identifier><dc:language>en</dc:language></metadata><manifest><item id="chapter" href="chapter.xhtml" media-type="application/xhtml+xml"/></manifest><spine><itemref idref="chapter"/></spine></package>',
        "OEBPS/chapter.xhtml": '<html xmlns="http://www.w3.org/1999/xhtml"><head><title>AllDoc release EPUB</title></head><body><p>AllDoc release EPUB chapter</p></body></html>',
    })
    archive(directory / "sample.pages", {"QuickLook/Preview.pdf": pdf})
    # file, expected semantic text, JSON format, JSON fidelity, preview page index
    return [
        ("sample.md", "Read formatted content in one continuous document.", "md", "SEMANTIC_LAYOUT", 0),
        ("sample.doc", "This is a simple file created with Word 97", "doc", "TEXT_STRUCTURE", 0),
        ("sample.pdf", "AllDoc release PDF page 2", "pdf", "extracted-text", 1),
        ("sample.docx", "AllDoc reader", "docx", "TEXT_STRUCTURE", 0),
        ("sample.xlsx", "Reader", "xlsx", "TEXT_STRUCTURE", 0),
        ("sample.pptx", "AllDoc slides", "pptx", "TEXT_STRUCTURE", 1),
        ("sample.odt", "AllDoc release OpenDocument", "odt", "TEXT_STRUCTURE", 0),
        ("sample.epub", "AllDoc release EPUB chapter", "epub", "TEXT_STRUCTURE", 0),
        ("sample.fb2", "AllDoc release FictionBook", "fb2", "TEXT_STRUCTURE", 0),
        ("sample.pages", "AllDoc release PDF page 2", "pages", "EMBEDDED_PREVIEW_ONLY", 1),
    ]


def png_size(data, max_width):
    if data[:8] != b"\x89PNG\r\n\x1a\n": raise AssertionError("PNG signature missing")
    offset = 8
    dimensions = None
    image_data = False
    while offset + 12 <= len(data):
        size = struct.unpack_from(">I", data, offset)[0]
        kind = data[offset + 4:offset + 8]
        end = offset + 12 + size
        if end > len(data): raise AssertionError("Truncated PNG chunk")
        body = data[offset + 8:offset + 8 + size]
        expected = struct.unpack_from(">I", data, offset + 8 + size)[0]
        if zlib.crc32(kind + body) & 0xffffffff != expected: raise AssertionError("PNG checksum mismatch")
        if kind == b"IHDR":
            if offset != 8 or size != 13: raise AssertionError("Invalid PNG header")
            dimensions = struct.unpack_from(">II", body)
        elif kind == b"IDAT": image_data |= size > 0
        elif kind == b"IEND":
            if size or end != len(data) or not image_data: raise AssertionError("Incomplete PNG")
            break
        offset = end
    else: raise AssertionError("PNG end marker missing")
    if dimensions is None or not 1 <= dimensions[0] <= max_width or not 1 <= dimensions[1] <= 8192:
        raise AssertionError(f"Unexpected preview dimensions: {dimensions}")
    return list(dimensions)


def digest(data): return hashlib.sha256(data).hexdigest()


def managed_output(output, root=ROOT):
    """Select a fresh managed run, or verify the inherited storage-manager lease."""
    runs = root / ".tmp/runs"
    inherited = os.environ.get("WORKSPACE_RUN_DIR")
    selected = output if output is not None else (Path(inherited) if inherited else runs / f"release-smoke-{time.time_ns()}")
    selected = Path(os.path.abspath(selected))
    if selected.parent != runs or not selected.name.replace("-", "").replace("_", "").isalnum():
        raise RuntimeError("--output must name a fresh direct child of .tmp/runs")
    if selected.resolve() != selected:
        raise RuntimeError("Release output cannot traverse a symlink")
    if inherited:
        if Path(inherited) != selected or not selected.is_dir() or (selected / ".closed").exists():
            raise RuntimeError("Release output must match the active workspace run")
        lock = selected / ".lock"
        if lock.is_symlink() or not lock.is_file():
            raise RuntimeError("Release output lacks a regular active lease")
        with lock.open("r+") as lease:
            try:
                fcntl.flock(lease, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                return selected, None
        raise RuntimeError("Release output lease is not held")
    if selected.exists():
        raise RuntimeError("--output must be fresh; completed or unclosed runs cannot be reused")
    command = [sys.executable, str(root / "scripts/workspace-storage.py"), "--root", str(root),
               "--run", selected.name, "--", sys.executable, str(Path(__file__).resolve())]
    return selected, command


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument("--prepare-only", action="store_true")
    parser.add_argument("--case", action="append", dest="selected_cases", metavar="FIXTURE",
                        help="select a fixture filename; repeat for several (default: all)")
    parser.add_argument("--format", action="append", dest="selected_formats", choices=("text", "json", "png"),
                        help="select an export format; repeat for several (default: all)")
    parser.add_argument("--output", type=Path, help="fresh managed run directory under .tmp/runs (default: generated name)")
    args = parser.parse_args()
    if not Path("api/document.schema.json").is_file(): parser.error("Run from the AllDoc project root")
    args.output, command = managed_output(args.output)
    if command is not None:
        command += ["--output", str(args.output)]
        if args.prepare_only: command.append("--prepare-only")
        if args.serial: command += ["--serial", args.serial]
        for name in args.selected_cases or []: command += ["--case", name]
        for mode in args.selected_formats or []: command += ["--format", mode]
        return subprocess.run(command).returncode
    fixtures = CORPUS
    all_cases = prepare(fixtures)
    available_names = {case[0] for case in all_cases}
    unknown = set(args.selected_cases or []) - available_names
    if unknown: parser.error("Unknown fixture(s): " + ", ".join(sorted(unknown)))
    cases = [case for case in all_cases if args.selected_cases is None or case[0] in args.selected_cases]
    formats = [mode for mode in ("text", "json", "png")
               if args.selected_formats is None or mode in args.selected_formats]
    selection = {"cases": [case[0] for case in cases], "formats": formats,
                 "availableCases": [case[0] for case in all_cases],
                 "fullExpectedChecks": len(all_cases) * 3,
                 "fullMatrix": len(cases) == len(all_cases) and len(formats) == 3}
    inputs = {name: {"path": str(fixture_path(fixtures, name)),
                     "sha256": digest(fixture_path(fixtures, name).read_bytes())} for name, *_ in cases}
    (args.output / "fixtures.json").write_text(json.dumps(inputs, indent=2) + "\n")
    (args.output / "selection.json").write_text(json.dumps(selection, indent=2) + "\n")
    if args.prepare_only:
        print(f"Prepared {len(cases)} document cases; shared generated fixtures: {fixtures}; inputs: {args.output / 'fixtures.json'}")
        return
    try:
        from jsonschema import Draft202012Validator
    except ImportError:
        parser.error("Install jsonschema or run: uv run scripts/check-release.py")
    validator = Draft202012Validator(json.loads(Path("api/document.schema.json").read_text()))
    adb = ["adb"] + (["-s", args.serial] if args.serial else [])
    def device(*command): return subprocess.check_output(adb + list(command), timeout=30, text=True).strip()
    installed = device("shell", "dumpsys", "package", PACKAGE)
    if "versionName=" not in installed: raise RuntimeError("AllDoc is not installed")
    if "DEBUGGABLE" in installed: raise RuntimeError("Install the release APK before this post-R8 check")
    apk_paths = [line.removeprefix("package:") for line in device("shell", "pm", "path", PACKAGE).splitlines()]
    report = {"package": PACKAGE, "release": True, "sdk": device("shell", "getprop", "ro.build.version.sdk"),
              "serial": device("get-serialno"), "packageDumpSha256": digest(installed.encode()),
              "installedApkSha256": [device("shell", "sha256sum", path).split()[0] for path in apk_paths],
              "schemaSha256": digest(Path("api/document.schema.json").read_bytes()),
              "selection": selection, "fullMatrixPassed": False,
              "expectedChecks": len(cases) * len(formats), "passed": False, "results": [
                  {"file": name, "inputPath": inputs[name]["path"], "inputSha256": inputs[name]["sha256"],
                   "checks": {mode: {"status": "not_run"} for mode in formats}}
                  for name, *_ in cases]}
    (args.output / "package.txt").write_text(installed)
    def save_report():
        report["completedChecks"] = sum(check["status"] in ("passed", "failed")
            for case in report["results"] for check in case["checks"].values())
        (args.output / "report.json").write_text(json.dumps(report, indent=2) + "\n")
    save_report()
    try:
        for (name, expected, document_format, fidelity, page), case in zip(cases, report["results"]):
            if digest(fixture_path(fixtures, name).read_bytes()) != inputs[name]["sha256"]:
                raise AssertionError(f"Release fixture changed during checks: {name}")
            for mode, detail in case["checks"].items():
                detail["status"] = "running"
                started = time.monotonic()
                command = [sys.executable, "scripts/alldoc-export.py", str(fixture_path(fixtures, name)), "--format", mode,
                           "--page", str(page), "--width", "256", "--theme", "original"]
                if args.serial: command += ["--serial", args.serial]
                try:
                    completed = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=130)
                    (args.output / f"{name}.{mode}").write_bytes(completed.stdout)
                    detail["artifactPath"] = f"{name}.{mode}"
                    if completed.stderr: (args.output / f"{name}.{mode}.stderr.txt").write_bytes(completed.stderr)
                    detail.update(bytes=len(completed.stdout), sha256=digest(completed.stdout), exitCode=completed.returncode)
                    if completed.returncode: raise RuntimeError(completed.stderr.decode(errors="replace")[-3000:] or f"Export exited {completed.returncode}")
                    if mode == "text":
                        text = " ".join(completed.stdout.decode("utf-8").split())
                        if expected not in text: raise AssertionError("Expected text missing")
                        if name.endswith(".pages") and not text.startswith("[Saved embedded preview;"):
                            raise AssertionError("iWork text lost preview provenance")
                    elif mode == "json":
                        document = json.loads(completed.stdout)
                        validator.validate(document)
                        if document["format"].lower() != document_format or document["fidelity"] != fidelity or document["truncated"]:
                            raise AssertionError("Wrong format, fidelity or unexpected truncation")
                        text = " ".join(b["text"] for section in document["sections"] for b in section["blocks"])
                        if expected not in " ".join(text.split()): raise AssertionError("JSON content missing")
                        if name.endswith(".pages") and (document.get("contentSource") != "embedded-preview" or document.get("previewPart") != "QuickLook/Preview.pdf"):
                            raise AssertionError("iWork JSON lost preview provenance")
                        if name.endswith(".md") and (document.get("continuous") is not True or document.get("pageCount") != 1):
                            raise AssertionError("Markdown lost its single continuous logical page")
                        detail["format"] = document["format"]; detail["fidelity"] = document["fidelity"]
                    else:
                        detail["dimensions"] = png_size(completed.stdout, 256)
                    if name.endswith(".md") and mode in ("text", "json") and "**formatted content**" in completed.stdout.decode("utf-8"):
                        raise AssertionError("Markdown exported raw emphasis markers instead of semantic text")
                    detail["status"] = "passed"
                    print(f"PASS {name} {mode}", flush=True)
                except Exception as error:
                    detail.update(status="failed", error=str(error))
                    if isinstance(error, subprocess.TimeoutExpired):
                        for suffix, partial in ((mode, error.stdout), (mode + ".stderr.txt", error.stderr)):
                            if partial:
                                target = f"{name}.{mode}" if suffix == mode else f"{name}.{suffix}"
                                (args.output / target).write_bytes(partial if isinstance(partial, bytes) else partial.encode())
                    print(f"FAIL {name} {mode}: {error}", file=sys.stderr, flush=True)
                finally:
                    detail["seconds"] = round(time.monotonic() - started, 3)
                    save_report()
            case["passed"] = all(check["status"] == "passed" for check in case["checks"].values())
        final_paths = [line.removeprefix("package:") for line in device("shell", "pm", "path", PACKAGE).splitlines()]
        report["finalInstalledApkSha256"] = [device("shell", "sha256sum", path).split()[0] for path in final_paths]
        report["artifactUnchanged"] = report["finalInstalledApkSha256"] == report["installedApkSha256"]
        report["fixturesUnchanged"] = all(digest(fixture_path(fixtures, name).read_bytes()) == inputs[name]["sha256"] for name, *_ in cases)
        report["passed"] = report["artifactUnchanged"] and report["fixturesUnchanged"] and all(case["passed"] for case in report["results"])
        report["fullMatrixPassed"] = selection["fullMatrix"] and report["passed"]
        if not report["passed"]: raise RuntimeError(f"Release qualification failed; inspect {args.output / 'report.json'}")
    except Exception as error:
        report["passed"] = False; report["fullMatrixPassed"] = False; report["error"] = str(error)
        raise
    finally:
        save_report()
    print(f"Post-R8 checks passed ({report['expectedChecks']}/{selection['fullExpectedChecks']} matrix checks); "
          f"report: {args.output / 'report.json'}")


if __name__ == "__main__":
    try: sys.exit(main())
    except (AssertionError, OSError, RuntimeError, subprocess.SubprocessError, ValueError) as error:
        print(str(error), file=sys.stderr); sys.exit(1)
