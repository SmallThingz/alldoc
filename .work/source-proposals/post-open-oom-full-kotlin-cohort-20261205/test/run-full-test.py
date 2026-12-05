#!/usr/bin/env python3
"""Compile the complete 138-selector TEST owner/helper source union against a closed fresh APP module."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import signal
import stat
import subprocess
import time
import zipfile

HERE = Path(__file__).resolve().parent
SCOPE = "FULL_TEST_MODULE_COMPILE_ONLY_PROVENANCE"
B = Path("/dev/shm/alldoc-control8a-build-c64cc5a")
LOCK = Path("/dev/shm/alldoc-prod-combined-debug-build.lock")
EXPECTED_HERE = B / "source-proposals/post-open-oom-full-kotlin-cohort-20261205/test"
PHASE = HERE / "full-test-actual-01"
def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def identity(x):
    return x.st_dev, x.st_ino, x.st_size, x.st_mtime_ns, x.st_ctime_ns, x.st_mode, x.st_nlink


def pin(path, is_json=False, physical_path=None):
    path = Path(path)
    physical = Path(physical_path) if physical_path else path
    require(path.resolve(strict=True) == physical and physical.resolve(strict=True) == physical,
            f"Physical path association differs: {path}")
    fd = os.open(physical, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as stream:
        before = os.fstat(fd)
        require(stat.S_ISREG(before.st_mode), f"Expected regular file: {path}")
        if is_json:
            body = stream.read(4 * 1024 * 1024 + 1)
            require(len(body) == before.st_size <= 4 * 1024 * 1024, f"Unexpected JSON size: {path}")
            digest = hashlib.sha256(body).hexdigest()
        else:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        require(path.resolve(strict=True) == physical
                and identity(before) == identity(os.fstat(fd)) == identity(physical.lstat()) == identity(path.stat()),
                f"Input moved: {path}")
    result = dict(path=str(path), bytes=before.st_size, sha256=digest)
    return (result, json.loads(body)) if is_json else result


def same_pin(actual, wanted):
    return all(actual[key] == wanted[key] for key in ("path", "bytes", "sha256"))


def read(wanted):
    actual, data = pin(wanted["path"], True)
    require(same_pin(actual, wanted), f"JSON pin differs: {wanted['path']}")
    return data


def require_pin(row):
    require(same_pin(pin(row["path"]), row), f"Pin differs: {row['path']}")


def lock_guard(fd, spec):
    for node in (LOCK.lstat(), os.fstat(fd)):
        require(stat.S_ISREG(node.st_mode)
                and dict(dev=node.st_dev, ino=node.st_ino, mode=stat.S_IMODE(node.st_mode),
                         nlink=node.st_nlink, uid=node.st_uid, gid=node.st_gid) == spec,
                "Existing EXNB lock generation drifted")


def finance_snapshot(bill, finance):
    require(0 <= time.time_ns() - finance["observedAtNs"] <= 300_000_000_000, "Finance expired")
    need = bill["additionalBytesRequired"]
    reserve = bill["independentlyRetainedFreeBytes"]
    require(set(finance["availableBytes"]) == set(finance["retainedFreeBytes"]) == set(need), "Expected both filesystems")
    free = {}
    for path in need:
        retained = finance["retainedFreeBytes"][path]
        observed = finance["availableBytes"][path]
        require(type(retained) is int and type(observed) is int and retained >= reserve[path],
                "Turing finance omits the reserved capacity")
        info = os.statvfs(path)
        free[path] = info.f_bavail * info.f_frsize
        require(min(free[path], observed) >= need[path] + retained, f"Capacity does not fit on {path}")
    cg = Path("/sys/fs/cgroup")
    before = int((cg / "memory.current").read_text())
    maximum = int((cg / "memory.max").read_text())
    statistics = {key: int(value) for key, value in
                  (line.split() for line in (cg / "memory.stat").read_text().splitlines())}
    after = int((cg / "memory.current").read_text())
    require(maximum == int((cg / "memory.max").read_text()) == finance["memoryMaxBytes"] > 0, "Cgroup max differs")
    current = max(before, after)
    eligible = min(current, max(0, statistics["file"] - statistics["shmem"]
                                - statistics["file_dirty"] - statistics["file_writeback"]))
    reclaim = max(0, current + bill["additionalMemoryBytesRequired"] - maximum)
    require(reclaim <= eligible, "Clean non-SHM file-cache-aware plan does not fit")
    return dict(freeBytes=free, requiredBytes=need, retainedBytes=finance["retainedFreeBytes"],
                currentMemoryBytes=current, memoryMaxBytes=maximum, additionalMemoryBytes=bill["additionalMemoryBytesRequired"],
                requiredReclaimBytes=reclaim, eligibleCleanNonShmemBytes=eligible, actualReclaimMeasured=False)


def sync():
    fd = os.open(PHASE, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def emit(leaf, data):
    path = PHASE / leaf
    with path.open("x", encoding="utf-8") as target:
        json.dump(data, target, indent=2)
        target.write("\n")
        target.flush()
        os.fsync(target.fileno())
    sync()
    return pin(path)


def wait_for_compiler(argv, env, lock, child):
    log_path = PHASE / "compiler.log"
    process = None
    signals = []

    def stop_owned_process():
        if process is not None and process.poll() is None:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass

    def cancel(signum, _frame):
        signals.append(signum)
        stop_owned_process()

    handlers = {signum: signal.signal(signum, cancel) for signum in (signal.SIGINT, signal.SIGTERM)}
    try:
        with log_path.open("xb") as log:
            require(not signals, "Compile cancelled before launch")
            process = subprocess.Popen(argv, cwd=PHASE, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                       stderr=subprocess.STDOUT, pass_fds=(lock,), start_new_session=True)
            if signals:
                stop_owned_process()
            child.update(pid=process.pid, parentPid=os.getpid(), startedNs=time.time_ns())
            try:
                emit("PROCESS.json", child)
                count = 0
                while chunk := process.stdout.read(65536):
                    count += len(chunk)
                    require(count <= 4 * 1024**2, "Compiler log exceeded its 4 MiB allocation")
                    log.write(chunk)
            except BaseException:
                stop_owned_process()
                raise
            finally:
                process.stdout.close()
                child.update(exitCode=process.wait(), finishedNs=time.time_ns(), operatorSignals=signals.copy())
                log.flush()
                os.fsync(log.fileno())
        child["log"] = pin(log_path)
        require(not signals, "Compile cancelled by outer driver signal")
    finally:
        for signum, handler in handlers.items():
            signal.signal(signum, handler)



def class_tree(root, wanted):
    root = Path(root)
    require(root.resolve(strict=True) == root and root.is_dir(), f"Class directory alias: {root}")
    actual = {}
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), f"Class tree member alias: {path}")
        if path.is_dir():
            continue
        named = str(path)
        require(named in wanted, f"Unexpected class tree member: {path}")
        row = pin(path)
        require(same_pin(row, wanted[named]), f"Changed class tree member: {path}")
        actual[named] = row
    require(actual.keys() == wanted.keys(), f"Incomplete class tree: {root}")
    return list(actual.values())


def library_rows(inputs):
    proof = inputs["libraryAdoption"]
    closure = read(proof["outside"])
    result = read(proof["result"])
    terminal = read(proof["terminal"])
    release = read(proof["release"])
    binding = read(proof["producerBinding"])
    original = read(binding["originalOutsideClosure"])
    ui_result = read(binding["producerResult"])
    ui_terminal = read(binding["producerTerminal"])
    ui_release = read(binding["producerRelease"])
    whole = read(binding["producerWholeJarProof"])
    abi = read(binding["producerAbiProof"])
    require(closure["status"] == "ORIGINAL_LIBRARY_SIX_FILE_ADOPTION_02_CLOSED0"
            and closure["toolExitCode"] == 0 and closure["result"] == proof["result"]
            and terminal["status"] == "CLOSED0" and terminal["exitCode"] == 0
            and terminal["result"] == release["result"] == proof["result"]
            and terminal["release"] == proof["release"] and release["released"] and release["fdClosed"]
            and result["status"] == "LIBRARY_COMPOSED71_SIX_CANONICAL_FILES_ADOPTED"
            and result["actualUiJar"] == binding["actualUiJar"] == inputs["newUiJar"],
            "Original six-file library adoption is not joined/closed")
    require(original["status"] == "ORIGINAL_CHANGED_UI_S4_WHOLE_JAR_CLOSED0"
            and original["originalExecution"]["observedExitCode"] == 0
            and original["sourcePins"] == binding["producerSourcePins"] == proof["producerSourcePins"]
            and original["qualifiedWholeJar"] == whole["jar"] == ui_result["output"]["jar"] == inputs["newUiJar"]
            and ui_terminal["status"] == "CLOSED0" and ui_terminal["exitCode"] == 0
            and ui_terminal["result"] == ui_release["result"] == binding["producerResult"]
            and ui_terminal["release"] == binding["producerRelease"] and ui_release["released"] and ui_release["fdClosed"]
            and ui_result["guardsMatch"] and [row["exitCode"] for row in ui_result["stages"]] == [0, 0, 0, 0]
            and whole["fullModuleCarriedByteExact"] and whole["compiledWholeKotlinSources"] == 2
            and whole["sourceAssociationTree"] == "b88964486fbf04e111e9b81fa109a41108481413"
            and abi["status"] == "ABI_OWNERSHIP_AND_EMPTY_PARTIAL_MODULE_PROVED"
            and abi["partialModulePackageParts"] == abi["partialModuleMetadataParts"] == 0,
            "Successful original incremental UI output proof differs")
    for key in ("normalGradleProducer", "whole420SourceRecompile", "appOrTestRecompiled", "runtimeQualified"):
        require(ui_result[key] is False and whole[key] is False, "Incremental UI scope differs")
    require(len(result["changedFiles"]) == 6 and result["protectedBookends"]["protectedNine"] == 9,
            "Library adoption write-set/bookend differs")
    source_council = read(closure["council"])
    controls = read(closure["controls"])
    accepted_posts = {str(Path("/workspace/alldoc") / row["relativePath"]): row
                      for row in source_council["acceptedCodeCandidates"]}
    require(source_council["decision"] == "ACCEPT_SOURCE_ONLY" and source_council["findings"] == []
            and len(accepted_posts) == 6
            and all(row["postimage"]["bytes"] == accepted_posts[row["postimage"]["path"]]["candidate"]["bytes"]
                    and row["postimage"]["sha256"] == accepted_posts[row["postimage"]["path"]]["candidate"]["sha256"]
                    and row["mode"] == accepted_posts[row["postimage"]["path"]]["mode"]
                    for row in result["changedFiles"])
            and controls["status"] == "FOCUSED_BOOTSTRAP_AND_NOTICE_CONTROLS_PASS"
            and controls["testsRun"] == 4 and controls["subprocessExitCodes"] == [0, 0],
            "Adopted six-code council or focused controls differ")
    rows = list(proof.values()) + [closure[key] for key in
        ("council", "controls", "transactionSource", "preservedFailureClosure", "preservedFailedSource")]
    adoption_seal = read(result["sourceSeal"])
    rows += [result["sourceSeal"]] + adoption_seal["files"]
    for key in ("producerSourcePins", "producerCodeCouncil", "originalOutsideClosure", "producerResult",
                "producerWholeJarProof", "producerAbiProof", "producerTerminal", "producerRelease", "producerStart",
                "producerActualFinance", "actualUiJar"):
        rows.append(binding[key])
    producer_seal = read(binding["producerSourcePins"])
    rows += producer_seal["files"]
    post_by_path = {row["postimage"]["path"]: row for row in result["changedFiles"]}
    prior_start = read(proof["producerStart"])
    for row in prior_start["protectedInputs"]["files"]:
        if row["path"] in post_by_path:
            require(same_pin(row, post_by_path[row["path"]]["preimage"]), "Unreviewed mutable historical role")
            rows.append(post_by_path[row["path"]]["postimage"])
        else:
            rows.append(row)
    for row in result["changedFiles"]:
        rows += [row["postimage"], row["backup"]]
        require(stat.S_IMODE(Path(row["postimage"]["path"]).lstat().st_mode) == row["mode"], "Adopted mode differs")
    frozen_inputs = read(proof["producerInputs"])
    for row in frozen_inputs["sourceAssociation"]["before"]:
        rows.append(dict(path=str(Path(frozen_inputs["sourceAssociation"]["root"]) / row["relativePath"]),
                         bytes=row["bytes"], sha256=row["sha256"]))
    return rows, frozen_inputs["literalClasspathAliases"]


def full_app_proof(inputs, binding_pin):
    proof = read(binding_pin)
    expected = inputs["appProducer"]
    require(proof["sourcePins"] == expected["sourcePins"] and proof["inputs"] == expected["inputs"]
            and proof["classesRoot"] == expected["classesRoot"], "New APP Source/output namespace differs")
    seal = read(proof["sourcePins"])
    source = read(proof["inputs"])
    closure = read(proof["closure"])
    result = read(proof["result"])
    terminal = read(proof["terminal"])
    release = read(proof["release"])
    council = read(proof["acceptance"])
    finance = read(proof["finance"])
    require(closure["result"] == terminal["result"] == release["result"] == proof["result"]
            and closure["terminal"] == proof["terminal"] and closure["release"] == terminal["release"] == proof["release"]
            and closure["sourcePins"] == proof["sourcePins"] and closure["sourceInputs"] == proof["inputs"]
            and closure["acceptance"] == proof["acceptance"] and closure["finance"] == proof["finance"]
            and closure["actualToolExitCode"] == closure["compilerExitCode"] == 0
            and terminal["status"] == "CLOSED0" and terminal["exitCode"] == terminal["compilerExitCode"] == 0
            and terminal["lockReleased"] and terminal["lockFdClosed"] and release["released"] and release["fdClosed"]
            and result["status"] == "FULL_MODULE_COMPILED" and result["guardsMatch"] is True
            and result["sourceCount"] == 246 and result["actualCompiler"]["exitCode"] == 0
            and result["qualifiedUiJar"] == source["uiCompileJar"] == inputs["newUiJar"]
            and result["libraryAdoption"] == inputs["libraryAdoption"]["result"],
            "New original full APP did not close0 against the adopted UI/Source")
    require(expected["driver"] in seal["files"] and expected["command"] in seal["files"]
            and expected["inputs"] in seal["files"]
            and council["decision"] == "ACCEPT" and council["command"] == finance["command"] == expected["command"]
            and council["driver"] == expected["driver"] and finance["acceptance"] == proof["acceptance"]
            and finance["operator"] == "Turing", "New APP Source council/finance association differs")
    files = result["output"]["files"]
    require(len(files) == result["output"]["count"] == proof["outputFiles"] == closure["outputFiles"]
            and all(row["path"] == str(Path(expected["classesRoot"]) / leaf) for leaf, row in files.items())
            and files["META-INF/app.kotlin_module"] == result["output"]["module"] == proof["module"] == closure["module"]
            and source["normalFriends"] == source["compilerPlugins"] == [] and source["normalModuleName"] == "app"
            and source["javaOnlyClassesRoot"] == inputs["reusedAppJavaOnlyClassesRoot"]
            and source["javaOnlyClasses"] == inputs["reusedAppJavaOnlyClasses"]
            and source["runtimeR"] == inputs["appRuntimeR"], "Whole new APP tree/module/interfaces differ")
    require(set(source["expectedOutputOwners"]) <= files.keys() and len(source["canonicalKotlinSources"]) == 246,
            "New APP missing expected full-module owners")
    rows = [binding_pin] + [proof[key] for key in ("closure", "sourcePins", "inputs", "result", "terminal", "release", "acceptance", "finance")]
    rows += seal["files"] + source["canonicalKotlinSources"] + source["nativePreservation"]
    rows += [row[role] for row in source["generatedInterfaceInputs"] for role in ("canonical", "qualified")]
    return rows, class_tree(expected["classesRoot"], {row["path"]: row for row in files.values()})


def prepare(config):
    inputs = read(config["inputs"])
    bill = read(config["budget"])
    audit = read(inputs["testCompilerAudit"])
    java = read(inputs["testJavaInputAudit"])
    java_out = read(inputs["testJavaOutputAudit"])
    focused = read(inputs["focusedSourceAudit"])
    compiler = read(inputs["compilerIdentityEntryAudit"])
    require(HERE == EXPECTED_HERE and HERE.resolve(strict=True) == HERE and config["scope"] == inputs["scope"] == bill["scope"] == SCOPE
            and config["actualPhase"] == str(PHASE) and bill["inputs"] == config["inputs"], "Exact TEST Source/phase association differs")
    intake = read(inputs["currentIntake"]["intake"])
    base_selection = read(inputs["currentIntake"]["selectors"])
    addendum = read(inputs["currentIntake"]["pdfRoutesAddendum"])
    bundle = read(inputs["currentIntake"]["pins"])
    require(inputs["currentIntake"]["intake"] in bundle["files"] and inputs["currentIntake"]["selectors"] in bundle["files"]
            and addendum["base"] == inputs["currentIntake"]["pins"]
            and addendum["baseActualBindings"] == inputs["currentIntake"]["actualBindings"], "Sealed Mill133/137 lineage differs")
    sources = inputs["kotlinSources"]
    expected_sources = []
    for row in intake["testKotlinWholeSources"]:
        source = dict(row["source"])
        if row["canonicalTarget"]:
            source["path"] = row["canonicalTarget"]
        expected_sources.append(source)
    expected_sources.append(addendum["wholeSourceAddition"])
    expected_sources.append(inputs["readerControlLabelClosure"]["wholeOwner"])
    overlay = inputs["openOomTestOverlay"]
    prior_intake = read(overlay["baseInputs"])
    old_owner_indexes = [index for index, row in enumerate(expected_sources)
                         if row["path"] == overlay["previousWholeTestOwner"]["path"]]
    require(len(old_owner_indexes) == 1 and expected_sources[old_owner_indexes[0]] == overlay["previousWholeTestOwner"]
            and overlay["adoptedWholeTestOwner"] == inputs["openOomAdoption"]["canonicalTest"]
            and overlay["newSelectors"] == ["app.smallthingz.alldoc.editing.MarkdownEditResultOwnerTest#openingMemoryFailureAfterSessionAcquisitionReleasesLeaseAndCannotBecomeCancellation"]
            and prior_intake["selection"]["selectedMethods"] == base_selection["selectedMethods"] + addendum["selectedAdditions"],
            "Finite adopted opening-OOM owner/one-selector overlay differs")
    expected_sources[old_owner_indexes[0]] = overlay["adoptedWholeTestOwner"]
    helper = inputs["readerControlLabelClosure"]
    helper_review = read(helper["intakeAddendum"])
    helper_seal = read(helper["intakePins"])
    prior = read(inputs["failedTest137"]["closure"])
    require(helper_seal["files"] == [helper["intakeAddendum"]]
            and helper_review["wholeSourceAddition"] == helper["wholeOwner"]
            and helper_review["failedSourceManifest"] == prior["sourceInputs"]
            and helper_review["appSourceManifest"] == overlay["historicalHelperReviewAppInputs"]
            and helper_review["uiRole"] == inputs["newUiJar"] and helper_review["findings"] == []
            and helper_review["counts"] == helper_seal["counts"] == dict(contributors=70, generatedTestBuildConfig=1,
                kotlinWholeSources=66, physicalJavaSources=3, physicalSourceFiles=69, physicalTestDeclarations=386,
                selected=137, selectedAPP=131, selectedUI=6, unselected=249)
            and all(row["source"] in expected_sources[:-1] for row in helper_review["existingWholeTestProviders"])
            and helper_review["testDeclarations"] == [dict(line=row["line"], selected=False, selector=row["selector"])
                for row in helper["newUnselectedDeclarations"]], "Exact independent whole-owner closure/counts differ")
    require(sources == expected_sources and len(sources) == len({row["path"] for row in sources}) == 66
            and sum(row["bytes"] for row in sources) == inputs["kotlinSourceBytes"] == 2309932
            and all(row["path"].endswith(".kt") for row in sources), "Exact whole TEST contributor closure differs")
    require(intake["testJavaWholeSources"] == inputs["reusedTestJavaSources"][1:]
            and intake["generatedTestBuildConfigSource"] == inputs["reusedTestJavaSources"][0], "Whole Java contributors differ")
    selection = inputs["selection"]
    selected = base_selection["selectedMethods"] + addendum["selectedAdditions"] + overlay["newSelectors"]
    declared = selection["declarations"]
    require(selected == selection["selectedMethods"] and len(selected) == len(set(selected)) == 138
            and sum(name.startswith("app.smallthingz.alldoc.") for name in selected) == 132
            and len(base_selection["selectedMethods"]) == 133 and len(addendum["selectedAdditions"]) == 4
            and selection["selectedAppCount"] == 132 and selection["selectedUiCount"] == 6
            and len(declared) == len({row["selector"] for row in declared}) == 387
            and set(selected) <= {row["selector"] for row in declared}
            and selection["unselectedDeclarations"] == [row for row in declared if row["selector"] not in selected]
            and len(selection["unselectedDeclarations"]) == 249
            and addendum["unselectedPdfDeclaration"] not in selected
            and addendum["worksheetInventoryOnly"]["newSelections"] == 0,
            "Explicit138 selection/387 physical/249 unselected declarations differ")
    require(len(base_selection["declarations"]) == 379 and not base_selection["unknownSelectedMethods"]
            and not base_selection["duplicateSelectedMethods"], "Base declaration authority differs")
    for row in declared:
        require(row["source"] in sources, "Declaration outside compiled owners")
        lines = Path(row["source"]["path"]).read_text().splitlines()
        name = row["selector"].split("#")[1]
        require(any("fun " + name + "(" in line for line in lines[row["line"] - 1:row["line"] + 5]),
                "Physical declaration Source pointer differs")
    original = audit["allContributorCli"]
    old_cp = audit["parsedCompilerClasspath"]
    require(len(old_cp) == 58 and original[:13] == ["-Xallow-no-source-files", "-classpath", os.pathsep.join(old_cp),
                "-d", original[4], "-Xfriend-paths=" + ",".join(audit["literalFriends"]), "-jvm-target", "17",
                "-module-name", "app", "-no-reflect", "-no-stdlib", "-Xuse-inline-scopes-numbers"]
            and audit["literalFriends"] == audit["parsedFriends"]
            and original[13:] == focused["kotlinJavaSources"] + focused["kotlinSources"], "Actual normal TEST option/contributor order differs")
    simple = lambda row: {key: row[key] for key in ("path", "bytes", "sha256")}
    require(len(java["orderedClasspath"]) == 59 and inputs["recordedTestLibraries"] == [simple(row) for row in java["orderedClasspath"][:58]]
            and old_cp == [row["path"] for row in inputs["recordedTestLibraries"]]
            and old_cp == [row["path"] for row in audit["orderedTaskLibraries"]]
            and java["orderedClasspath"][-1]["path"] == original[4] and java["orderedClasspath"][-1]["directory"],
            "Qualified58 TEST library authority/order differs")
    aliases = {row["path"]: row["physicalPath"] for row in java["orderedClasspath"][:58] if row["path"] != row["physicalPath"]}
    require(aliases == inputs["literalClasspathAliases"] and len(aliases) == 32
            and all(observed["physical"] == row["physicalPath"] for observed, row in
                    zip(audit["orderedTaskLibraries"], java["orderedClasspath"][:58], strict=True)), "Exact32 FD/name/physical associations differ")
    app_root = inputs["appProducer"]["classesRoot"]
    old_app = inputs["oldAppClasspathRole"]
    old_ui = inputs["oldUiClasspathRole"]
    require(audit["literalFriends"] == [old_app, old_ui] and old_cp.count(old_app) == old_cp.count(old_ui) == 1
            and inputs["orderedFriends"] == [app_root, inputs["newUiJar"]["path"]], "New APP/UI friend substitution/order differs")
    cp = [app_root] + [inputs["newUiJar"]["path"] if path == old_ui else path for path in old_cp if path != old_app]
    cp += [inputs["reusedAppJavaOnlyClassesRoot"], inputs["appRuntimeR"]["path"], inputs["reusedTestJavaOnlyClassesRoot"]]
    require(cp == inputs["orderedCompileClasspath"] and len(cp) == len(set(cp)) == 61
            and old_app not in cp and old_ui not in cp and original[4] not in cp
            and not any("/diagnostic-actual-" in path or "/test-diagnostic-actual-" in path for path in cp), "APP-first61 CP or stale output rejection differs")
    test_root = inputs["reusedTestJavaOnlyClassesRoot"]
    require(java_out["path"] == java_out["physicalPath"] == java["destination"] == test_root
            and inputs["reusedTestJavaOnlyClasses"] == [dict(path=str(Path(test_root) / row["relativePath"]),bytes=row["bytes"],sha256=row["sha256"]) for row in java_out["files"]]
            and len(java_out["files"]) == 8 and inputs["reusedTestJavaSources"] == [simple(row) for row in java["sources"]]
            and len(java["sources"]) == 4 and [row["path"] for row in java["sources"]] == focused["kotlinJavaSources"], "Java-only eight outputs/four contributors differ")
    profile = read(inputs["testJavaProfile"])
    require(profile["file"] == inputs["reusedTestJavaSources"][0] == focused["generatedTestBuildConfig"]
            and profile["debug"] is True and profile["readerTiming"] is True and inputs["testOwnR"] == inputs["recordedTestLibraries"][2], "Normal TEST Java/R profile differs")
    bootstrap = inputs["orderedCompilerBootstrapClasspath"]
    require(len(bootstrap) == 14 and compiler["defaultCompilerClasspath"] == bootstrap
            and compiler["canonicalVersion"] == inputs["compilerVersion"] == "2.4.21"
            and inputs["compilerMainClass"] == "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"
            and inputs["compilerPlugins"] == [] and inputs["normalModuleName"] == "app", "Compiler/module/plugins differ")
    require(bill["oneJvmOnly"] is True and bill["phaseJvmCount"] == 1 and bill["actualJavaProducer"] is False
            and sum(bill["rssComponents"].values()) == bill["fullCompileRssBytesRequired"] == 2240 * 1024**2
            and bill["rssComponents"]["maxCompilerHeap"] == 1024 * 1024**2
            and bill["rssComponents"]["maxCompilerMetaspace"] == 512 * 1024**2
            and sum(bill["shmComponents"].values()) == 64 * 1024**2
            and bill["additionalBytesRequired"] == {"/workspace/alldoc":131072,"/dev/shm":64 * 1024**2}
            and bill["independentlyRetainedFreeBytes"] == {"/workspace/alldoc":31719424,"/dev/shm":16777216}
            and bill["additionalMemoryBytesRequired"] == bill["fullCompileRssBytesRequired"] + sum(bill["additionalBytesRequired"].values())
            and bill["sourceCopiesBytes"] == bill["rootGeneratedOutputGrowthBytes"] == bill["existingOutputsCapacityCreditBytes"] == 0,
            "Full one-JVM TEST138 resource bill differs")
    argv = [inputs["javaExecutable"]["path"], "-Xmx1024m", "-XX:MaxMetaspaceSize=512m", "-XX:-UsePerfData",
            "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={PHASE / 'tmp'}", f"-Duser.home={PHASE / 'home'}",
            f"-XX:ErrorFile={PHASE}/hs_err_pid%p.log", "-cp", os.pathsep.join(row["path"] for row in bootstrap),
            inputs["compilerMainClass"], "-Xallow-no-source-files", "-classpath", os.pathsep.join(cp), "-d", str(PHASE / "classes"),
            "-Xfriend-paths=" + ",".join(inputs["orderedFriends"]), "-jvm-target", "17", "-module-name", "app", "-no-reflect",
            "-no-stdlib", "-Xuse-inline-scopes-numbers", *(row["path"] for row in inputs["reusedTestJavaSources"]), *(row["path"] for row in sources)]
    return inputs, bill, argv


def bookend(config, inputs, app_binding):
    app_rows, app_classes = full_app_proof(inputs, app_binding)
    lib_rows, preserved_aliases = library_rows(inputs)
    keys = ("focusedSourceAudit","testCompilerAudit","testJavaInputAudit","testJavaOutputAudit","testJavaProfile",
            "testClassInventory","compilerIdentityEntryAudit","javaExecutable","appRuntimeR","testManifest","testServiceRegistration","newUiJar")
    rows = config["protectedNine"] + config["frozenPins"] + [config["inputs"],config["budget"]]
    rows += [inputs[key] for key in keys] + inputs["kotlinSources"] + inputs["reusedTestJavaSources"]
    rows += inputs["recordedTestLibraries"] + inputs["orderedCompilerBootstrapClasspath"] + inputs["nativePreservation"] + app_rows + lib_rows
    proof = inputs["failedTest137"]
    closure = read(proof["closure"])
    result = read(proof["result"])
    terminal = read(proof["terminal"])
    release = read(proof["release"])
    source_seal = read(closure["sourcePins"])
    require(proof["root"] == str(B / "source-proposals/post-ui71-save-route-full-test-compile-20261205")
            and proof["phase"] == str(Path(proof["root"]) / "full-test-actual-01")
            and closure["status"] == "ORIGINAL_POST_ADOPTION_TEST137_COMPILE_FAILED_CLOSED1"
            and closure["actualToolExitCode"] == closure["compilerExitCode"] == 1
            and closure["sourceInputs"] == result["sourceManifest"]
            and closure["result"] == terminal["result"] == release["result"] == proof["result"]
            and closure["terminal"] == proof["terminal"] and closure["release"] == terminal["release"] == proof["release"]
            and closure["acceptance"] == proof["council"] and closure["finance"] == proof["finance"]
            and closure["fullAppBinding"] == result["fullAppBinding"] == proof["fullAppBinding"] == inputs["historicalAppOutputBinding"]
            and closure["compilerErrorCount"] == 1 and closure["outputFiles"] == 0
            and closure["module"] is None and closure["qualifiedTestOutput"] is None
            and closure["observedUnqualifiedFilesInClasses"] == [] and closure["guardsMatch"] is True
            and result["status"] == "COMPILE_FAILED" and result["output"] is None
            and result["actualCompiler"]["exitCode"] == 1 and result["guardsMatch"] is True
            and terminal["status"] == "CLOSED1" and terminal["exitCode"] == terminal["compilerExitCode"] == 1
            and terminal["lockReleased"] and terminal["lockFdClosed"] and release["released"] and release["fdClosed"],
            "Original failed TEST137 closure differs; it is not a successful producer")
    require(all(row in proof["sourceFiles"] for row in source_seal["files"])
            and closure["sourcePins"] in proof["sourceFiles"]
            and result["actualCompiler"]["log"] == proof["compilerLog"] == closure["compilerLog"]
            and closure["failureDiagnosis"]["symbol"] == "nativeTestReaderControlLabel"
            and closure["failureDiagnosis"]["realWholeHelperOwner"] == inputs["readerControlLabelClosure"]["wholeOwner"],
            "Original missing-helper diagnosis or Source pin association differs")
    root = Path(proof["phase"])
    inventory = []
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), "Failed phase alias")
        inventory.append(dict(relativePath=path.relative_to(root).as_posix(),
            kind="directory" if path.is_dir() else "file", pin=None if path.is_dir() else pin(path)))
    require(inventory == proof["phaseInventory"] and not any((root / "classes").rglob("*")),
            "Entire failed phase or empty class output changed")
    failure_rows = [proof[key] for key in ("closure","council","finance","fullAppBinding","result","terminal","release","compilerLog")]
    failure_rows += proof["sourceFiles"] + closure["retainedOutsideRecords"] + list(closure["retainedPhaseRecords"].values())
    rows += failure_rows
    rows += [inputs["readerControlLabelClosure"][key] for key in ("intakeAddendum", "intakePins")]
    rows += list(inputs["currentIntake"].values()) + [inputs["appProducer"][key] for key in ("sourcePins","inputs","command","driver")]
    intake = read(inputs["currentIntake"]["intake"])
    addendum = read(inputs["currentIntake"]["pdfRoutesAddendum"])
    rows += list(intake["authorities"].values()) + list(intake["generatedAndManifestRefs"].values())
    rows += [addendum[key] for key in ("routes","qualification","fixtureAsset")]
    overlay = inputs["openOomTestOverlay"]
    rows += [overlay["baseInputs"], overlay["historicalHelperReviewAppInputs"]]
    for source in intake["testKotlinWholeSources"]:
        if source["source"] == overlay["previousWholeTestOwner"]:
            backup = overlay["previousOwnerTestBackup"]
            require(backup == inputs["openOomAdoption"]["testPreimage"]
                    and (backup["bytes"], backup["sha256"]) == (source["source"]["bytes"], source["source"]["sha256"]),
                    "Historical whole owner is not the exact actual CAS backup")
            rows.append(backup)
        else:
            rows.append(source["source"])
        if source.get("historicalSource"):rows.append(source["historicalSource"])
    open_proof = inputs["openOomAdoption"]
    adopted = read(open_proof["result"])
    adopted_terminal = read(open_proof["terminal"])
    adopted_release = read(open_proof["release"])
    source_cut = read(open_proof["snapshot"])
    targets = {row["target"]: row for row in adopted["targets"]}
    require(adopted["status"] == "CANONICAL_SAVE_OPEN_RECOVERY_ADOPTED_SOURCE_ONLY_UNCOMPILED_UNRUN"
            and adopted["closureErrors"] == [] and adopted["protectedBookendsMatched"] and adopted["frozen71Unchanged"]
            and adopted_terminal["status"] == "CLOSED0" and adopted_terminal["exitCode"] == 0
            and adopted_terminal["result"] == adopted_release["result"] == open_proof["result"]
            and adopted_release["released"] and len(targets) == 2
            and targets[open_proof["canonicalOwner"]["path"]]["postimage"] == open_proof["canonicalOwner"]
            and targets[open_proof["canonicalTest"]["path"]]["postimage"] == open_proof["canonicalTest"]
            and targets[open_proof["canonicalOwner"]["path"]]["preimage"] == open_proof["ownerPreimage"]
            and targets[open_proof["canonicalTest"]["path"]]["preimage"] == open_proof["testPreimage"]
            and source_cut["adoption"] == open_proof["result"]
            and source_cut["testKotlinSources"] == inputs["kotlinSources"]
            and source_cut["selection"] == inputs["selection"]["selectedMethods"], "Actual Newton Source cut differs")
    rows += list(open_proof.values())
    for history in inputs["retainedCompleteModules"]:
        historical_result = read(history["result"])
        historical_terminal = read(history["terminal"])
        historical_release = read(history["release"])
        historical_seal = read(history["sourceSeal"])
        files = historical_result["output"]["files"]
        require(historical_result["status"] == history["status"] and historical_result["guardsMatch"]
                and historical_terminal["status"] == "CLOSED0" and historical_terminal["exitCode"] == 0
                and historical_terminal["result"] == historical_release["result"] == history["result"]
                and historical_terminal["release"] == history["release"] and historical_release["released"]
                and len(files) == history["outputFiles"]
                and {str(path) for path in Path(history["classesRoot"]).rglob("*") if path.is_file()}
                    == {row["path"] for row in files.values()}, "Retained prior full module differs")
        rows += [history[key] for key in ("sourceSeal", "result", "terminal", "release")]
        rows += historical_seal["files"] + list(files.values())


    checked = {}
    aliases = dict(preserved_aliases, **inputs["literalClasspathAliases"])
    for row in rows:
        name = row["path"]
        if name not in checked:checked[name] = pin(name,physical_path=aliases.get(name))
        require(same_pin(checked[name],row), "Source/interface/preservation pin drift: " + name)
    java_trees = {}
    for role in ("reusedAppJavaOnly","reusedTestJavaOnly"):
        java_trees[role] = class_tree(inputs[role+"ClassesRoot"],{row["path"]:row for row in inputs[role+"Classes"]})
    inventory = read(inputs["testClassInventory"])
    old_test = []
    for output in inventory["outputs"]:
        wanted = {str(Path(output["path"])/row["relativePath"]):dict(path=str(Path(output["path"])/row["relativePath"]),bytes=row["bytes"],sha256=row["sha256"]) for row in output["files"]}
        old_test.extend(class_tree(output["path"],wanted))
    return dict(files=list(checked.values()),appClasses=app_classes,javaOnly=java_trees,oldTestClasses=old_test)


def output_proof(inputs, bill):
    root = PHASE / "classes"
    rows = {}
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), f"Output alias: {path}")
        if path.is_dir():
            continue
        name = path.relative_to(root).as_posix()
        require(name.endswith(".class") or name == inputs["expectedModule"], f"Unexpected TEST output: {name}")
        if name.endswith(".class"):
            with path.open("rb") as src:
                require(src.read(4) == b"\xca\xfe\xba\xbe", f"Invalid class header: {name}")
        row = pin(path)
        require(row["bytes"] > 0, f"Empty TEST output: {name}")
        rows[name] = row
    physical_owners = {row["selector"].split("#")[0].replace(".", "/") + ".class" for row in inputs["selection"]["declarations"]}
    expected = set(inputs["expectedOwners"]) | physical_owners | {inputs["expectedModule"]}
    require(expected <= rows.keys(), "Selected or unselected whole-owner output/module missing")
    require(not any(str(Path(inputs["reusedTestJavaOnlyClassesRoot"]) / name) in {r["path"] for r in inputs["reusedTestJavaOnlyClasses"]}
                    for name in rows), "Reused Java-only classes were emitted as Kotlin output")
    allocated = root.lstat().st_blocks * 512 + sum(path.lstat().st_blocks * 512 for path in root.rglob("*"))
    require(allocated <= bill["shmComponents"]["classesAndModule"], "TEST output allocation exceeds its full budget")
    return dict(files=rows, count=len(rows), logicalBytes=sum(row["bytes"] for row in rows.values()), allocatedBytes=allocated,
                module=rows[inputs["expectedModule"]], selectedOwners={name: rows[name] for name in inputs["expectedOwners"]},
                physicalOwnerCount=len(physical_owners))


def dispatch(args):
    config_pin, config = pin(HERE / "CONFIG.json", True)
    driver = pin(Path(__file__).resolve())
    command_pin, command = pin(HERE / "COMMAND.json", True)
    require(config_pin["sha256"] == args.config_sha256 and command_pin["sha256"] == args.command_sha256
            and config["scope"] == command["scope"] == SCOPE and command["config"] == config_pin
            and command["driver"] == driver, "Exact Source command/config/driver binding differs")
    acceptance_pin, acceptance = pin(args.acceptance.resolve(strict=True), True)
    finance_pin, finance = pin(args.finance.resolve(strict=True), True)
    require(Path(acceptance_pin["path"]).is_relative_to(B) and Path(finance_pin["path"]).is_relative_to(B),
            "Council and finance evidence must be under the exact control B")
    require(acceptance_pin["sha256"] == args.acceptance_sha256 and acceptance["decision"] == "ACCEPT"
            and acceptance["council"] == "Zeno" and acceptance["scope"] == SCOPE
            and acceptance["command"] == command_pin and acceptance["config"] == config_pin
            and acceptance["driver"] == driver, "Exact Zeno full-module Source ACCEPT required")
    require(finance_pin["sha256"] == args.finance_sha256 and finance["scope"] == SCOPE
            and finance["operator"] == "Turing" and finance["acceptance"] == acceptance_pin
            and finance["command"] == command_pin and finance["budget"] == config["budget"]
            and type(finance["observedAtNs"]) is int and 0 <= time.time_ns() - finance["observedAtNs"] <= 300_000_000_000,
            "Fresh exact Turing full-cost finance required")
    app_binding_pin, app_binding = pin(args.app_binding.resolve(strict=True), True)
    require(Path(app_binding_pin["path"]).is_relative_to(B) and app_binding_pin["sha256"] == args.app_binding_sha256
            and acceptance["fullAppBinding"] == finance["fullAppBinding"] == app_binding_pin,
            "Exact new original APP output binding must join council and finance")
    inputs, bill, argv = prepare(config)
    require(app_binding["sourcePins"] == inputs["appProducer"]["sourcePins"]
            and app_binding["inputs"] == inputs["appProducer"]["inputs"]
            and app_binding["classesRoot"] == inputs["appProducer"]["classesRoot"],
            "Exact new APP Source/output contract differs; historical APP binding is not current")
    require(argv == command["compilerArgv"] and command["cwd"] == str(PHASE)
            and command["environment"] == {"HOME": str(PHASE / "home"), "TMPDIR": str(PHASE / "tmp"),
                                           "LANG": "C.UTF-8", "LC_ALL": "C.UTF-8"}, "Exact JVM argv or environment differs")
    require(not PHASE.exists() and not PHASE.is_symlink(), "Actual namespace is already used")
    admission = (config_pin, driver, command_pin, acceptance_pin, finance_pin, app_binding_pin)
    errors = []
    child = {}
    result = None
    with os.fdopen(os.open(LOCK, os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as locked:
        lock = locked.fileno()
        lock_guard(lock, config["lockIdentity"])
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        lock_guard(lock, config["lockIdentity"])
        finance_snapshot(bill, finance)
        before = bookend(config, inputs, app_binding_pin)
        for row in admission:
            require_pin(row)
        finance_actual = finance_snapshot(bill, finance)
        PHASE.mkdir(mode=0o700)
        try:
            for name in ("classes", "tmp", "home"):
                (PHASE / name).mkdir(mode=0o700)
            emit("START.json", dict(scope=SCOPE, pid=os.getpid(), command=command_pin, acceptance=acceptance_pin,
                                    finance=finance_pin, actualFinance=finance_actual, protectedInputs=before))
            wait_for_compiler(argv, command["environment"], lock, child)
            require(child["exitCode"] == 0, f"Full TEST Kotlin module compile exited {child['exitCode']}")
        except BaseException as error:
            errors.append(repr(error))
        try:
            require(bookend(config, inputs, app_binding_pin) == before, "Canonical/interface/protected/preserved bookends drifted")
            for row in admission:
                require_pin(row)
            lock_guard(lock, config["lockIdentity"])
            output = output_proof(inputs, bill) if not errors else None
            result = emit("RESULT.json", dict(scope=SCOPE, actualCompiler=child, errors=errors,
                status="FULL_TEST_MODULE_COMPILED" if not errors else "COMPILE_FAILED", output=output,
                sourceManifest=config["inputs"], fullAppBinding=app_binding_pin, qualifiedUiJar=inputs["newUiJar"], kotlinSourceCount=66, sourceFileCount=69, generatedJavaContributors=1,
                k2ContributorCount=70, selectedCount=138, selectedAPP=132, selectedUI=6, physicalTestDeclarations=387,
                unselectedDeclarations=249, reusedJavaOnlyClasses=inputs["reusedTestJavaOnlyClasses"],
                classpath=inputs["orderedCompileClasspath"], friends=inputs["orderedFriends"], plugins=[],
                guardsMatch=True, testsExecuted=False, apkProduced=False, runtimeQualified=False,
                normalGradleTestProducer=False, normalTestConsumer=False, actualJavaProducer=False, current71Qualified=False,
                jvmProcessCap=dict(heapBytes=1024 * 1024**2, metaspaceBytes=512 * 1024**2,
                                   fullRssBudgetBytes=bill["fullCompileRssBytesRequired"], retryAllowed=False),
                executionKind="DIRECT_K2JVMCOMPILER_FULL_TEST_MODULE"))
        except BaseException as error:
            errors.append(repr(error))
        fcntl.flock(lock, fcntl.LOCK_UN)
    # LOCK_UN and the enclosing descriptor close have returned before receipt emission.
    # Both receipts are best-effort SHM writes. ENOSPC can prevent both attempts from
    # yielding verified pins, and a partial file is never overwritten or retried.
    release = None
    terminal_pin = None
    release_emit_error = None
    lock_fd_closed = locked.closed
    try:
        release = emit("LOCK-RELEASED.json", dict(released=True, fdClosed=lock_fd_closed,
                                                result=result, pid=os.getpid()))
    except BaseException as error:
        release_emit_error = repr(error)
        errors.append("LOCK-RELEASED.json emission failed: " + release_emit_error)
    finally:
        terminal = dict(status="CLOSED0" if result and not errors else "CLOSED1",
                        exitCode=0 if result and not errors else 1, compilerExitCode=child.get("exitCode"),
                        pid=os.getpid(), compilerPid=child.get("pid"), result=result, release=release,
                        lockReleased=True, lockFdClosed=lock_fd_closed,
                        releaseEmissionSucceeded=release is not None, releaseEmitError=release_emit_error,
                        terminalEmitError=None, errors=errors.copy())
        try:
            terminal_pin = emit("TERMINAL.json", terminal)
        except BaseException as error:
            terminal_emit_error = repr(error)
            errors.append("TERMINAL.json emission failed: " + terminal_emit_error)
            terminal.update(status="CLOSED1", exitCode=1, terminalEmitError=terminal_emit_error,
                            errors=errors.copy())
    try:
        print(json.dumps(dict(terminal=terminal_pin, terminalEmissionSucceeded=terminal_pin is not None,
                              **terminal)), flush=True)
    except BaseException:
        return 1
    return terminal["exitCode"]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("config-sha256", "command-sha256", "acceptance-sha256", "finance-sha256", "app-binding-sha256"):
        parser.add_argument("--" + key, required=True)
    parser.add_argument("--acceptance", required=True, type=Path)
    parser.add_argument("--finance", required=True, type=Path)
    parser.add_argument("--app-binding", required=True, type=Path)
    raise SystemExit(dispatch(parser.parse_args()))
