"""Source-pinned consumer for the required-miss worksheet diagnostic."""

import json
import math
import re
import struct
import zlib

APP = "app.smallthingz.alldoc"
TESTS = APP + ".test"
RUNNER = TESTS + "/androidx.test.runner.AndroidJUnitRunner"
SELECTOR = APP + ".ui.PhysicalWorksheetGestureTest#populatedWorksheetReportsRequiredMissAndFirstCommittedCoverage"
CASE = "required-miss-first-coverage"
INPUT_SHA = "5a1c01ae817f130834ae50f26279897a3b5db001f64fd43789ff3282ac0121b3"
INPUT_BYTES = 580287
CLOCK = "System.nanoTime"
MAX_PNG = 17_000_000
MAX_REPORT = 32 * 1024 * 1024
MAX_PIXELS = 4_000_000
RAW_NAME = re.compile(r"(miss|revisit)-[0-7]-(raw|rejected)\.png")
STAGES = (
    "SELECTED", "IO_ENTER", "PERMIT_START", "PERMIT_ACQUIRED", "MONITOR_ENTER", "WORKER_START",
    "WORKER_READY", "EXCHANGE_START", "EXCHANGE_END", "BOUNDS_START", "BOUNDS_END", "DECODE_START",
    "DECODE_END", "IO_EXIT", "MAIN_RESUME", "SPLIT_QUEUED", "SPLIT_ENTER", "SPLIT_END",
    "SPLIT_RESUME", "PUBLISH_START", "PUBLISH_END",
)
PAIRS = (
    ("IO_ENTER", "IO_EXIT"), ("WORKER_START", "WORKER_READY"), ("EXCHANGE_START", "EXCHANGE_END"),
    ("BOUNDS_START", "BOUNDS_END"), ("DECODE_START", "DECODE_END"), ("SPLIT_ENTER", "SPLIT_END"),
    ("PUBLISH_START", "PUBLISH_END"),
)
OUTCOMES = {
    "COMPLETE", "SUPERSEDED_BEFORE_WRITE", "SUPERSEDED_AFTER_REPLY", "SUPERSEDED_AFTER_DECODE",
    "CANCELLED", "FAILED", "STALE",
}
ATTEMPT_EVENTS = {
    "NO_READY_FRAME", "COMMIT_NOT_ARMED", "COMMIT_TIMEOUT", "POSE_CHANGED_BEFORE_COPY", "COPY_TIMEOUT",
    "COPY_EXCEPTION", "COPY_REJECTED_OR_UNSTABLE", "COPY_RETURNED_STABLE", "PIXELS_REJECTED", "PIXELS_ACCEPTED",
}
OWNER_FIELDS = (
    "documentId", "generation", "selectionRevision", "viewOwnerRevision", "viewDocumentKey",
    "geometryId", "viewId", "appearance", "selection", "density", "body",
)
I64_MAX = (1 << 63) - 1


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def strict_json(payload):
    def pairs(items):
        result = {}
        for key, value in items:
            require(key not in result, "Duplicate JSON member")
            result[key] = value
        return result

    def number(value):
        result = float(value)
        require(math.isfinite(result), "Non-finite JSON number")
        return result

    return json.loads(payload.decode("utf-8"), object_pairs_hook=pairs, parse_float=number, parse_constant=number)


def fields(row, **expected):
    require(isinstance(row, dict), "Expected a JSON object")
    for key, value in expected.items():
        require(key in row and type(row[key]) is type(value) and row[key] == value, "Unexpected " + key)


def integer(value, label, low=0, high=I64_MAX):
    require(type(value) is int and low <= value <= high, "Invalid " + label)
    return value


def tick(value):
    # nanoTime has an arbitrary signed origin. MIN_VALUE is the producer's unset sentinel.
    return integer(value, "nanoTime tick", -I64_MAX)


def bounded_rows(value, label, maximum, minimum=1):
    require(isinstance(value, list) and minimum <= len(value) <= maximum, "Invalid " + label + " count")
    return value


def dimensions(report):
    width = integer(report["bodyWidthPx"], "body width", 320, MAX_PIXELS)
    height = integer(report["bodyHeightPx"], "body height", 400, MAX_PIXELS)
    require(width * height <= MAX_PIXELS, "Worksheet body exceeds copy pixel bound")
    return width, height


def verify_png(payload, expected_dimensions):
    signature = b"\x89PNG\r\n\x1a\n"
    require(8 <= len(payload) <= MAX_PNG and payload.startswith(signature), "PNG signature or byte bound failed")
    view = memoryview(payload)
    offset = len(signature)
    state = "header"
    palette = False
    inflate = zlib.decompressobj()
    for _ in range(32768):
        require(len(payload) - offset >= 12, "PNG truncated before complete chunk and IEND")
        size, kind = struct.unpack_from(">I4s", view, offset)
        start = offset + 8
        end = start + size
        require(end + 4 <= len(payload) and re.fullmatch(rb"[A-Za-z]{2}[A-Z][A-Za-z]", kind),
                "PNG chunk length or type invalid")
        require(zlib.crc32(view[offset + 4:end]) == struct.unpack_from(">I", view, end)[0],
                "PNG chunk CRC mismatch")
        offset = end + 4
        if state == "header":
            require(kind == b"IHDR" and size == 13, "PNG must start with one 13-byte IHDR")
            width, height, depth, color, compression, filtering, interlace = struct.unpack_from(">IIBBBBB", view, start)
            require((width, height) == expected_dimensions and 0 < width * height <= MAX_PIXELS,
                    "PNG dimensions differ from the report")
            depths = {0: (1, 2, 4, 8, 16), 2: (8, 16), 3: (1, 2, 4, 8), 4: (8, 16), 6: (8, 16)}
            require(depth in depths.get(color, ()) and compression == filtering == 0 and interlace in (0, 1),
                    "Invalid PNG IHDR fields")
            bits = depth * {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}[color]
            passes = ((0, 0, 1, 1),) if not interlace else (
                (0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4),
                (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2),
            )
            remaining = 0
            scanlines = []
            for x, y, dx, dy in passes:
                if width > x and height > y:
                    cols = (width - x + dx - 1) // dx
                    rows = (height - y + dy - 1) // dy
                    row_bytes = 1 + (cols * bits + 7) // 8
                    scanlines.append((rows, row_bytes))
                    remaining += rows * row_bytes
            row_sizes = (size for rows, size in scanlines for _ in range(rows))
            next_filter = 0
            inflated = 0
            state = "before-data"
        elif kind == b"PLTE":
            entries = 2 ** depth if color == 3 else 256
            require(state == "before-data" and not palette and color not in (0, 4)
                    and 0 < size <= 3 * entries and size % 3 == 0, "Invalid PNG palette")
            palette = True
        elif kind == b"IDAT":
            require(state in ("before-data", "data") and (color != 3 or palette), "Invalid PNG IDAT order")
            state = "data"
            data = inflate.decompress(view[start:end], remaining + 1)
            remaining -= len(data)
            require(remaining >= 0 and not inflate.unused_data and not inflate.unconsumed_tail,
                    "PNG image data exceeds expected raster or has a trailing stream")
            span_end = inflated + len(data)
            while next_filter < span_end:
                require(data[next_filter - inflated] <= 4, "Invalid PNG scanline filter")
                next_filter += next(row_sizes)
            inflated = span_end
        elif kind == b"IEND":
            require(state in ("data", "after-data") and size == 0 and offset == len(payload)
                    and remaining == 0 and inflate.eof, "PNG image data, IEND or EOF incomplete")
            return
        else:
            require(not kind[:1].isupper() and kind not in (b"acTL", b"fcTL", b"fdAT"),
                    "Unexpected PNG critical or animation chunk")
            if state == "data":
                state = "after-data"
    raise ValueError("PNG exceeds chunk bound")


def junit_pass(text):
    test_class, method = SELECTOR.split("#")
    expected = {"class": test_class, "test": method, "numtests": "1", "current": "1", "id": "AndroidJUnitRunner"}
    final_lines = (r"INSTRUMENTATION_RESULT: stream=", r"Time: [0-9]+(?:[.,][0-9]+)?",
                   r"OK \(1 test\)", r"INSTRUMENTATION_CODE: -1")
    bundle = {}
    step = final_step = 0
    class_header = False
    for line in text.replace("\r\n", "\n").split("\n"):
        if class_header:
            if line != test_class + ":":
                return False
            class_header = False
        elif not line.strip():
            continue
        elif step == 2:
            if final_step == len(final_lines) or not re.fullmatch(final_lines[final_step], line):
                return False
            final_step += 1
        elif line.startswith("INSTRUMENTATION_STATUS:"):
            field = re.fullmatch(r"INSTRUMENTATION_STATUS: ([^=]+)=(.*)", line)
            if not field or field[1] in bundle or field[1] not in (*expected, "stream"):
                return False
            bundle[field[1]] = field[2]
            class_header = step == 0 and field[1] == "stream"
        elif line == "INSTRUMENTATION_STATUS_CODE: " + ("1", "0")[step]:
            if bundle != {**expected, "stream": ("", ".")[step]}:
                return False
            bundle = {}
            step += 1
        else:
            return False
    return step == 2 and final_step == len(final_lines) and not class_header


def timing_ledger(timing):
    fields(timing, schema=2, clock=CLOCK, capacity=128, contributorCapacity=1024, status="recorded",
           observerCostCalibrated=False, droppedRequests=0, droppedContributors=0, incompleteStages=0,
           stages=list(STAGES), endpointsJoined=True)
    records = {}
    for index, row in enumerate(bounded_rows(timing["requests"], "request", 128), 1):
        fields(row, id=index)
        require(type(row["optional"]) is bool and row["outcome"] in OUTCOMES
                and row["rasterEncoding"] in (None, "PNG", "RGBA_OPAQUE"), "Invalid request type, outcome or encoding")
        times = dict(zip(STAGES, bounded_rows(row["ticks"], "stage ledger", len(STAGES), len(STAGES))))
        ordered = [tick(v) for v in times.values() if v is not None]
        require(times["SELECTED"] is not None and ordered == sorted(ordered), "Non-monotonic or unselected request")
        for start, end in PAIRS:
            require((times[start] is None) == (times[end] is None), "Incomplete request stage pair " + start)
        records[index] = (row, times)
    return records


def request_ids(values, records, minimum=1):
    ids = bounded_rows(values, "contributor", 128, minimum)
    for value in ids:
        integer(value, "request ID", 1, len(records))
    require(ids == sorted(set(ids)), "Duplicate or unordered request IDs")
    return ids


def endpoint(row, records, expected_times=None, demand_end=None, joined_required=True):
    fields(row, clock=CLOCK)
    times = tuple(tick(row[name]) for name in ("commitCallbackNs", "copyStartNs", "copyReturnNs"))
    commit, start, end = times
    require(commit <= start <= end, "Invalid commit/copy order")
    require(expected_times is None or times == expected_times, "Endpoint clocks differ from its raw copy")
    require(demand_end is None or demand_end <= commit, "Commit preceded the leg dispatch end")
    if row["status"] == "unjoined" and not joined_required:
        request_ids(row["contributingRequestIds"], records, 0)
        require(row["lastPublicationToCommitNs"] is None and row["commitToCopyReturnNs"] is None,
                "Unjoined observation carries joined intervals")
        return
    fields(row, status="joined", commitToCopyReturnNs=end - commit)
    publications = []
    for key in request_ids(row["contributingRequestIds"], records):
        request, stages = records[key]
        at = stages["PUBLISH_END"]
        require(request["outcome"] == "COMPLETE" and at is not None and at <= commit,
                "Endpoint contributor did not complete publication before commit")
        publications.append(at)
    fields(row, lastPublicationToCommitNs=commit - max(publications))


def pose(value):
    require(isinstance(value, str), "Expected worksheet pose text")
    parsed = re.fullmatch(r"SheetPosition\(sheet=([0-9]+), x=([^,]+), y=([^,]+), zoom=([^,]+)\)", value)
    require(parsed is not None, "Invalid worksheet pose")
    coords = tuple(float(item) for item in parsed.groups()[1:])
    require(all(math.isfinite(item) and item >= 0 for item in coords) and coords[2] > 0, "Invalid worksheet coordinates")
    return int(parsed[1]), *coords


def attempt_counters(phase):
    counters = phase["requestTimingAttempts"]
    fields(counters, counterCapacity=65535, overflow=0)
    events = counters["events"]
    require(isinstance(events, dict) and events.keys() == ATTEMPT_EVENTS, "Missing attempt counter")
    for count in events.values():
        integer(count, "attempt counter", 0, 65535)
    return events


def validate_report(report, nonce, app_sha, tests_sha, sdk, fingerprint):
    fields(report, schema=1, nonce=nonce, workload="generated-numeric-10001x12-landmarks", case=CASE, mode="ORIGINAL",
           status="passed", sourceUnchanged=True, observer="owned hardware window frame commit and PixelCopy",
           clock="elapsedRealtimeNanos", presentationTimestampKnown=False, inputSha256=INPUT_SHA, inputBytes=INPUT_BYTES,
           appSha256=app_sha, testsSha256=tests_sha, sdk=sdk, fingerprint=fingerprint)
    require("error" not in report, "Passing report includes a failure")
    width, height = dimensions(report)
    integer(report["usedRows"], "used rows", 10001)
    integer(report["usedColumns"], "used columns", 12)
    fields(report["requiredMissDiagnostic"], schema=1, clock=CLOCK, artificialRasterGate=False,
           inputKind="owned NativeWorksheetView accessibility page-step dispatch", physicalInputLatencyKnown=False,
           observerCostCalibrated=False, maxAttemptsPerLeg=8, maxPixelsPerCopy=MAX_PIXELS,
           maxPngFilesIncludingReady=17, requestGeometryHookAvailable=False)
    fields(report["frameMetrics"], status="unavailable", reason="not-requested-required-miss-diagnostic",
           presentationTimestampKnown=False, accountingAvailable=False)
    route = report["routeBindTiming"]
    fields(route, clock=CLOCK, dropped=0)
    fields(route["children"], status="disabled")
    require(route["status"] in ("observed", "unobserved"), "Partial route-bind observation")
    records = timing_ledger(report["requestTiming"])
    ready, missed, revisit = bounded_rows(report["phases"], "phase", 3, 3)
    fields(ready, name="ready", capture="ready", captureStatus="observed", exactCoverage=True, events=[])
    fields(missed, name="required-miss", clock=CLOCK, captureStatus="observed", events=[])
    fields(revisit, name="revisit", clock=CLOCK, captureStatus="observed", events=[])
    attempt_counters(ready)
    ready_pose = ready["pose"]
    require(pose(ready_pose)[0] == 0, "Unexpected ready sheet")
    endpoint(ready["requestTimingEndpoint"], records)
    first = bounded_rows(missed["dispatches"], "forward dispatch", 8)
    back = bounded_rows(revisit["dispatches"], "revisit dispatch", len(first), len(first))
    owner = None

    def inventory(state, expected_pose=None):
        nonlocal owner
        observed = tick(state["observedNs"])
        for key in OWNER_FIELDS[:7]:
            integer(state[key], key, -I64_MAX)
        for key in ("appearance", "selection"):
            require(isinstance(state[key], str) and state[key], "Missing worksheet " + key)
        body = [integer(item, "body coordinate", -I64_MAX) for item in bounded_rows(state["body"], "body", 4, 4)]
        require((body[2] - body[0], body[3] - body[1]) == (width, height), "Worksheet body changed")
        density = state["density"]
        require(type(density) in (int, float) and 0 < density <= 100 and density == report["density"],
                "Worksheet density changed")
        for key in ("indexedExact", "boundExact", "indexedCompatible", "loading"):
            require(type(state[key]) is bool, "Invalid inventory " + key)
        for key in ("indexed", "indexedKeys", "boundRegions", "modelRegions"):
            bounded_rows(state[key], key, 256, 0)
        if state["boundFrameId"] is not None:
            integer(state["boundFrameId"], "bound frame identity", 1, 1024)
        require(len(state["indexed"]) == len(state["indexedKeys"]), "Index keys and rasters disagree")
        require(not state["indexedExact"] or state["indexedCompatible"] and state["indexed"],
                "Indexed exactness lacks a compatible inventory")
        require(not state["boundExact"] or state["boundFrameId"] is not None and state["boundRegions"],
                "Bound exactness lacks a frame and rasters")
        current_owner = tuple(state[key] for key in OWNER_FIELDS)
        if owner is None:
            owner = current_owner
        require(current_owner == owner, "Worksheet owner, selection, geometry or body changed")
        current_pose = state["pose"]
        coordinates = pose(current_pose)
        initial = pose(ready_pose)
        require(coordinates[0:2] == initial[0:2] and coordinates[3] == initial[3], "Worksheet sheet, X or scale changed")
        require(expected_pose is None or current_pose == expected_pose, "Worksheet pose changed")
        return current_pose, coordinates[2], observed

    def dispatches(rows, start_pose, after_ns, forward):
        target = start_pose
        for row in rows:
            start, end = tick(row["dispatchStartNs"]), tick(row["dispatchEndNs"])
            _, y_before, before_at = inventory(row["before"], target)
            target, y_after, after_at = inventory(row["after"])
            if forward:
                fields(row, accepted=True)
                require(type(row["priorIndexedCoversTarget"]) is bool and type(row["priorBoundCoversTarget"]) is bool,
                        "Missing typed prior coverage evidence")
                require(after_ns <= before_at <= start <= end <= after_at and y_before < y_after,
                        "Invalid forward dispatch order or movement")
            else:
                require(after_ns <= before_at <= start <= end <= after_at and y_after < y_before,
                        "Invalid return dispatch order or movement")
            after_ns = after_at
        return target, after_ns

    target, miss_end = dispatches(first, ready_pose, ready["requestTimingEndpoint"]["copyReturnNs"], True)
    miss = missed["missAtDispatch"]
    witnesses = [row for row in first if not any((
        row["priorIndexedCoversTarget"], row["priorBoundCoversTarget"],
        row["after"]["indexedExact"], row["after"]["boundExact"],
    ))]
    require(witnesses == [first[-1]] and json.dumps(miss, sort_keys=True) == json.dumps(first[-1], sort_keys=True),
            "No first witnessed required miss against both inventories")
    manifest = {"ready.png"}

    def leg(phase, label, target_pose, after_ns):
        fields(phase, targetPose=target_pose)
        events = attempt_counters(phase)
        rows = bounded_rows(phase["rawAttempts"], "raw attempt", 8)
        retained_rejections = 0
        refused = 0
        incoherent = 0
        raw, usable, exact = [], [], []
        last_observation = after_ns
        for index, row in enumerate(rows):
            fields(row, attempt=index)
            status = row["status"]
            before = row.get("before")
            if before is not None:
                _, _, observed = inventory(before, target_pose)
                require(last_observation <= observed, "Attempt precedes earlier dispatch or copy")
                last_observation = observed
            if status in ("refused_no_stable_state", "copy_not_coherent"):
                require("png" not in row, "Uncaptured attempt declares artwork")
                require((before is None) == (status == "refused_no_stable_state"), "Uncaptured attempt state differs")
                refused += status == "refused_no_stable_state"
                incoherent += status == "copy_not_coherent"
                continue
            require(before is not None and status in ("rejected_copy_retained", "coherent_raw_saved"),
                    "Unknown capture status or no pre-copy inventory")
            name = f"{label}-{index}-" + ("rejected.png" if status == "rejected_copy_retained" else "raw.png")
            fields(row, png=name)
            manifest.add(name)
            if status == "rejected_copy_retained":
                integer(row["pixelCopyStatus"], "PixelCopy status", 0, 5)
                require(type(row["stable"]) is bool, "Missing rejection stability evidence")
                retained_rejections += 1
                continue
            raw.append(index)
            clocks = tuple(tick(row[key]) for key in ("commitMonoNs", "copyStartMonoNs", "copyReturnMonoNs"))
            _, _, after_at = inventory(row["after"], target_pose)
            require(last_observation <= clocks[0] <= clocks[1] <= clocks[2] <= after_at, "Invalid raw copy chronology")
            last_observation = after_at
            total = integer(row["sampledLandmarks"], "sampled landmarks")
            matches = integer(row["matchedLandmarks"], "matched landmarks", 0, total)
            colors = integer(row["colors"], "matched colors", 0, matches)
            acceptable = before["boundFrameId"] is not None and total >= 8 and colors >= 3 and matches * 10 >= total * 9
            fields(row, usable=acceptable)
            exact_at_copy = row["boundExactAtCopy"]
            require(type(exact_at_copy) is bool, "Missing typed capture-time exactness")
            endpoint(row["requestEndpoint"], records, clocks, after_ns, acceptable and exact_at_copy)
            if acceptable:
                usable.append(index)
                if exact_at_copy:
                    exact.append(index)
        require(raw and usable and exact == [len(rows) - 1], "First raw, first usable or terminating exact observation missing")
        fields(events, COPY_RETURNED_STABLE=len(raw), COPY_REJECTED_OR_UNSTABLE=retained_rejections,
               NO_READY_FRAME=refused, COPY_EXCEPTION=0, PIXELS_REJECTED=len(raw) - len(usable),
               PIXELS_ACCEPTED=len(usable) - 1)
        require(sum(events[key] for key in ("COMMIT_NOT_ARMED", "COMMIT_TIMEOUT", "POSE_CHANGED_BEFORE_COPY",
                                            "COPY_TIMEOUT")) == incoherent, "Unaccounted incoherent copy attempts")
        fields(phase, firstRaw=raw[0], firstUsable=usable[0], finalExact=exact[0])
        final = rows[exact[0]]
        endpoint(phase["requestTimingEndpoint"], records,
                 tuple(final[key] for key in ("commitMonoNs", "copyStartMonoNs", "copyReturnMonoNs")), after_ns)
        require(phase["requestTimingEndpoint"] == final["requestEndpoint"], "Final exact endpoint differs from its raw row")
        return {key: rows[phase[key]]["png"] for key in ("firstRaw", "firstUsable", "finalExact")}, last_observation

    outbound, miss_observed = leg(missed, "miss", target, miss_end)
    miss_endpoint = missed["requestTimingEndpoint"]
    eligible = []
    for key in miss_endpoint["contributingRequestIds"]:
        row, times = records[key]
        if not row["optional"] and times["SELECTED"] >= miss["dispatchStartNs"] and times["EXCHANGE_START"] is not None:
            eligible.append(key)
    require(request_ids(missed["requiredContributingRequestIds"], records) == eligible,
            "Required native contributor list differs from the witnessed stable demand")
    for key in eligible:
        row, times = records[key]
        require(row["rasterEncoding"] is not None and all(times[stage] is not None for stage in STAGES
                if stage not in ("WORKER_START", "WORKER_READY")), "Required native contributor lacks full stage evidence")
    target, revisit_end = dispatches(back, target, miss_observed, False)
    require(target == ready_pose, "Revisit did not reach the ready pose")
    returned, _ = leg(revisit, "revisit", ready_pose, revisit_end)
    require(len(manifest) <= 17, "PNG file count exceeds diagnostic bound")
    return manifest, {
        "requiredMiss": outbound, "revisit": returned, "requiredNativeRequestIds": eligible,
        "pngCount": len(manifest), "observation": "first observed app-side committed copy",
        "presentationTimestampKnown": False, "physicalInputLatencyKnown": False, "fivefoldEstablished": False,
    }
