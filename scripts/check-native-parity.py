#!/usr/bin/env python3
"""Compare one actual owned-window PNG against a retained AllDoc physical capture.

    python3 scripts/check-native-parity.py compare --actual capture.json
    python3 scripts/check-native-parity.py self-control

The actual capture record supplies view, mode, zoom, sourceSha256, apkSha256,
png (relative to the record), and sha256 (of the PNG). Views are dark-fit,
dark-copy-detail, dark-detail-0 through -4 (ADAPTIVE mixed PDF, 1x fit/6x
detail), and present-zoom-shown/hidden/restored (PRESENT, 2.25x). Capture
provenance comes from the producer. This tool verifies frame bytes and compares
pixels at the original resolution. Only an exact RGBA window match exits 0 in
compare mode. Use matching viewport, orientation, insets and capture pose.
"""

import argparse
import hashlib
import io
import json
import re
import sys
import tarfile
from functools import reduce
from pathlib import Path

from PIL import Image, ImageChops


ROOT = Path(__file__).resolve().parents[1]
QA = ROOT / ".work/qualification"
PDF = QA / "3e-dark-detail-actual01"
SESSION = "alldoc-dark-detail-3e0606-0ba231cb5ebc4a32b9e80afd1ab8aa18"
DOCK = (QA / "ordinary-shown-dock-gap-test-20261205/RD-PHYSICAL-QA-01"
        / "ORDINARY-MAIN-SHOWN-DOCK-GAP-01/original-evidence")
PDF_REPORT = "c079bc028e2080436fc6f07410c54b226a1174801cf83eff76f2e8cd5402c8dc"
PDF_ARCHIVE = "796ec1cb90a650ee2fea35548372a0999765c36df56584e005752da580644de6"
DOCK_REPORT = "2346d23742ed0f0a17e589151f8fa512d98ad355bee15bab706a93e6fea75e16"
PDF_VIEWS = ("dark-fit", "dark-copy-detail", *(f"dark-detail-{i}" for i in range(5)))
DOCK_VIEWS = ("present-zoom-shown", "present-zoom-hidden", "present-zoom-restored")
WINDOW = (1080, 2400)


def verified(data, digest):
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f"byte digest differs from {digest}")
    return data


def png(data, digest):
    with Image.open(io.BytesIO(verified(data, digest))) as im:
        if im.format != "PNG" or im.size != WINDOW or im.n_frames != 1:
            raise ValueError(f"expected one {WINDOW} PNG frame, received {im.format} {im.size}")
        return im.convert("RGBA")


def rect(text):
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", text)
    if not match:
        raise ValueError(f"invalid reference rectangle {text}")
    x, y, right, bottom = map(int, match.groups())
    if not (0 <= x < right <= WINDOW[0] and 0 <= y < bottom <= WINDOW[1]):
        raise ValueError(f"reference rectangle outside capture {text}")
    return x, y, right, bottom


def baseline(view):
    """Read measurements only from pinned original reports, never from the actual."""
    if view in DOCK_VIEWS:
        report = json.loads(verified((DOCK / "receipt.json").read_bytes(), DOCK_REPORT))
        record = next(row for row in report["captures"] if row["phase"] == view)
        image = png((DOCK / record["png"]).read_bytes(), record["sha256"])
        geometry = report["edgeGeometry"]
        patches = [(p["name"], rect(p["boundsOnScreen"]), p["authoredArgb"],
                    report["authoredPixels"][view][p["name"]]) for p in geometry["probes"]]
        dock = None if view == "present-zoom-hidden" else rect(geometry["shownDockBoundsOnScreen"])
        return image, record["sha256"], (report["sourceSha256"], "PRESENT", 2.25), patches, dock

    report = json.loads(verified((PDF / SESSION / "report.json").read_bytes(), PDF_REPORT))
    phase = next(row for row in report["phases"] if row["phase"] == view)
    with tarfile.open(fileobj=io.BytesIO(verified((PDF / "original.tar.xz").read_bytes(),
                                                  PDF_ARCHIVE)), mode="r:xz") as archive:
        member = f"{SESSION}/{view}.png"
        with archive.extractfile(member) as stream:
            image = png(stream.read(), phase["png"]["sha256"])
    patches = []
    for p in phase["samples"]:
        x, y, r, b = rect(p["windowBounds"])
        patches.append((p["name"], (x, y, r, b), p["expected"], (r - x) * (b - y)))
    # Inside the letter i of "First" and immediately adjacent paper. The
    # physical report also probes a separate vector stroke, which is not text.
    if view in ("dark-fit", "dark-fit-return", "dark-copy-detail", "dark-after-copy"):
        x, paper_x, y = (172, 184, 920) if phase["zoom"] == 1 else (344, 407, 1325)
        for name, left, color in (("glyph-i", x, "ffeeeeee"), ("glyph-paper", paper_x, "ff000000")):
            patches.append((name, (left, y, left + 5, y + 5), color, 25))
    return (image, phase["png"]["sha256"], (report["sourceSha256Before"], phase["mode"],
            phase["zoom"]), patches, None)


def dock_bounds(image):
    """Cross-sections through the straight dock edges on two solid artwork fields."""
    pixels = image.load()
    artwork = {(114, 55, 154, 255), (24, 87, 182, 255)}
    xs = [x for x in range(image.width) if pixels[x, 2310] not in artwork]
    ys = [y for y in range(2200, image.height) if pixels[300, y] not in artwork]
    if not xs and not ys:
        return None
    if not xs or not ys:
        return "incomplete dock edges"
    return (xs[0], ys[0], xs[-1] + 1, ys[-1] + 1)


def patch_count(image, box, rgba):
    return sum(n for n, color in image.crop(box).getcolors() if color == rgba)


def measure(view, reference, actual):
    image, digest, _, patches, dock = reference
    failures = {}
    for name, box, argb, count in patches:
        rgba = tuple(bytes.fromhex(argb[2:] + argb[:2]))
        retained = patch_count(image, box, rgba)
        if retained != count:
            raise ValueError(f"baseline {view}/{name} has {retained} qualifying pixels, expected {count}")
        found = patch_count(actual, box, rgba)
        if found != count:
            failures[name] = {"expected": count, "actual": found, "rgba": bytes(rgba).hex(), "box": box}
    bounds = {}
    if view in DOCK_VIEWS:
        if dock_bounds(image) != dock:
            raise ValueError(f"retained {view} pixels disagree with dock receipt")
        observed = dock_bounds(actual)
        bounds = {"expectedDock": dock, "actualDock": observed}
        if observed != dock:
            failures["dock"] = bounds
    difference = reduce(ImageChops.lighter, ImageChops.difference(image, actual).split())
    changed = image.width * image.height - difference.histogram()[0]
    status = ("REGION_MISMATCH" if failures else
              "SAMPLES_MATCH_WINDOW_DIFFERS" if changed else "EXACT_WINDOW_MATCH")
    return {"status": status, "view": view, "referencePngSha256": digest,
            "changedPixels": changed, "differenceBounds": difference.getbbox(),
            "patchCount": len(patches), "failedMeasurements": failures, **bounds}


def local(path):
    path = path.resolve()
    if not path.is_relative_to(ROOT):
        raise ValueError(f"capture evidence must be inside {ROOT}")
    return path


def compare(path):
    path = local(path)
    raw = path.read_bytes()
    record = json.loads(raw)
    view = record["view"]
    if view not in PDF_VIEWS + DOCK_VIEWS:
        raise ValueError(f"unknown view {view!r}")
    reference = baseline(view)
    context = record["sourceSha256"], record["mode"], record["zoom"]
    if context != reference[2] or type(record["zoom"]) not in (float, int):
        raise ValueError(f"actual fixture/mode/zoom must match {reference[2]}")
    if not re.fullmatch(r"[0-9a-f]{64}", record["apkSha256"]):
        raise ValueError("missing or invalid producer APK digest")
    data = local(path.parent / record["png"]).read_bytes()
    result = measure(view, reference, png(data, record["sha256"]))
    return {**result, "scope": "pixel comparison of supplied capture",
            "producerReportedApkSha256": record["apkSha256"], "actualPngSha256": record["sha256"],
            "actualRecordSha256": hashlib.sha256(raw).hexdigest()}


def self_control():
    """Only compare preexisting physical captures. Write no images or receipts."""
    checks = {}
    for view in PDF_VIEWS + DOCK_VIEWS:
        reference = baseline(view)
        if measure(view, reference, reference[0])["status"] != "EXACT_WINDOW_MATCH":
            raise ValueError(f"retained {view} failed its receipt")
    for view, other, expected, required_failures in (
            ("dark-copy-detail", "dark-after-copy", "EXACT_WINDOW_MATCH", ()),
            ("dark-fit", "dark-fit-return", "SAMPLES_MATCH_WINDOW_DIFFERS", ()),
            ("dark-detail-0", "dark-detail-2", "REGION_MISMATCH", ("image-white",)),
            ("dark-fit", "original-fit", "REGION_MISMATCH", ("glyph-i", "glyph-paper")),
            ("present-zoom-shown", "present-zoom-hidden", "REGION_MISMATCH", ("dock",))):
        result = measure(view, baseline(view), baseline(other)[0])
        checks[f"{view} vs {other}"] = result
        if result["status"] != expected or not set(required_failures) <= result["failedMeasurements"].keys():
            raise ValueError(f"historical control expected {expected}: {result}")
    return {"status": "HISTORICAL_CONTROLS_ONLY", "retainedViews": len(PDF_VIEWS + DOCK_VIEWS),
            "checks": checks}


def main():
    cli = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = cli.add_subparsers(dest="command", required=True)
    commands.add_parser("self-control")
    commands.add_parser("compare").add_argument("--actual", type=Path, required=True)
    args = cli.parse_args()
    try:
        result = self_control() if args.command == "self-control" else compare(args.actual)
    except (OSError, ValueError, TypeError, KeyError, StopIteration, tarfile.TarError) as exc:
        print(json.dumps({"status": "EVIDENCE_ERROR", "error": str(exc)}), file=sys.stderr)
        return 2
    print(json.dumps(result))
    return int(args.command == "compare" and result["status"] != "EXACT_WINDOW_MATCH")


if __name__ == "__main__":
    sys.exit(main())
