"""SOURCE_PREP_NOT_RUNTIME_BOUND. Exactly two typed evidence recipes; no transport at import."""
import hashlib
import json
import math
import re
import struct
import zlib
from pathlib import Path

APP = "app.smallthingz.alldoc"
TESTS = APP + ".test"
WORKSHEET = APP + ".ui.NativeWorksheetCopyUiTest#populatedLightLandscapePanSelectionCopiesExactTsv"
BOTH_STRIPS = APP + ".ui.OrdinaryMainActivityFullscreenTest#ordinaryPresentZoomedArtworkReachesBothReclaimedSystemStrips"
SELECTORS = (WORKSHEET, BOTH_STRIPS)
SELECTOR = WORKSHEET  # Frozen worksheet validator's exact singleton.
CAPTURES = ("ready", "panned", "selected")
ARTIFACTS = ("report.json",) + tuple(name + ".png" for name in CAPTURES)
INPUT_SHA = "5a1c01ae817f130834ae50f26279897a3b5db001f64fd43789ff3282ac0121b3"
PACKAGES = {APP: (None, None), TESTS: (None, None)}
MAX_CAPTURE_PIXELS = 16_777_216
MAX_PNG_BYTES = 80 * 1024 * 1024
MAX_PNG_CHUNKS = 32_768
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
FULLSCREEN_PHASES = ("home-before", "present-zoom-shown", "present-zoom-hidden", "present-zoom-restored", "home-restored")

def require(condition, message):
    if not condition:
        raise RuntimeError(message)

def strict_json(payload):
    def pairs(items):
        result = {}
        for key, value in items:
            if key in result:
                raise ValueError("Duplicate JSON member: " + key)
            result[key] = value
        return result
    def constant(value):
        raise ValueError("Non-finite JSON number: " + value)
    return json.loads(payload, object_pairs_hook=pairs, parse_constant=constant)

def is_sha256(value):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value) is not None


def verify_png(payload, expected_dimensions):
    if not (len(PNG_SIGNATURE) <= len(payload) <= MAX_PNG_BYTES and payload.startswith(PNG_SIGNATURE)):
        raise ValueError("PNG signature or byte bound failed")
    view = memoryview(payload)
    offset = len(PNG_SIGNATURE)
    idat_bytes = 0
    idat_seen = False
    idat_closed = False
    palette = False
    for index in range(MAX_PNG_CHUNKS):
        if len(payload) - offset < 12:
            break
        length, kind = struct.unpack_from(">I4s", view, offset)
        start = offset + 8
        end = start + length
        if end + 4 > len(payload) or not re.fullmatch(rb"[A-Za-z]{2}[A-Z][A-Za-z]", kind):
            raise ValueError("PNG chunk has an invalid type or length")
        if zlib.crc32(view[offset + 4:end]) != struct.unpack_from(">I", view, end)[0]:
            raise ValueError(f"PNG {kind.decode('ascii')} chunk CRC mismatch")
        offset = end + 4
        if index == 0:
            if kind != b"IHDR" or length != 13:
                raise ValueError("PNG must start with one 13-byte IHDR")
            width, height, depth, color, compression, filtering, interlace = struct.unpack_from(">IIBBBBB", view, start)
            if (width, height) != expected_dimensions:
                raise ValueError("PNG dimensions differ from the committed window")
            depths = {0: (1, 2, 4, 8, 16), 2: (8, 16), 3: (1, 2, 4, 8), 4: (8, 16), 6: (8, 16)}
            if depth not in depths.get(color, ()) or compression != 0 or filtering != 0 or interlace not in (0, 1):
                raise ValueError("PNG IHDR has invalid sample or encoding fields")
        elif kind == b"PLTE":
            max_entries = 2 ** depth if color == 3 else 256
            if palette or idat_seen or color in (0, 4) or not (
                    0 < length <= 3 * max_entries and length % 3 == 0):
                raise ValueError("PNG palette is invalid or out of order")
            palette = True
        elif kind == b"IDAT":
            if idat_closed or (color == 3 and not palette):
                raise ValueError("PNG image data is out of order")
            idat_seen = True
            idat_bytes += length
        elif kind == b"IEND":
            if length != 0 or not idat_bytes or offset != len(payload):
                raise ValueError("PNG end is premature, malformed or followed by other data")
            return width, height
        else:
            if kind[:1].isupper() or kind in (b"acTL", b"fcTL", b"fdAT"):
                raise ValueError("PNG contains an unexpected critical or animation chunk")
            idat_closed = idat_seen
    raise ValueError("PNG is truncated, missing IEND or over its chunk bound")


def worksheet_report_pass(report, nonce):
    require(isinstance(report, dict), "Report object required")
    require(type(report.get("schema")) is int and report["schema"] == 1 and report.get("nonce") == nonce and
            report.get("selector") == SELECTOR.removeprefix(APP + ".ui.") and report.get("status") == "passed" and
            not any(k.startswith("failure") for k in report), "Exact native success receipt required")
    require(is_sha256(PACKAGES[APP][1]) and is_sha256(PACKAGES[TESTS][1]) and
            report.get("appSha256") == PACKAGES[APP][1] and report.get("testsSha256") == PACKAGES[TESTS][1], "Actual bound pair required")
    require(report.get("appTheme") == "LIGHT" and report.get("documentMode") == "ORIGINAL" and
            report.get("sourceSha256Before") == report.get("sourceSha256After") == INPUT_SHA and
            report.get("sourceBytes") == 580287, "Authored workbook/appearance differs")
    for key in ("actualDisplayLandscapeQualified", "exactTsvCopied", "clipboardRestored", "orientationRestored",
                "sourceUnchanged", "panAndVisibleSelectionPixelsPassed"):
        require(report.get(key) is True, "Native assertion missing: " + key)
    for key in ("localWideViewOnly", "physicalSensorPostureClaim", "performanceQualified"):
        require(report.get(key) is False, "Claim scope differs: " + key)
    require(report.get("selectedRange") == "B6:C7" and report.get("expectedTsv") == "61\t62\n73\t74\n", "Exact authored TSV differs")
    before, during = report["orientationBefore"], report["orientationDuring"]
    require(type(before["requested"]) is int and before["configuration"] == 1 and
            type(before["displayRotation"]) is int and before["displayRotation"] in range(4) and
            type(before["taskId"]) is int and before["taskId"] > 0 and
            type(before["densityDpi"]) is int and before["densityDpi"] > 0 and
            type(before["fontScale"]) in (int, float) and math.isfinite(before["fontScale"]) and before["fontScale"] > 0,
            "Original portrait ownership fields missing")
    require(during["requested"] == 0 and during["configuration"] == 2 and
            type(during["displayRotation"]) is int and during["displayRotation"] in range(4) and
            during["displayRotation"] != before["displayRotation"], "Actual display rotation required")
    for w, h in (("displayWidth", "displayHeight"), ("windowWidth", "windowHeight")):
        require(type(during[w]) is int and type(during[h]) is int and during[w] > during[h] > 0, "Actual landscape size required")
    def rectangle(value):
        require(isinstance(value, str) and re.fullmatch(r"-?\d+ -?\d+ -?\d+ -?\d+", value), "Rect.flattenToString required")
        a = tuple(map(int, value.split())); require(a[0] < a[2] and a[1] < a[3], "Empty rectangle"); return a
    def inside(outer, inner):
        return outer[0] <= inner[0] < inner[2] <= outer[2] and outer[1] <= inner[1] < inner[3] <= outer[3]
    def pose(value):
        m = re.fullmatch(r"SheetPosition\(sheet=(\d+), x=([^,]+), y=([^,]+), zoom=([^,]+)\)", value)
        require(m is not None, "Exact sheet pose required")
        sheet = int(m[1]); nums = tuple(float(m[i]) for i in (2, 3, 4));require(all(math.isfinite(v) for v in nums), "Finite pose required")
        return (sheet, *nums)
    phases = report["phases"]
    require(isinstance(phases, list) and len(phases) == 3 and [v["phase"] for v in phases] == list(CAPTURES), "Exact ordered three phases required")
    positions = [pose(v["pose"]) for v in phases]; sheet = positions[0][0]
    require(positions[0][1:] == (0.0, 0.0, 1.0) and positions[1][0] == sheet and
            abs(positions[1][1]) <= .001 and positions[1][2] > 0 and positions[1][3] == 1.0 and
            positions[1] == positions[2], "Real pan then stable selected pose required")
    expected_ranges = [f"SheetCellRange(sheet={sheet}, firstRow={r}, firstColumn={c}, lastRow={r}, lastColumn={c})"
                       for r in (5, 6) for c in (1, 2, 4)]
    paint = math.ceil(9 * before["densityDpi"] / 160 + 2)
    for index, (phase, name) in enumerate(zip(phases, CAPTURES)):
        require(phase["status"] == "captured-before-scoring" and phase["png"] == name + ".png" and is_sha256(phase["sha256"]), "Original captured phase/hash required")
        window = rectangle(phase["window"]); w, h = window[2]-window[0], window[3]-window[1]
        require(w > 0 and h > 0 and w*h <= MAX_CAPTURE_PIXELS, "Bounded owned capture required")
        require(phase["selection"] == ("B6:C7" if index == 2 else None), "Selection phase differs")
        if index == 2:
            box = rectangle(phase["copyRawScreenBounds"]); minimum = int(48 * before["densityDpi"] / 160)
            require(box[2]-box[0] >= minimum and box[3]-box[1] >= minimum, "Raw visible Copy target dimensions required")
        else: require(phase["copyRawScreenBounds"] is None, "Unexpected Copy before selection")
        cells = phase["cells"];require(isinstance(cells, list) and len(cells) == 6 and [c["range"] for c in cells] == expected_ranges, "Fixed six authored cell probes required")
        for i, cell in enumerate(cells):
            roi = rectangle(cell["roi"]);require(inside((0, 0, w, h), roi), "Cell ROI outside PNG")
            mapping = cell["mapping"];require(isinstance(mapping, list) and len(mapping) == 8 and all(type(v) in (int,float) and math.isfinite(v) for v in mapping), "Cell mapping malformed")
            require(mapping[6:] == [roi[2]-roi[0], roi[3]-roi[1]] and cell["fillPaintExclusionPx"] == paint, "Cell dimensions/paint exclusion differs")
            if i in (2, 5):require(cell["fillInteriorInRoi"] is None, "E control must not acquire selected-fill witness")
            else:require(inside((0, 0, roi[2]-roi[0], roi[3]-roi[1]), rectangle(cell["fillInteriorInRoi"])), "Fixed selected-fill interior outside ROI")
    require(rectangle(phases[0]["cells"][0]["roi"])[1] != rectangle(phases[1]["cells"][0]["roi"])[1], "No visible vertical pan movement")
    for a, b in zip(phases[1]["cells"], phases[2]["cells"]):
        require(all(a[k] == b[k] for k in ("range", "mapping", "fillInteriorInRoi", "fillPaintExclusionPx")),
                "Panned/selected cell-local mapping and fill interior must remain exact")
    witnesses = report["selectedFillWitnesses"]; selected = [c for i,c in enumerate(phases[2]["cells"]) if i not in (2,5)]
    require(isinstance(witnesses,list) and len(witnesses)==4, "Four nonvacuous fill witnesses required")
    for witness, cell in zip(witnesses, selected):
        rect = rectangle(cell["fillInteriorInRoi"]); area = (rect[2]-rect[0])*(rect[3]-rect[1])
        require(witness["range"] == cell["range"] and witness["interiorInRoi"] == cell["fillInteriorInRoi"] and
                witness["paintExclusionPx"] == paint and type(witness["interiorPixels"]) is int and witness["interiorPixels"] == area >= 10,
                "Fixed interior witness differs")
        background, changed = witness["authoredBackgroundPixels"], witness["changedBackgroundPixels"]
        require(type(background) is int and type(changed) is int and max(10,(area+1)//2) <= background <= area and
                10 <= changed <= background, "Nonvacuous authored-background fill change required")
    return True


def report_contract_pass(report, nonce):
    try:
        return worksheet_report_pass(report, nonce)
    except (ValueError, RuntimeError, KeyError, TypeError, IndexError, AttributeError, OverflowError):
        return False


def collect_worksheet_evidence(command, directory, nonce):
    collection = {"reportPass": False, "artifactsVerified": False, "artifacts": {}, "errors": []}
    declarations = {}
    report = None
    for filename in ARTIFACTS:
        path = f"{directory}/{filename}"
        item = collection["artifacts"][filename] = {"devicePath": path, "verified": False}
        try:
            status, payload, err = command(f"evidence-{filename}", "exec-out", "run-as", APP,
                                           "cat", path, output_name=filename)
            if status != 0 or err or not payload:
                raise ValueError("Artifact was not readable")
            digest = hashlib.sha256(payload).hexdigest()
            item.update(path=filename, bytes=len(payload), sha256=digest)
            hash_exit, hash_out, hash_err = command(f"evidence-hash-{filename}", "exec-out",
                                                     "run-as", APP, "sha256sum", path)
            if hash_exit != 0 or hash_err or hash_out.split() != [digest.encode(), path.encode()]:
                raise ValueError("Collected SHA-256 did not match the on-device file")
            if filename == "report.json":
                report = strict_json(payload)
                if not isinstance(report, dict) or report.get("nonce") != nonce:
                    raise ValueError("Native report nonce did not match this invocation")
                phases = report.get("phases", [])
                if isinstance(phases, list):
                    for name in CAPTURES:
                        rows = [v for v in phases if isinstance(v, dict) and v.get("phase") == name]
                        if len(rows) != 1: continue
                        row = rows[0]
                        window = row.get("window")
                        if not isinstance(window, str) or not re.fullmatch(r"-?\d+ -?\d+ -?\d+ -?\d+", window): continue
                        left, top, right, bottom = map(int, window.split())
                        if right > left and bottom > top and (right-left)*(bottom-top) <= MAX_CAPTURE_PIXELS:
                            declarations[name + ".png"] = ((right-left, bottom-top), row.get("sha256"))
                collection["reportedStatus"] = report.get("status")
                collection["reportPass"] = report_contract_pass(report, nonce)
                if not collection["reportPass"]:
                    collection["errors"].append("Native report did not verify the Light/landscape pan-selection TSV contract")
            else:
                if filename not in declarations:
                    raise ValueError("Report lacks exact committed capture dimensions")
                dimensions, declared_png = declarations[filename]
                verify_png(payload, dimensions)
                if digest != declared_png:
                    raise ValueError("PNG differs from original producer declaration")
            item["verified"] = True
        except (OSError, ValueError, KeyError, TypeError, IndexError, AttributeError, RuntimeError) as error:
            item["reason"] = str(error)
            collection["errors"].append(f"{filename}: {error}")
    collection["artifactsVerified"] = all(item["verified"] for item in collection["artifacts"].values())
    return collection


def ordinary_extras(selector, nonce, expected_activity):
    require(selector == BOTH_STRIPS, "Exact BOTH_SYSTEM_STRIPS selector required; no class/gap fallback")
    require(re.fullmatch(r"[0-9a-f]{32}", nonce), "Fresh 32-hex nonce required")
    match = re.fullmatch(r"ActivityRecord\{[0-9a-f]+ u0 ([A-Za-z_][A-Za-z0-9_.]*)/[A-Za-z0-9_.$]+ t[1-9][0-9]*\}", expected_activity)
    require(match and match[1] not in (APP, TESTS, APP + ".uiqa", "android", "com.android.systemui"),
            "Exact ordinary external caller required")
    return ("-e", "alldocOrdinaryFullscreen", "true", "-e", "alldocOrdinaryCallerPackage", match[1],
            "-e", "alldocEvidenceNonce", nonce)


def both_strips_report(report, nonce):
    require(report["schema"] == 1 and report["selector"] == BOTH_STRIPS and report["nonce"] == nonce
            and report["scope"] == "owned MainActivity window pixels and delivered insets"
            and report["captureStatus"] == "captured" and "failure" not in report,
            "No complete BOTH_STRIPS native receipt")
    require(type(report["visibleHomeStatusTop"]) is int and report["visibleHomeStatusTop"] >= 9
            and type(report["visibleHomeNavigationBottom"]) is int and report["visibleHomeNavigationBottom"] >= 9,
            "Actual both system strips must be at least nine pixels; unsupported is not PASS")
    require("qualificationScope" not in report, "Gap-only qualification cannot stand for BOTH_STRIPS")
    require(is_sha256(report["sourceSha256"]) and report["sourceAfterSha256"] == report["sourceSha256"],
            "Authored source changed or absent")
    captures = report["captures"]
    require(isinstance(captures, list) and [row["phase"] for row in captures] == list(FULLSCREEN_PHASES),
            "Five original frames in exact order required")
    require(all(row["png"] == row["phase"] + ".png" and is_sha256(row["sha256"])
                and type(row["bytes"]) is int and 0 < row["bytes"] <= MAX_PNG_BYTES
                and type(row["width"]) is int and type(row["height"]) is int
                and 0 < row["width"] * row["height"] <= MAX_CAPTURE_PIXELS for row in captures),
            "Malformed original capture declaration")
    first, last = captures[0], captures[-1]
    for key in ("decorBoundsOnScreen", "cutoutMode", "status", "navigation", "caption", "orientation", "requestedOrientation", "cutouts"):
        require(first[key] == last[key], "Original Home insets/orientation not restored: " + key)
    shown = captures[1:4]
    require(all(row["pose"] == shown[0]["pose"] and row["pageGeometry"] == shown[0]["pageGeometry"]
                and row["pageBounds"] == shown[0]["pageBounds"] for row in shown),
            "Zoomed authored fixed pose/geometry differs across captures")
    require([row["controlsShown"] for row in shown] == [True, False, True],
            "Shown/hidden/restored controls order differs")
    pixels = report["authoredPixels"]
    require(set(pixels) == set(FULLSCREEN_PHASES[1:4]), "All three authored pixel phases required")
    keys = {"body", "top-left", "top-right", "bottom-left", "bottom-right",
            "below-dock-bottom-left", "below-dock-bottom-right"}
    for phase, samples in pixels.items():
        require(set(samples) == keys and all(type(v) is int and 0 <= v <= 25 for v in samples.values()),
                "Exact 25-sample authored probes required")
        require(samples["body"] == 25 and samples["below-dock-bottom-left"] == 25
                and samples["below-dock-bottom-right"] == 25, "Authored body/below-dock pixel failure")
        hidden = phase == "present-zoom-hidden"
        require(samples["top-left"] == samples["top-right"] == (25 if hidden else 0),
                "Status-strip authored pixel oracle failed")
        if hidden:
            require(samples["bottom-left"] == samples["bottom-right"] == 25,
                    "Hidden navigation-strip authored pixel oracle failed")
    return True


def collect_both_strips(command, directory, nonce):
    result = {"reportPass": False, "artifactsVerified": False, "artifacts": {}, "errors": []}
    declarations = {}
    for name in ("receipt.json",) + tuple(phase + ".png" for phase in FULLSCREEN_PHASES):
        item = result["artifacts"][name] = {"verified": False}
        try:
            path = directory + "/" + name
            status, raw, err = command("evidence-" + name, "exec-out", "run-as", APP, "cat", path, output_name=name)
            require(status == 0 and not err and raw, "Original artifact unreadable")
            digest = hashlib.sha256(raw).hexdigest()
            item.update(path=name, bytes=len(raw), sha256=digest)
            status, remote, err = command("evidence-hash-" + name, "exec-out", "run-as", APP, "sha256sum", path)
            require(status == 0 and not err and remote.split() == [digest.encode(), path.encode()],
                    "Original on-device artifact hash differs")
            if name == "receipt.json":
                report = strict_json(raw)
                require(report.get("nonce") == nonce and report.get("selector") == BOTH_STRIPS,
                        "Evidence owner/nonce differs")
                for row in report.get("captures", []):
                    if isinstance(row, dict) and row.get("phase") in FULLSCREEN_PHASES:
                        declarations[row["phase"] + ".png"] = row
                result["reportPass"] = both_strips_report(report, nonce)
            else:
                row = declarations[name]
                verify_png(raw, (row["width"], row["height"]))
                require(digest == row["sha256"] and len(raw) == row["bytes"], "Original PNG declaration differs")
            item["verified"] = True
        except Exception as error:
            result["errors"].append(name + ": " + str(error))
    result["artifactsVerified"] = all(row["verified"] for row in result["artifacts"].values())
    return result


