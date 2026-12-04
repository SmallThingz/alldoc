#!/usr/bin/env python3
"""SOURCE_ONLY_UNBOUND signed current-cohort finite-case collector. No installed/device/runtime credit from headers."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import re
import shlex
import subprocess
import sys
import uuid
import recipes
import case_runtime
from rotation_contract import rotation_scene, caller_binding_json, restored_scene, round_trip, caller_witness

APP = "app.smallthingz.alldoc"
TESTS = APP + ".test"
UIQA = APP + ".uiqa"
RUNNER = TESTS + "/androidx.test.runner.AndroidJUnitRunner"
MOUNTED_SELECTORS = ('app.smallthingz.alldoc.ui.NativeWorksheetCopyUiTest#populatedLightLandscapePanSelectionCopiesExactTsv', 'app.smallthingz.alldoc.ui.OrdinaryMainActivityFullscreenTest#ordinaryPresentZoomedArtworkReachesBothReclaimedSystemStrips', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#localStyleDisablesNativeHistoryInDayAndNight', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#firstAttachedReversedSelectionRetainsOrderedEndpointsThroughHistory', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#reversedSelectionRepairPublishesOnlyItsFinalOrderedEndpoints', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#newerPublicSelectionRequestsSupersedeAnInFlightReversedRequest', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#laterBoundarySelectionRequestsAndRawSpanWritesRemainLast', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#availabilityCallbacksWaitForSelectionRepairAndKeepNewerIntent', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#textBufferOwnerAndConnectionChangesCancelAnOlderSelectionRepair', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#selectionRepairDistinguishesLiveAdmissionReplayAndStaleOwnership', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#newerImeSelectionSupersedesAnInFlightProgrammaticRequest', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#selectionRepairLeavesAnUnrelatedNativePostStateAlone', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#compositionAndOuterBatchSettleOneActualDeltaWithFinalSelection', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#separatelyTypedSelectionReplacementRestoresWholePhraseAndSelection', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#hardwareKeySelectionReplacementKeepsOperationEntrySelection', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#bulkCompositionAndCaretBoundaryKeepReplacementSeparateFromLaterTyping', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#disabledAndRetiredConnectionsCannotStartAnotherReplacement', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#historyCallbackFailureCannotBlockAcceptedTextPublication', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#currentSdkTextOverloadsKeepTheSameAcceptedMutationObserver', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#accessibilityReplacementKeepsTheAcceptedBufferAndFreshInputUsable', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#admissionAndReconnectDrainOnlyTheirOldAcceptedBatches', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#recoverableBatchFailureRefusesPublicLifecycleAndBindingWithoutRetry', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#fatalBatchErrorsStillEscapeThePublicConnectionCallback', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#focusedMiddleLineRemainsWholeInOneLineViewportWithoutChangingDraftOrHistory', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#horizontalRevealKeepsNativeXWhileTheFittingLineRemainsWhole', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#oversizedAndIneligibleRevealsKeepNativeScrolling', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#nativeMarkdownCaretRetainsArtworkAndLiveInputAcrossPaletteBinds', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#publicNativeTextFieldConstructorsKeepStockCaretPaletteBehavior', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#nativeMarkdownCaretBlinkFollowsStockInCommittedWindowFrames', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#nativeApi28MarkdownCaretReusesStockArtworkAndRetainsLiveInput', 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest#markdownCaretKeepsApi28ConstructionThemeInkAcrossPaletteBinds', 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#selectionEdgeScrollPublishesAndSavesItsPlacedAnchor', 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#blockedAndRetiredSelectionEdgesPreserveTheCurrentIntent', 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#searchPublishedDuringSelectionYieldsOnlyToAnAdmittedEdge', 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest#lateSelectionQueryCannotOverwriteNewerNavigationOrMovement', 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest#enabledAlphaTransitionPaintsReadableLabelAndIconFromFirstFrameThroughRetarget', 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest#opaqueDisabledStatusKeepsReadableFirstPaintAfterInterruptedEnabledTransition', 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest#disabledAndIntentionalTranslucencyKeepTheirPaintAndOpaqueEndpointsStayExact', 'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest#falsePublicationRestoresReturnAndHistoryBeforeRetry', 'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest#throwingPublicationRestoresReturnAndHistoryBeforeRetry', 'app.smallthingz.alldoc.ui.PdfCrossPageScanPinchTest#normalCopiesAcrossScanAndRetainsHebrewEndThroughPinch', 'app.smallthingz.alldoc.editing.MarkdownPublicationFailureRecoveryTest#intentDirectoryFailureRetiresInputAndRecoversAcceptedCheckpoint', 'app.smallthingz.alldoc.editing.MarkdownPublicationFailureRecoveryTest#payloadFileFailureRetiresInputAndRecoversAcceptedCheckpoint', 'app.smallthingz.alldoc.editing.MarkdownPublicationFailureRecoveryTest#resultDirectoryFailureRetiresInputAndRecoversAcceptedCheckpoint', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#mixedWidthColumnsStayAlignedAcrossParserBatchesAndTextSizes', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#oneScanMeasuresEveryLogicalLineIncludingTheLateAdditionalColumn', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#clippedFragmentAndRtlFractionUseTheirOwnNativeLayout', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#reusedProjectionChecksCancellationAtEntryAndRejectsInvalidGroupCells', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#cancellationStopsInsideMeasurementAndProjectionCellTraversal', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#sourceAnchorsSurviveCaptureAndRestoreAcrossTextSizes', 'app.smallthingz.alldoc.ui.NativeTableProjectionTest#rightToLeftSourceGlyphRemainsAnchoredWhenTableWidthChanges', 'app.smallthingz.alldoc.ui.NativeMarkdownTablePanLifecycleTest#panFollowsTableFragmentsThroughRecyclingAndZoom', 'app.smallthingz.alldoc.ui.NativeMarkdownTablePanLifecycleTest#newlyBoundSiblingRestoresThePannedGlyphAndCopiesProjectedCells', 'app.smallthingz.alldoc.ui.NativeTextSelectionTest#currentAndReboundTextSelectionUsesAppRolesWithoutReplacingStyledSource', 'app.smallthingz.alldoc.ui.NativeTextSelectionTest#textSelectionColorsSurviveDocumentPaperAndTextZoomChanges', 'smallthingz.ui.alldoc.AllDocSelectionHandlePainterTest#selectedRichTextDrawsOnceAndGrainStaysInsideItsNativeSelectionCoverage', 'smallthingz.ui.alldoc.AllDocSelectionHandlePainterTest#selectedTextPendingAndUnsupportedFramesKeepOneNativeDraw', 'app.smallthingz.alldoc.ui.NativeTextSelectionTest#scrolledRowGrainMatchesNativeSelectionCoverageAndDrawsRichContentOnce', 'app.smallthingz.alldoc.ui.PhysicalWorksheetGestureTest#populatedWorksheetReportsRequiredMissAndFirstCommittedCoverage', 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest#droppedFalseBitsRecoverWithoutChangingAnyNativePayload', 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest#mixedNeutralDigitsControlsAndUnresolvedGeometryKeepRawDirections', 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest#externalBidiControlsOrIncompleteMetadataPreventSelectedWordGuessing', 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest#unavailableOptionalMetadataKeepsNativeSelectionWithoutSwallowingCancellation', 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest#trustedTrueAndCancellationRemainAuthoritative', 'app.smallthingz.alldoc.pdf.PdfDocumentTest#hebrewStopKeepsNativePayloadAndRecordsRawDirection', 'app.smallthingz.alldoc.pdf.PdfDocumentTest#pointSelectionPreservesNativeSelectionAndRotatedBounds', 'app.smallthingz.alldoc.ui.FixtureTaskTeardownTest#closingAlreadyRetiringDebugFixtureAcceptsItsAbsentTask', 'app.smallthingz.alldoc.ui.MountedReaderRetryTest#malformedPdfRetryRecoversTheSameUriInTheMountedReader', 'app.smallthingz.alldoc.ui.NativeReaderTextViewTest#horizontalGutterRetainsForegroundGrainAcrossDocumentPaperInWindow', 'app.smallthingz.alldoc.ui.NativePageSelectionActionsTest#selectionToolbarRetiresWithoutRemovingASiblingDuringLayout', 'app.smallthingz.alldoc.ui.NativePageSelectionActionsTest#reentrantToolbarAttachmentCannotPublishRetiredControls')
# Both aliases name the exact current selection. Dispatch one independently admitted per-case singleton.
PDF_MEMO_SELECTORS = MOUNTED_SELECTORS
CLEANUP_RUNNER = TESTS + "/app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$Reader"
# EXPECTED postinstall identities only; no new device witness. Live initial package guards must pass.
PACKAGES = {'app.smallthingz.alldoc': (None, None), 'app.smallthingz.alldoc.test': (None, None), 'app.smallthingz.alldoc.uiqa': (None, None)}
FAMILY = re.compile(r"(?<![\w.])app\.smallthingz\.alldoc(?:[.:/\s}]|$)")
ROOT_PREFIX = 'alldoc-home-singleton-'
# Actual signed artifact/carry expectation; static receipt is still a separate exact CLI input.
TESTS_SIGN_JOIN_SHA256 = None
TESTS_DEX_METADATA_SHA256 = None
LEASE_ACTOR = "alldoc-production-20261202"
LEASE_CLI = "/home/a/.local/bin/agent-topics"
LEASE_REQUEST = {"action": "read", "topic": "device/phone", "limit": 1}
PORTRAIT_VIEWPORT = {"rotation": 0, "logicalFrame": [0, 0, 1080, 2400],
                     "physicalFrame": [0, 0, 1080, 2400], "deviceSize": [1080, 2400]}


# Portable receipt source fields identify the TEST selectors. The producer validates APP source separately.
SOURCE_CHECKPOINT = None
SOURCE_TREE = None
STATIC_PRODUCER_SHA256 = None
STATIC_SDK_TOOL_SHA256 = None
FIXTURE_ACTIVITY = APP + ".ReaderTestActivity"
MAIN_ACTIVITY = APP + ".MainActivity"
HELPER_ACTIVITY = "androidx.test.core.app.InstrumentationActivityInvoker$EmptyActivity"
INVOKER_SERVICE = "META-INF/services/androidx.test.internal.platform.app.ActivityInvoker"
INVOKER_CLASS = "androidx.test.core.app.OwnedReaderActivityInvoker"


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def field_rows(text, prefix):
    return [line.strip().removeprefix(prefix).strip()
            for line in text.splitlines() if line.strip().startswith(prefix)]


def live_activity_text(activities):
    # Skip only historical source rows in the attributed DisplayRotation section.
    # Check the active tree and all other text, including later display sections.
    display_rotation = False
    history = False
    for line in activities.splitlines():
        if line.strip():
            indent = len(line) - len(line.lstrip())
            if indent <= 2:
                display_rotation = line == "  DisplayRotation"
            if indent <= 4:
                history = display_rotation and line == "    RotationHistory"
            if line == "        RotationLockHistory":
                history = False
        if history and re.fullmatch(
            r"        source=ActivityRecord\{[^{}]+\} SCREEN_ORIENTATION_[A-Z_]+", line
        ):
            continue
        yield line


def require_instrumentation_idle(processes):
    require(processes.startswith("ACTIVITY MANAGER RUNNING PROCESSES"),
            "Missing activity manager process inventory")
    # ProcessList includes the active instrumentation section only while a session exists.
    # Cached UIQA processes do not have that section.
    require(not re.search(r"^[ 	]*(?:Active instrumentation:|Instrumentation #\d+:)",
                          processes, re.M), "An instrumentation session is active")


def bind_external_caller(activity_record, window_token, task_id):
    activity = re.fullmatch(
        r"ActivityRecord\{[0-9a-f]+ u0 ([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)*)/"
        r"[A-Za-z0-9_.$]+ t([1-9][0-9]*)\}", activity_record)
    require(activity is not None, "Expected one exact user-0 ActivityRecord")
    package, embedded_task = activity.groups()
    require(package != APP and not package.startswith(APP + "."), "AllDoc-family caller is forbidden")
    require(type(task_id) is int and int(embedded_task) == task_id,
            "Caller task ID differs from the supplied ActivityRecord")
    require(re.fullmatch(r"[0-9a-f]+", window_token) is not None, "Expected the exact focused window token")
    return activity_record, window_token, task_id


def display0_viewport(input_dump):
    lines = re.findall(r'^[ \t]*Viewport INTERNAL: displayId=0,[^\r\n]*$', input_dump, re.M)
    require(lines, 'Display 0 internal viewport is missing from the input dump')
    viewports = []
    for line in lines:
        rotation = re.search(r', orientation=([0-3]),', line)
        require(rotation is not None and line.endswith(', isActive=[1]'), 'Invalid or inactive Display 0 viewport')
        viewport = {'rotation': int(rotation[1])}
        for field, count in (('logicalFrame', 4), ('physicalFrame', 4), ('deviceSize', 2)):
            match = re.search(r', ' + field + r'=\[(-?\d+(?:, -?\d+){' + str(count - 1) + r'})\]', line)
            require(match is not None, f'Display 0 viewport lacks {field}')
            viewport[field] = [int(value) for value in match[1].split(', ')]
        viewports.append(viewport)
    require(all(viewport == viewports[0] for viewport in viewports), 'Display 0 input viewport rows disagree')
    return viewports[0]


def require_single_caller_window(input_state, expected_activity, focused_window):
    """Admission only: refuse another visible focusable window of this exact caller."""
    blocks = re.findall(r"^    Windows:\n((?:[ \t]{6}[^\r\n]*\n|\n)*)", input_state, re.M)
    require(blocks, "Missing active input-window inventory")
    rows = re.findall(r"^[ \t]*\d+: name=[^\r\n]*$", "".join(blocks), re.M)

    def field(row, key):
        values = re.findall(r"(?:^|: |, )" + re.escape(key) + r"=([^,\r\n]*)(?=, |$)", row)
        require(len(values) == 1, "Ambiguous caller-window field: " + key)
        return values[0]

    identities = [(row, field(row, "name"), field(row, "applicationInfo.name"),
                   field(row, "applicationInfo.token")) for row in rows]
    focused = [entry for entry in identities if entry[1] == focused_window]
    require(len(focused) == 1, "Missing or ambiguous admitted caller window")
    _, _, app_name, app_token = focused[0]
    require(app_name == expected_activity and re.fullmatch(r"0x[0-9a-f]+", app_token)
            and int(app_token, 16) != 0, "Missing exact caller application-token identity")
    owned = [entry for entry in identities if entry[2] == expected_activity or entry[3] == app_token]
    require(len({entry[1] for entry in owned}) == len(owned), "Duplicate caller window rows")
    visible_focusable = []
    for row, name, owner, token in owned:
        require(owner == expected_activity and token == app_token,
                "Caller ActivityRecord/application-token ownership disagrees")
        config = field(row, "inputConfig")
        require(config == "0x0" or re.fullmatch(r"[A-Z][A-Z0-9_]*(?: \| [A-Z][A-Z0-9_]*)*", config),
                "Unsupported caller-window inputConfig")
        flags = set() if config == "0x0" else set(config.split(" | "))
        alpha = field(row, "alpha")
        require(re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", alpha) and 0 <= float(alpha) <= 1,
                "Invalid caller-window alpha")
        display = field(row, "displayId")
        require(re.fullmatch(r"[0-9]+", display), "Invalid caller-window display")
        if "NOT_VISIBLE" not in flags and "NOT_FOCUSABLE" not in flags and float(alpha) > 0:
            require(display == "0", "Caller focusable window is on another display")
            visible_focusable.append(name)
    require(visible_focusable == [focused_window],
            "Caller admission requires one visible focusable window; additional caller window present")


def scene(read, phase, caller_binding):
    expected_activity, expected_window, caller_task = caller_binding
    activities = read(phase + "-activities", "shell", "dumpsys", "activity", "activities")
    recents = read(phase + "-recents", "shell", "dumpsys", "activity", "recents")
    processes = read(phase + "-processes", "shell", "dumpsys", "activity", "processes")
    input_state = read(phase + "-input", "shell", "dumpsys", "input")
    ime = read(phase + "-ime", "shell", "dumpsys", "input_method")
    live_activities = "\n".join(live_activity_text(activities))
    require(field_rows(live_activities, "topResumedActivity=") == [expected_activity],
            "Exact admitted caller activity/task is not foreground")
    require(not FAMILY.search(live_activities) and not FAMILY.search(recents),
            "An AllDoc-family active task or recent is present")
    require_instrumentation_idle(processes)
    for key, value in {
        "FocusedDisplayId:": "0",
        "TouchStatesByDisplay:": "<no displays touched>",
        "CursorStatesByDisplay:": "<no displays touched by cursor>",
        "Current Window with Pointer Capture:": "None",
        "PendingEvent:": "<none>",
    }.items():
        require(field_rows(input_state, key) == [value], f"Input differs at {key}")
    apps = input_state.split("FocusedApplications:", 1)[1].split("FocusedWindows:", 1)[0]
    focus = input_state.split("FocusedWindows:", 1)[1].split("FocusRequests:", 1)[0]
    require(re.findall(r"displayId=(\d+), name='([^']+)'", apps) == [("0", expected_activity)],
            "Focused input application is not the caller")
    windows = re.findall(r"displayId=(\d+), name='([^']+)'", focus)
    require(len(windows) == 1 and windows[0][0] == "0"
            and windows[0][1].split(maxsplit=1)[0] == expected_window,
            "Exact admitted caller window is not focused")
    if phase in ("before", "admission"):
        require_single_caller_window(input_state, expected_activity, windows[0][1])
    for key, value in {"mInputShown=": "false", "mImeWindowVis=": "0"}.items():
        require(field_rows(ime, key) == [value], f"IME differs at {key}")
    rows = re.findall(r"^\s*\* Recent #\d+: (Task\{[^\n]+\})\s*$", recents, re.M)
    caller_row = re.compile(r"Task\{[0-9a-f]+ #" + str(caller_task) + r"(?=[ }])")
    require(sum(caller_row.match(row) is not None for row in rows) == 1,
            "Admitted caller recent task is ambiguous or missing")
    viewport = display0_viewport(input_state)
    require(viewport == PORTRAIT_VIEWPORT, f"Display 0 differs from the restored portrait viewport: {viewport}")
    window_name = re.escape(windows[0][1])
    frame_rows = re.findall(rf"^[ \t]*\d+: name={window_name}, [^\r\n]*$", input_state, re.M)
    require(len(frame_rows) == 1 and ", displayId=0," in frame_rows[0]
            and f", applicationInfo.name={expected_activity}," in frame_rows[0],
            "Exact focused caller window record is missing or ambiguous")
    frame = re.search(r", frame=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\],", frame_rows[0])
    require(frame is not None, "Focused caller window frame is missing")
    left, top, right, bottom = map(int, frame.groups())
    require(left < right and top < bottom, "Focused caller window has invalid bounds")
    return {"activity": expected_activity, "window": windows[0][1], "recents": rows,
            "viewport": viewport, "windowFrame": [left, top, right, bottom]}


def package_state(read, phase):
    packages = {}
    for name, (uid, digest) in PACKAGES.items():
        label = phase + "-" + name
        path_row = read(label + "-path", "shell", "pm", "path", "--user", "0", name).strip()
        match = re.fullmatch(r"package:(/data/app/[A-Za-z0-9_~+=./-]+/base\.apk)", path_row)
        require(match and ".." not in Path(match[1]).parts, f"Ambiguous base APK for {name}")
        path = match[1]
        actual = read(label + "-hash", "shell", "sha256sum", path).split()
        require(actual == [digest, path], f"Installed APK differs for {name}")
        dump = read(label + "-package", "shell", "dumpsys", "package", name)
        require(re.search(rf"^\s*(?:appId|userId)={uid}\s*$", dump, re.M), f"UID differs for {name}")
        user = re.search(r"^\s*User 0: (.*\binstalled=true\b.*)$", dump, re.M)
        require(user, f"User-0 install unavailable for {name}")
        state = user.group(1)
        if name == APP:
            state = re.sub(r"\b(?:stopped|notLaunched)=(?:true|false)\b", "", state)
        grants = sorted(line.strip() for line in dump.splitlines() if "granted=" in line)
        packages[name] = (path, state, grants)
    return packages


def app_data(read, phase):
    # Hash bytes in existing app-owned files, databases and preferences on the device.
    # The host gets filenames and digests only.
    data = read(phase + "-app-data", "shell", "run-as", APP, "find",
                "files", "databases", "shared_prefs", "-type", "f",
                "-exec", "sha256sum", "{}", "+")
    rows = data.splitlines()
    require(rows and all(re.fullmatch(r"[0-9a-f]{64}  (?:files|databases|shared_prefs)/.+", row)
                         for row in rows), "App-data hash output incomplete or malformed")
    return sorted(rows)


def valid_runner_registration(text):
    requested = f"instrumentation:{RUNNER} (target={APP})"
    cleanup = f"instrumentation:{CLEANUP_RUNNER} (target={APP})"
    rows = text.splitlines()
    return rows.count(requested) == 1 and rows.count(cleanup) <= 1 and all(
        row in (requested, cleanup) for row in rows)


def junit_pass(text, selector):
    """Maintained ordered singleton grammar for selectors that emit no result diagnostics."""
    if selector not in PDF_MEMO_SELECTORS:
        return False
    test_class, method = selector.split("#")
    expected = {"class": test_class, "test": method, "numtests": "1",
                "current": "1", "id": "AndroidJUnitRunner"}
    codes = ("1", "0")
    result_lines = (r"INSTRUMENTATION_RESULT: stream=", r"Time: [0-9]+(?:[.,][0-9]+)?",
                    r"OK \(1 test\)", r"INSTRUMENTATION_CODE: -1")
    bundle = {}
    step = result_step = 0
    expect_class_header = False
    for line in text.replace("\r\n", "\n").split("\n"):
        if expect_class_header:
            if line != test_class + ":":
                return False
            expect_class_header = False
            continue
        if not line.strip():
            continue
        if step == len(codes):
            if result_step >= len(result_lines) or re.fullmatch(result_lines[result_step], line) is None:
                return False
            result_step += 1
        elif line.startswith("INSTRUMENTATION_STATUS:"):
            field = re.fullmatch(r"INSTRUMENTATION_STATUS: ([^=]+)=(.*)", line)
            if field is None or field[1] in bundle or field[1] not in (*expected, "stream"):
                return False
            bundle[field[1]] = field[2]
            if step == 0 and field[1] == "stream":
                expect_class_header = True
        elif line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            stream = "" if step == 0 else "."
            if line != "INSTRUMENTATION_STATUS_CODE: " + codes[step] or bundle != {**expected, "stream": stream}:
                return False
            bundle = {}
            step += 1
        else:
            return False
    return not bundle and not expect_class_header and step == len(codes) and result_step == len(result_lines)


def strict_json(payload):
    def pairs(items):
        result = {}
        for key, value in items:
            if key in result:
                raise ValueError(f"Duplicate JSON member: {key}")
            result[key] = value
        return result

    def constant(value):
        raise ValueError(f"Non-finite JSON number: {value}")

    return json.loads(payload, object_pairs_hook=pairs, parse_constant=constant)

def validate_expected_lease(lease):
    require(isinstance(lease, dict) and set(lease) == {
        "actor", "started_at", "expires_at", "remaining_seconds", "wire"},
        "Expected the parent claim's lease object only, without a secret token")
    require(isinstance(lease["actor"], str) and re.fullmatch(r"[0-9a-f]{64}", lease["actor"]) is not None,
            "Expected the parent own-claim native 64-hex actor, not the CLI query label")
    for key in ("started_at", "expires_at", "remaining_seconds"):
        require(type(lease[key]) in (int, float) and math.isfinite(lease[key]), "Non-finite or invalid expected lease " + key)
    require(lease["expires_at"] > lease["started_at"] and lease["remaining_seconds"] > 0,
            "Expected claim lease is expired or invalid")
    require(isinstance(lease["wire"], dict) and lease["wire"], "Expected opaque lease wire identity is missing")

def validate_live_lease(expected, exit_code, stdout, stderr):
    """Validate a fresh documented broker response; no local clock, minimum reserve or mutation."""
    validate_expected_lease(expected)
    require(type(exit_code) is int and exit_code == 0 and not stderr and stdout,
            "Fresh broker read failed, was empty, or reported stderr")
    response = strict_json(stdout)
    require(isinstance(response, dict) and isinstance(response.get("coordination"), dict),
            "Fresh broker read lacks coordination")
    coordination = response["coordination"]
    require(coordination.get("state") == "ACTIVE_LEASE", "Fresh broker state is not ACTIVE_LEASE")
    lease = coordination.get("lease")
    require(isinstance(lease, dict) and lease.get("actor") == expected["actor"],
            "Fresh lease owner changed")
    wire = lease.get("wire")
    require(isinstance(wire, dict) and wire and
            json.dumps(wire, sort_keys=True, separators=(",", ":"), allow_nan=False) ==
            json.dumps(expected["wire"], sort_keys=True, separators=(",", ":"), allow_nan=False),
            "Fresh opaque lease wire identity changed")
    for key in ("started_at", "expires_at"):
        require(type(lease.get(key)) in (int, float) and math.isfinite(lease[key]) and lease[key] == expected[key],
                "Fresh lease " + key + " differs from the claim")
    remaining = lease.get("remaining_seconds")
    require(type(remaining) in (int, float) and math.isfinite(remaining) and remaining > 0,
            "Fresh lease has no positive finite remaining time")
    return lease

def assert_live_lease(root, expected, record):
    """One ordinary coordination read, immediately before the sole instrument dispatch."""
    argv = [LEASE_CLI, "--actor", LEASE_ACTOR]
    request = (json.dumps(LEASE_REQUEST, separators=(",", ":")) + "\n").encode()
    check = record["leaseCheck"] = {"passed": False, "argv": argv, "request": LEASE_REQUEST,
                                     "stdout": "lease-read.stdout", "stderr": "lease-read.stderr",
                                     "exitCode": None}
    try:
        (root / "lease-read.request.json").write_bytes(request)
        with (root / check["stdout"]).open("xb") as out, (root / check["stderr"]).open("xb") as err:
            result = subprocess.run(argv, input=request, stdout=out, stderr=err, check=False)
        check["exitCode"] = result.returncode
        lease = validate_live_lease(expected, result.returncode,
                                    (root / check["stdout"]).read_bytes(), (root / check["stderr"]).read_bytes())
        check["observedLease"] = lease
        check["passed"] = True
    except Exception as error:
        check["error"] = str(error)
        raise


def require_bound_pair():
    for label, digest in (("installed APP", PACKAGES[APP][1]),
                          ("installed TEST", PACKAGES[TESTS][1]),
                          ("successful sign join", TESTS_SIGN_JOIN_SHA256),
                          ("exact selector DEX metadata", TESTS_DEX_METADATA_SHA256)):
        require(isinstance(digest, str) and re.fullmatch(r"[0-9a-f]{64}", digest) is not None,
                "UNBOUND " + label + "; parent must seal the coherent APP/TEST and same-APK sign/DEX binding first")


def fixture_receipt(path, expected_sha256):
    require(isinstance(expected_sha256, str) and re.fullmatch(r"[0-9a-f]{64}", expected_sha256),
            "Exact parent-sealed fixture receipt hash is required")
    path = Path(path)
    require(path.is_absolute() and path.is_file() and 0 < path.stat().st_size <= 65536,
            "Expected one small local RD fixture receipt")
    raw = path.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == expected_sha256, "Fixture admission receipt bytes changed")
    receipt = strict_json(raw)
    require(isinstance(receipt, dict) and set(receipt) == {
        "schema", "kind", "status", "sourceCheckpoint", "sourceTree", "packages", "signJoinSha256",
        "selectorMetadataSha256", "selectors", "manifestPolicy", "manifests", "service", "sdkToolSha256",
        "producerSha256", "deviceExecution", "testsExecuted"}, "Unexpected fixture receipt schema")
    require(type(receipt["schema"]) is int and receipt["schema"] == 1 and
            receipt["kind"] == "ALLDOC_READER_FIXTURE_STATIC_ADMISSION" and
            receipt["status"] == "PASS_STATIC_FIXTURE_ADMISSION" and
            receipt["deviceExecution"] is False and receipt["testsExecuted"] is False,
            "Receipt is not a static fixture admission PASS")
    require(receipt["sourceCheckpoint"] == SOURCE_CHECKPOINT and receipt["sourceTree"] == SOURCE_TREE and
            receipt["signJoinSha256"] == TESTS_SIGN_JOIN_SHA256 and
            receipt["selectorMetadataSha256"] == TESTS_DEX_METADATA_SHA256 and
            receipt["producerSha256"] == STATIC_PRODUCER_SHA256 and
            receipt["sdkToolSha256"] == STATIC_SDK_TOOL_SHA256, "Static fixture provenance differs")
    require(receipt["packages"] == {package: {"uid": PACKAGES[package][0], "sha256": PACKAGES[package][1]}
                                    for package in (APP, TESTS)}, "Static/installed APK identity binding differs")
    require(receipt["selectors"] == list(MOUNTED_SELECTORS), "Static fixture selector inventory differs")
    policy = receipt["manifestPolicy"]
    require(isinstance(policy, dict) and set(policy) == {"retainedPredicate", "fixtureStandardNonDocument",
            "fixtureEnabledNoReparentNoAlias", "helperAutoRemove", "helperAffinity", "targetDebuggable"},
            "Fixture policy is incomplete")
    require(policy["retainedPredicate"] == {"component": FIXTURE_ACTIVITY, "affinity": APP + ".reader.fixture",
            "exported": False, "mainAffinityDefaultOrPackage": True, "runtimeIsolationQualified": False},
            "Static fixture manifest predicate differs")
    require(all(policy[key] is True for key in ("fixtureStandardNonDocument", "fixtureEnabledNoReparentNoAlias",
            "helperAutoRemove", "targetDebuggable")) and isinstance(policy["helperAffinity"], str) and
            policy["helperAffinity"] != APP + ".reader.fixture", "Unsafe fixture/helper manifest policy")
    require(isinstance(receipt["manifests"], dict) and set(receipt["manifests"]) == {APP, TESTS} and
            all(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value)
                for value in receipt["manifests"].values()), "Manifest byte pins are missing")
    service = receipt["service"]
    require(isinstance(service, dict) and set(service) == {"entry", "provider", "sha256"} and
            service["entry"] == INVOKER_SERVICE and service["provider"] == INVOKER_CLASS and
            isinstance(service["sha256"], str) and re.fullmatch(r"[0-9a-f]{64}", service["sha256"]),
            "Invoker service byte/provider pin differs")
    return receipt, raw


def installed_fixture_admission(read, phase):
    sdk = read(phase + "-sdk", "shell", "getprop", "ro.build.version.sdk").strip()
    require(re.fullmatch(r"[1-9][0-9]*", sdk) is not None and int(sdk) >= 29, "Fixture teardown requires API29+")
    resolved = {}
    for package, component, label in ((APP, FIXTURE_ACTIVITY, "reader"), (APP, MAIN_ACTIVITY, "main"),
                                       (TESTS, HELPER_ACTIVITY, "helper")):
        text = read(phase + "-resolve-" + label, "shell", "cmd", "package", "resolve-activity", "--components",
                    "--user", "0", "-n", shlex.quote(package + "/" + component)).strip()
        expected = {package + "/" + component}
        if component.startswith(package + "."):
            expected.add(package + "/" + component[len(package):])
        require(text in expected, "Installed component cannot resolve exactly: " + component)
        resolved[label] = package + "/" + component
    states = {}
    for package in (APP, TESTS):
        dump = read(phase + "-component-state-" + package, "shell", "dumpsys", "package", package)
        require(re.search(r"^\s*(?:appId|userId)=" + str(PACKAGES[package][0]) + r"\s*$", dump, re.M),
                "Installed activity package UID differs")
        rows = list(re.finditer(r"^( +)User 0: ([^\n]+)$", dump, re.M))
        require(len(rows) == 1, "Missing/duplicate installed user state")
        row = rows[0]
        for field, value in (("installed", "true"), ("hidden", "false"), ("suspended", "false")):
            require(re.findall(r"\b" + field + r"=([^ ]+)", row[2]) == [value], "Unavailable installed activity: " + field)
        require(re.findall(r"\benabled=([0-9]+)", row[2]) in (["0"], ["1"]), "Disabled installed package")
        # Static manifest defaults only describe installed behavior in the absence of component overrides.
        section = []
        for line in dump[row.end():].splitlines():
            if line.strip() and len(line) - len(line.lstrip()) <= len(row[1]):
                break
            section.append(line)
        require(not re.search(r"(?m)^\s*(?:enabledComponents|disabledComponents):", "\n".join(section)),
                "Per-user activity overrides require separate admission")
        states[package] = {"uid": PACKAGES[package][0], "componentOverrides": "absent", "enabled": True}
    return {"sdk": int(sdk), "resolved": resolved, "user0": states}


CASE_PROFILES = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/current-cohort-sdk-runtime-adapter-20261204/bound-current71-phase02-toolbar2-20261204/runtime/CASE-PROFILES.json', 'bytes': 64473, 'sha256': 'f96c68118a549f0bd920b30a91d1d551375f66842523f5c9f257c6caeda10dde'}
COMPILED_SOURCE = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/toolbar-r4-current-app-test-compile-20261204/test-consumer/TEST-SOURCE-PINS.json', 'bytes': 47851, 'sha256': 'b678b346e8136330e79f22977da4f96d06f8fd3abbda7d7fc4726a2c5bd466fd'}

def case_profile(selector):
    path=Path(__file__).resolve().parent.parent/'CASE-PROFILES.json'
    raw=path.read_bytes()
    require(len(raw)==CASE_PROFILES['bytes'] and hashlib.sha256(raw).hexdigest()==CASE_PROFILES['sha256'], 'Exact current per-case source profiles differ')
    profiles=strict_json(raw)
    require(profiles['sourcePins']==COMPILED_SOURCE and profiles['selectors']==list(MOUNTED_SELECTORS) and set(profiles['profiles'])==set(MOUNTED_SELECTORS), 'Current source/per-case coverage differs')
    require(selector in profiles['profiles'], 'Current selector lacks an explicit case route')
    return profiles['profiles'][selector]


def run(adb, serial, root, selector, caller_binding, expected_lease_json, fixture_path, fixture_sha256):
    require(selector in MOUNTED_SELECTORS, 'One exact selected current-cohort singleton required')
    profile = case_profile(selector)
    route = profile['route']
    require(route in {'plain_singleton','publication_cooperative','worksheet_landscape','both_strips','external_unqualified','pdf_rtl_diagnostic','mounted_retry','native_gutter'}, 'UNQUALIFIED unknown per-case route')
    expected_activity, expected_window, caller_task = caller_binding
    record = {'selector': selector, 'runner': RUNNER, 'target': APP, 'dispatched': False,
        'expectedCaller': expected_activity, 'expectedWindow': expected_window, 'callerTask': caller_task,
        'junitPass': False, 'preserved': False, 'errors': [], 'commands': [], 'targetAppSha256': PACKAGES[APP][1],
        'testBinding': {'apkSha256': PACKAGES[TESTS][1], 'signJoinSha256': TESTS_SIGN_JOIN_SHA256,
            'selectorMetadataSha256': TESTS_DEX_METADATA_SHA256}, 'caseProfile': profile,
        'typedEvidence': None}
    nonce = uuid.uuid4().hex if profile.get('nonce') else None
    worksheet = route == 'worksheet_landscape'
    recipes.PACKAGES = PACKAGES
    record.update(nonce=nonce, callerGeometry={})
    prefix = [adb, '-H', '127.0.0.1', '-P', '5037', '-s', serial]

    def command(label, *argv, output_name=None):
        require(output_name is None or Path(output_name).name == output_name, 'Only fixed evidence basenames')
        stdout = root / (output_name or (label + '.stdout'))
        stderr = root / (label + '.stderr')
        with stdout.open('xb') as out, stderr.open('xb') as err:
            result = subprocess.run(prefix + list(argv), stdout=out, stderr=err, check=False)
        record['commands'].append({'label': label, 'argv': list(argv), 'exitCode': result.returncode,
                                  'stdout': stdout.name, 'stderr': stderr.name})
        return result.returncode, stdout.read_bytes(), stderr.read_bytes()

    def read(label, *argv):
        status, out, err = command(label, *argv)
        require(status == 0 and out and not err, 'Incomplete readback ' + label)
        return out.decode('utf-8', 'strict')

    try:
        require(route != 'external_unqualified', 'UNQUALIFIED_PER_CASE: no qualified typed runtime route for this selector')
        require_bound_pair()  # Before all phone/broker reads. All actual signed current-cohort headers stay null in this source cut.
        expected_lease = strict_json(expected_lease_json)
        validate_expected_lease(expected_lease)
        (root / 'expected-lease.json').write_text(json.dumps(expected_lease, indent=2) + '\n')
        static_fixture, fixture_raw = fixture_receipt(fixture_path, fixture_sha256)
        (root / 'FIXTURE-ADMISSION.json').write_bytes(fixture_raw)
        record['staticFixtureAdmissionSha256'] = fixture_sha256
        record['staticFixtureAdmission'] = static_fixture
        caller_start = rotation_scene(read,'before',caller_binding,scene,require_single_caller_window) if worksheet else scene(read,'before',caller_binding)
        record['callerGeometry']['before'] = caller_start
        before = package_state(read,'before')
        fixture_before = installed_fixture_admission(read,'before-fixture')
        record['installedFixtureBefore'] = fixture_before
        if profile.get('minSdk'):
            require(fixture_before['sdk'] >= profile['minSdk'], 'Case API filter/skip is not a runtime PASS')
        data_before = app_data(read,'before')
        require(len(data_before) == 35, 'Expected current complete35 app-data snapshot')
        record['appDataFileCount'] = len(data_before)
        registration = read('instrumentation-registration','shell','pm','list','instrumentation',APP)
        require(valid_runner_registration(registration), 'Exact ordinary runner/known cleanup registration required')
        require(package_state(read,'admission') == before, 'Package binding changed before dispatch')
        require(installed_fixture_admission(read,'admission-fixture') == fixture_before, 'Installed fixture changed before dispatch')
        require(fixture_receipt(fixture_path,fixture_sha256)[0] == static_fixture, 'Static fixture input changed')
        admission = rotation_scene(read,'admission',caller_binding,scene,require_single_caller_window) if worksheet else scene(read,'admission',caller_binding)
        require(admission == caller_start, 'Caller/input/ordered Recents changed')
        extras = ()
        if worksheet:
            witness = caller_binding_json(admission,nonce,caller_task)
            record['callerWitnessBinding'] = strict_json(witness)
            extras = ('-e','alldocEvidenceNonce',nonce,'-e','alldocWorksheetRotationCaller',shlex.quote(witness))
        elif route == 'both_strips':
            extras = recipes.ordinary_extras(selector,nonce,expected_activity)
        elif nonce is not None:
            extras = ('-e','alldocEvidenceNonce',nonce)
        # Last external read before dispatch, unchanged opaque owner/wire validation; no renewal/release inference.
        assert_live_lease(root,expected_lease,record)
        if route == 'publication_cooperative':
            require(record['leaseCheck']['observedLease']['remaining_seconds'] >= profile['lateLeaseRequiredSeconds'],
                    'This exact R2 singleton needs its declared285s cooperative body+cleanup+caller-restoration allowance')
            record['cooperativeAllowanceMillis'] = profile['allowanceMillis']
            record['hardPreemptionGuaranteed'] = False
        record['dispatched'] = True
        try:
            status, out, err = command('junit','shell','am','instrument','--user','0','-w','-r','-e','class',selector,*extras,RUNNER)
            if route in ('pdf_rtl_diagnostic','mounted_retry'):
                parsed = case_runtime.parse_typed_junit(out.decode('utf-8','strict'),selector,route,nonce)
                record['typedJUnit'] = parsed
                record['junitPass'] = status == 0 and not err and parsed['passed']
            else:
                record['junitPass'] = status == 0 and not err and junit_pass(out.decode('utf-8','replace'),selector)
            record['junitExit'] = status
        except Exception as error:
            record['errors'].append('junit: '+str(error))
        finally:
            def same_scene():
                after = rotation_scene(read,'after',caller_binding,scene,require_single_caller_window) if worksheet else scene(read,'after',caller_binding)
                record['callerGeometry']['after'] = after
                return restored_scene(caller_start,after) if worksheet else after == caller_start
            checks = {}
            for name, compare in (
                ('scene',same_scene), ('packages',lambda:package_state(read,'after') == before),
                ('appData',lambda:app_data(read,'after') == data_before),
                ('registration',lambda:read('after-registration','shell','pm','list','instrumentation',APP) == registration),
                ('installedFixture',lambda:installed_fixture_admission(read,'after-fixture') == fixture_before),
                ('staticFixtureReceipt',lambda:fixture_receipt(fixture_path,fixture_sha256)[0] == static_fixture)):
                try: checks[name] = bool(compare())
                except Exception as error:
                    checks[name] = False; record['errors'].append(name+': '+str(error))
            record['preservationChecks'] = checks
            record['preserved'] = all(checks.values())
        if route == 'worksheet_landscape':
            evidence = recipes.collect_worksheet_evidence(command,'cache/worksheet-light-landscape-'+nonce,nonce)
            record['typedEvidence'] = evidence
            for key in ('callerInteraction','ownedRotations'):record['preservationChecks'][key] = False
            try:
                require(evidence['artifacts']['report.json']['verified'],'Native worksheet report unverified')
                native = strict_json((root/'report.json').read_bytes());after = record['callerGeometry']['after']
                record['preservationChecks']['callerInteraction'] = caller_witness(native,caller_start,after,witness,nonce)
                record['preservationChecks']['ownedRotations'] = round_trip(caller_start,after,native['orientationBefore']['taskId'])
            except Exception as error:record['errors'].append('rotation witness: '+str(error))
        elif route == 'both_strips':
            record['typedEvidence'] = recipes.collect_both_strips(command,'cache/ordinary-present-edges-'+nonce,nonce)
        elif route in ('mounted_retry','native_gutter'):
            record['typedEvidence'] = case_runtime.collect_evidence(command,selector,route,nonce,PACKAGES)
        if record['typedEvidence'] is not None:
            record['typedEvidence']['binding'] = dict(selector=selector,nonce=nonce,compiledSourceSha256=COMPILED_SOURCE['sha256'],
                testSourceSha256=profile['source']['sha256'],installedPackages=before,
                metadataSha256=TESTS_DEX_METADATA_SHA256,signJoinSha256=TESTS_SIGN_JOIN_SHA256)
            record['errors'].extend(record['typedEvidence']['errors'])
        record['preserved'] = all(record['preservationChecks'].values())
    except Exception as error:
        record['errors'].append(str(error))
    finally:
        (root/'RESULT.json').write_text(json.dumps(record,indent=2)+'\n')
        entries = [hashlib.sha256(p.read_bytes()).hexdigest()+'  '+p.name for p in sorted(root.iterdir()) if p.is_file()]
        (root/'SHA256SUMS').write_text('\n'.join(entries)+'\n')
        print(json.dumps({key:record[key] for key in ('selector','dispatched','junitPass','preserved','errors')}),flush=True)
    evidence = record['typedEvidence']
    return 0 if (record['junitPass'] and record['preserved'] and not record['errors']
        and (evidence is None or (evidence['reportPass'] and evidence['artifactsVerified']))) else 1




if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("adb_path")
    parser.add_argument("serial")
    parser.add_argument("selector", choices=MOUNTED_SELECTORS)
    parser.add_argument("--expected-caller", required=True, help="Exact fresh topResumedActivity value")
    parser.add_argument("--expected-window", required=True, help="Fresh focused window token")
    parser.add_argument("--caller-task", required=True, type=int, help="Fresh caller Recents task ID")
    parser.add_argument("--expected-lease", required=True,
                        help="Exact fresh own MCP claim lease JSON; native owner, no secret token")
    parser.add_argument("--fixture-admission", required=True, type=Path,
                        help="Parent-transferred small Cloud static receipt at an RD-local path")
    parser.add_argument("--fixture-admission-sha", required=True,
                        help="Exact parent-sealed SHA-256 of that static receipt")
    args = parser.parse_args()
    adb_path, serial, selector = args.adb_path, args.serial, args.selector
    caller_binding = bind_external_caller(args.expected_caller, args.expected_window, args.caller_task)
    require(Path(adb_path).is_absolute() and Path(adb_path).is_file(), "Use the parent's existing absolute adb path")
    require(re.fullmatch(r"[A-Za-z0-9_-]+", serial), "Expected the admitted existing device serial")
    root = Path("/home/a/.tmp/alldoc") / (ROOT_PREFIX + uuid.uuid4().hex)
    root.mkdir(mode=0o700)
    sys.exit(run(adb_path, serial, root, selector, caller_binding, args.expected_lease,
                 args.fixture_admission, args.fixture_admission_sha))
