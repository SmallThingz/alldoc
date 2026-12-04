#!/usr/bin/env python3
"""Compile the complete 126-selector TEST owner/helper source union against a closed fresh APP module."""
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
EXPECTED_HERE = B / "full-current-test-compile-source-20261204/successor-03-required47-pdf-source-20261204"
PHASE = HERE / "full-test-actual-03"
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



def preserved_operation(row):
    closure = read(row["closure"])
    result = read(row["result"])
    terminal = read(row["terminal"])
    release = read(row["release"])
    require(closure["result"] == terminal["result"] == release["result"] == row["result"]
            and closure["release"] == terminal["release"] == row["release"]
            and closure["terminal"] == row["terminal"] and closure["sourcePins"] == row["sourcePins"]
            and closure["actualToolExitCode"] == closure["compilerExitCode"] == terminal["exitCode"] == terminal["compilerExitCode"] == 0
            and closure["released"] is True and release["released"] is True
            and closure["guardsMatch"] is True and result["guardsMatch"] is True
            and terminal["status"] == "CLOSED0" and result["actualCompiler"]["exitCode"] == 0,
            "Completed diagnostic operation closure differs")
    seal = read(row["sourcePins"])
    if row["name"] == "PROD4":
        packet_files = seal["authored"] + seal["coordinatorOwnedInputs"]
    else:
        require(row["name"] == "TEST", "Unexpected prior operation role")
        packet_files = seal["files"]
    require(packet_files == row["sourcePacketFiles"], "Completed operation source packet differs")
    rows = [row[key] for key in ("closure", "result", "terminal", "release", "sourcePins")] + packet_files
    require(result["output"] and len(result["output"]) == closure["outputFiles"] == row["outputFileCount"],
            "Prior output inventory differs")
    root = Path(row["result"]["path"]).parent / "classes"
    expected = {entry["path"] for entry in result["output"].values()}
    actual = set()
    for path in root.rglob("*"):
        require(not path.is_symlink(), f"Completed operation output alias: {path}")
        if path.is_file():
            actual.add(str(path))
    require(actual == expected, "Completed operation output membership differs")
    return rows + list(result["output"].values())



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


def full_app_proof(inputs):
    proof = inputs["fullApp"]
    closure = read(proof["closure"])
    result = read(proof["result"])
    terminal = read(proof["terminal"])
    release = read(proof["release"])
    seal = read(proof["sourcePins"])
    app = read(proof["inputs"])
    council = read(proof["acceptance"])
    finance = read(proof["finance"])
    require(closure["status"] == "ORIGINAL_FULL_CANONICAL_APP_MODULE_COMPILE_CLOSED0"
            and closure["actualToolExitCode"] == closure["compilerExitCode"] == 0
            and closure["released"] is True and closure["guardsMatch"] is True
            and closure["noHistoricalAppKotlinOrDiagnosticFallback"] is True
            and closure["result"] == terminal["result"] == release["result"] == proof["result"]
            and closure["terminal"] == proof["terminal"] and closure["release"] == terminal["release"] == proof["release"]
            and closure["sourcePins"] == proof["sourcePins"] and closure["sourceInputs"] == proof["inputs"]
            and closure["acceptance"] == proof["acceptance"] and closure["finance"] == proof["finance"]
            and terminal["status"] == "CLOSED0" and terminal["exitCode"] == terminal["compilerExitCode"] == 0
            and release["released"] is True and result["status"] == "FULL_MODULE_COMPILED"
            and result["guardsMatch"] is True and result["sourceCount"] == 246
            and result["actualCompiler"]["exitCode"] == 0, "Full APP closure graph differs")
    files = result["output"]["files"]
    require(len(files) == closure["outputFiles"] == proof["outputFiles"] == 2011
            and files["META-INF/app.kotlin_module"] == result["output"]["module"] == proof["module"] == closure["module"]
            and all(row["path"] == str(Path(proof["classesRoot"]) / leaf) for leaf, row in files.items()),
            "Complete fresh APP module identity differs")
    command = next(row for row in seal["files"] if Path(row["path"]).name == "COMMAND.json")
    driver = next(row for row in seal["files"] if Path(row["path"]).name == "run-full-app.py")
    config = next(row for row in seal["files"] if Path(row["path"]).name == "CONFIG.json")
    require(council["decision"] == "ACCEPT" and council["command"] == finance["command"] == command
            and council["driver"] == driver and council["config"] == config
            and finance["operator"] == "Turing" and finance["acceptance"] == proof["acceptance"],
            "Full APP Source/council/finance bindings differ")
    require(app["javaOnlyClassesRoot"] == inputs["reusedAppJavaOnlyClassesRoot"]
            and app["javaOnlyClasses"] == inputs["reusedAppJavaOnlyClasses"]
            and app["runtimeR"] == inputs["appRuntimeR"]
            and app["uiCompileJar"]["path"] == inputs["orderedFriends"][1],
            "Full APP Java/R/UI companion interfaces differ")
    rows = [proof[key] for key in ("closure", "sourcePins", "inputs", "result", "terminal", "release", "acceptance", "finance")]
    rows += seal["files"] + app["canonicalKotlinSources"] + app["nativePreservation"]
    rows += [row[role] for row in app["generatedInterfaceInputs"] for role in ("canonical", "qualified")]
    for old in app["preservedOperations"]:
        rows += preserved_operation(old)
    old_outputs = read(app["historicalOutputSizing"]["audit"])
    rows += [app["historicalOutputSizing"]["audit"]]
    old_files = {str(Path(old_outputs["path"]) / row["relativePath"]): dict(
        path=str(Path(old_outputs["path"]) / row["relativePath"]), bytes=row["bytes"], sha256=row["sha256"])
        for row in old_outputs["files"]}
    return rows, class_tree(proof["classesRoot"], {row["path"]: row for row in files.values()}), class_tree(old_outputs["path"], old_files)


def prepare(config):
    inputs = read(config["inputs"])
    bill = read(config["budget"])
    audit = read(inputs["testCompilerAudit"])
    java = read(inputs["testJavaInputAudit"])
    java_out = read(inputs["testJavaOutputAudit"])
    focused = read(inputs["focusedSourceAudit"])
    compiler = read(inputs["compilerIdentityEntryAudit"])
    allocation = read(inputs["controllingAllocation"])
    require(HERE == EXPECTED_HERE and HERE.resolve(strict=True) == HERE and config["scope"] == inputs["scope"] == bill["scope"] == SCOPE
            and config["actualPhase"] == str(PHASE) and bill["inputs"] == config["inputs"]
            and allocation["sourceWriteSet"] == str(HERE.parent) and allocation["soleExecutor"] == "Turing",
            "Exact Source/phase/allocation association differs")
    sources = inputs["kotlinSources"]
    require(len(sources) == len({row["path"] for row in sources}) == 60
            and all(row["path"].endswith(".kt") for row in sources)
            and sum(row["bytes"] for row in sources) == inputs["kotlinSourceBytes"] == 2110552,
            "Complete TEST Kotlin contributor identity differs")
    selection = inputs["selection"]
    selected = [method for group in selection["groups"] for method in group["selectors"]]
    require([(group["name"], len(group["selectors"])) for group in selection["groups"]]
                == [("current71", 71), ("FORMAT14", 14), ("canonicalDelta7", 7), ("FORMAT34", 34)]
            and selected == selection["selectedMethods"] and len(selected) == len(set(selected)) == selection["selectedCount"] == 126
            and sum(method.startswith("app.smallthingz.alldoc.") for method in selected) == selection["selectedAppCount"] == 121
            and selection["selectedUiCount"] == 5, "Explicit case union differs")
    for group in selection["groups"]:
        require(read(group["manifest"])["selectors"][group.get("selectorOffset", 0):] == group["selectors"], "Historical selector lineage differs")
    declared = selection["declarations"]
    require(len(declared) == selection["physicalDeclarationCount"] == 362
            and len({row["selector"] for row in declared}) == 362
            and set(selected) <= {row["selector"] for row in declared}
            and selection["unselectedDeclarations"] == [row for row in declared if row["selector"] not in selected]
            and len(selection["unselectedDeclarations"]) == 236 and selection["unknownDeclarations"] == []
            and selection["duplicateTopLevelSymbols"] == []
            and all(row["source"] in sources for row in declared), "Declarations, unselected cases or unknowns differ")
    helper = inputs["additionalHelperClosure"]
    require(len(helper["additions"]) == 5 and sum(row["source"]["bytes"] for row in helper["additions"]) == 54403
            and all(row["source"] in sources for row in helper["additions"])
            and helper["delta"] == dict(sourceFiles=8, kotlinFiles=8, sourceBytes=65262,
                                        physicalTestDeclarations=48, unselected=14, selected=34)
            and helper["resulting"] == dict(sourceFiles=63, kotlinFiles=60, javaFiles=3, sourceBytes=2125852,
                physicalTestDeclarations=362, unselected=236, selected=126, selectedAPP=121, selectedUI=5)
            and helper["generatedJava"]["k2Contributors"] == 64, "Additional real helper closure differs")
    for row in helper["additions"]:
        for edge in row["directCalls"]:
            lines = Path(edge["source"]["path"]).read_text().splitlines()
            require(edge["source"] in sources and all(edge["symbol"] in lines[line - 1] for line in edge["lines"]),
                    "Concrete additional helper call edge differs")
    original = audit["allContributorCli"]
    old_cp = audit["parsedCompilerClasspath"]
    require(len(old_cp) == 58 and original[:13] == [
                "-Xallow-no-source-files", "-classpath", os.pathsep.join(old_cp), "-d", original[4],
                "-Xfriend-paths=" + ",".join(audit["literalFriends"]), "-jvm-target", "17", "-module-name", "app",
                "-no-reflect", "-no-stdlib", "-Xuse-inline-scopes-numbers"]
            and audit["literalFriends"] == audit["parsedFriends"]
            and original[13:] == focused["kotlinJavaSources"] + focused["kotlinSources"],
            "Recorded normal TEST switches or contributor order differs")
    libraries = inputs["recordedTestLibraries"]
    simple = lambda row: {key: row[key] for key in ("path", "bytes", "sha256")}
    require(len(java["orderedClasspath"]) == 59 and len(libraries) == 58
            and libraries == [simple(row) for row in java["orderedClasspath"][:58]]
            and old_cp == [row["path"] for row in libraries]
            and old_cp == [row["path"] for row in audit["orderedTaskLibraries"]]
            and all(row["exists"] and not row["directory"] for row in java["orderedClasspath"][:58])
            and java["orderedClasspath"][-1]["path"] == original[4] and java["orderedClasspath"][-1]["directory"],
            "Recorded TEST dependency authority differs")
    aliases = {row["path"]: row["physicalPath"] for row in java["orderedClasspath"][:58] if row["path"] != row["physicalPath"]}
    require(aliases == inputs["literalClasspathAliases"] and len(aliases) == 32
            and all(observed["physical"] == row["physicalPath"]
                for observed, row in zip(audit["orderedTaskLibraries"], java["orderedClasspath"][:58], strict=True)),
            "Literal/physical TEST dependency associations differ")
    app_root = inputs["fullApp"]["classesRoot"]
    old_app = inputs["oldAppClasspathRole"]
    require(audit["literalFriends"] == [old_app, inputs["orderedFriends"][1]] and old_cp.count(old_app) == 1
            and inputs["orderedFriends"] == [app_root, inputs["orderedFriends"][1]]
            and inputs["orderedFriends"][1] in old_cp, "New APP then qualified UI friend order differs")
    cp = [app_root] + [path for path in old_cp if path != old_app] + [
        inputs["reusedAppJavaOnlyClassesRoot"], inputs["appRuntimeR"]["path"], inputs["reusedTestJavaOnlyClassesRoot"]]
    require(cp == inputs["orderedCompileClasspath"] and len(cp) == len(set(cp)) == 61
            and old_app not in cp and original[4] not in cp
            and not any("/diagnostic-actual-" in path or "/test-diagnostic-actual-" in path for path in cp),
            "Fresh APP-first classpath transformation differs")
    test_root = inputs["reusedTestJavaOnlyClassesRoot"]
    require(java_out["path"] == java_out["physicalPath"] == java["destination"] == test_root
            and java_out["exists"] and java_out["directory"]
            and inputs["reusedTestJavaOnlyClasses"] == [dict(path=str(Path(test_root) / row["relativePath"]),
                bytes=row["bytes"], sha256=row["sha256"]) for row in java_out["files"]]
            and len(java_out["files"]) == 8
            and inputs["reusedTestJavaSources"] == [simple(row) for row in java["sources"]]
            and len(java["sources"]) == 4 and [row["path"] for row in java["sources"]] == focused["kotlinJavaSources"],
            "Qualified TEST Java-only output/source provenance differs")
    profile = read(inputs["testJavaProfile"])
    require(profile["file"] == inputs["reusedTestJavaSources"][0] == focused["generatedTestBuildConfig"]
            and profile["debug"] is True and profile["readerTiming"] is True
            and inputs["testOwnR"] == libraries[2], "Generated TEST Java/R profile differs")
    bootstrap = inputs["orderedCompilerBootstrapClasspath"]
    require(len(bootstrap) == 14 and compiler["defaultCompilerClasspath"] == bootstrap
            and compiler["canonicalVersion"] == inputs["compilerVersion"] == "2.4.21"
            and inputs["compilerMainClass"] == "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"
            and inputs["compilerPlugins"] == [] and inputs["normalModuleName"] == "app",
            "Normal K2 version/module/plugin identity differs")
    require(bill["oneJvmOnly"] is True and bill["phaseJvmCount"] == 1 and bill["actualJavaProducer"] is False
            and bill["rssComponents"]["maxCompilerHeap"] == 1024 * 1024**2
            and bill["rssComponents"]["maxCompilerMetaspace"] == 512 * 1024**2
            and sum(bill["rssComponents"].values()) == bill["fullCompileRssBytesRequired"] == 2240 * 1024**2
            and sum(bill["shmComponents"].values()) == 64 * 1024**2
            and bill["additionalBytesRequired"] == {"/workspace/alldoc": 131072, "/dev/shm": 64 * 1024**2}
            and bill["independentlyRetainedFreeBytes"] == {"/workspace/alldoc": 31719424, "/dev/shm": 16777216}
            and bill["rootGeneratedOutputGrowthBytes"] == bill["sourceCopiesBytes"] == bill["existingOutputsCapacityCreditBytes"] == 0
            and bill["additionalMemoryBytesRequired"] == bill["fullCompileRssBytesRequired"] + sum(bill["additionalBytesRequired"].values()) == 2416050176,
            "One-JVM full TEST two-filesystem budget differs")
    argv = [inputs["javaExecutable"]["path"], "-Xmx1024m", "-XX:MaxMetaspaceSize=512m", "-XX:-UsePerfData",
            "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={PHASE / 'tmp'}", f"-Duser.home={PHASE / 'home'}",
            f"-XX:ErrorFile={PHASE}/hs_err_pid%p.log", "-cp", os.pathsep.join(row["path"] for row in bootstrap),
            inputs["compilerMainClass"], "-Xallow-no-source-files", "-classpath", os.pathsep.join(cp),
            "-d", str(PHASE / "classes"), "-Xfriend-paths=" + ",".join(inputs["orderedFriends"]),
            "-jvm-target", "17", "-module-name", "app", "-no-reflect", "-no-stdlib", "-Xuse-inline-scopes-numbers",
            *(row["path"] for row in inputs["reusedTestJavaSources"]), *(row["path"] for row in sources)]
    required_format_queue(inputs)
    return inputs, bill, argv


def failed_predecessor(inputs):
    proof = inputs["failedPredecessor"]
    closure = read(proof["closure"])
    receipts = closure["receipts"]
    result = read(receipts["RESULT.json"])
    terminal = read(receipts["TERMINAL.json"])
    release = read(receipts["LOCK-RELEASED.json"])
    old_seal = read(closure["sourcePins"])
    require(proof["root"] == str(HERE.parent) and proof["phaseRoot"] == str(HERE.parent / "full-test-actual-01")
            and closure["status"] == proof["expectedStatus"] == "ORIGINAL_FULL_TEST_R2_CLOSED1"
            and closure["actualToolExit"] == closure["compilerExitCode"] == proof["expectedCompilerExitCode"] == 1
            and closure["diagnosticErrorCount"] == proof["expectedDiagnosticErrorCount"] == 2
            and closure["partialClassOutputCount"] == proof["expectedClassOutputCount"] == 0
            and closure["partialClassOutputFiles"] == [] and closure["wholeFailedAttemptKEEP"] is True
            and closure["guardsMatch"] is True and closure["sourceBookendsMatch"] is True,
            "Original failed operation status or diagnostic identity differs")
    require(closure["released"] is True and closure["lockFdClosed"] is True
            and result["status"] == "COMPILE_FAILED" and result["output"] is None
            and result["actualCompiler"]["exitCode"] == 1 and result["guardsMatch"] is True
            and terminal["status"] == "CLOSED1" and terminal["exitCode"] == terminal["compilerExitCode"] == 1
            and terminal["result"] == release["result"] == receipts["RESULT.json"]
            and terminal["release"] == receipts["LOCK-RELEASED.json"]
            and terminal["lockReleased"] is True and terminal["lockFdClosed"] is True
            and release["released"] is True and release["fdClosed"] is True
            and closure["compilerPid"] == result["actualCompiler"]["pid"] == terminal["compilerPid"]
            and closure["driverPid"] == terminal["pid"],
            "Original failure result/release/terminal graph differs")
    require(closure["council"] == proof["council"] and closure["finance"] == proof["finance"]
            and closure["originalToolResult"] == proof["toolResult"]
            and closure["sourcePins"] in proof["sourceFiles"]
            and closure["driver"] in proof["sourceFiles"]
            and all(row in proof["sourceFiles"] for row in old_seal["files"])
            and len(proof["sourceFiles"]) == 8, "Original failure Source/council/finance association differs")
    actual_inventory = []
    root = Path(proof["phaseRoot"])
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), f"Failed phase alias: {path}")
        actual_inventory.append(dict(relativePath=path.relative_to(root).as_posix(),
            kind="directory" if path.is_dir() else "file", pin=None if path.is_dir() else pin(path)))
    require(actual_inventory == proof["phaseInventory"]
            and {row["pin"]["path"] for row in actual_inventory if row["kind"] == "file"}
                == {row["path"] for row in receipts.values()}
            and not any((root / "classes").rglob("*")), "Preserved entire failed phase differs")
    rows = [proof[key] for key in ("closure", "council", "finance", "toolResult")] + proof["sourceFiles"]
    rows += list(receipts.values())
    return rows


def required_format_queue(inputs):
    queue = inputs["requiredFormat47Queue"]
    bundle = read(queue["pins"])
    selection = read(queue["selection"])
    cases = read(queue["caseQueue"])
    predecessor = inputs["sourceOnlyPredecessor"]
    old_seal = read(predecessor["sourcePins"])
    history = read(predecessor["historyCouncil"])
    expected_root = HERE.parent / "successor-02-pdf-source-memoization-20261204"
    require(predecessor["root"] == str(expected_root)
            and predecessor["phaseMustBeAbsent"] == str(expected_root / "full-test-actual-02")
            and not os.path.lexists(predecessor["phaseMustBeAbsent"])
            and len(predecessor["sourceFiles"]) == 8
            and predecessor["sourcePins"] in predecessor["sourceFiles"]
            and all(row in predecessor["sourceFiles"] for row in old_seal["files"]),
            "Withdrawn Source-only predecessor changed or entered")
    require(history["status"] == "HISTORY_ONLY_ENTRY_WITHDRAWN_BY_CONTROLLING_USER"
            and history["executionAuthorized"] is False and history["allowance"] is None
            and history["sourcePins"] == predecessor["sourcePins"], "Predecessor council history role differs")
    require(bundle["files"] == queue["files"] and len(queue["files"]) == 6
            and queue["selection"] in queue["files"] and queue["caseQueue"] in queue["files"]
            and queue["evidenceContracts"] in queue["files"]
            and selection["selectors"] == queue["formatPrefix14"] + queue["additionalSelectors34"]
            and selection["selectors"][:14] == inputs["selection"]["groups"][1]["selectors"]
            and selection["extensions"] == 47 and selection["families"] == 13
            and selection["invocations"] == 48 and selection["selectedOwners"] == 11
            and [row["selector"] for row in cases["orderedCases"]] == selection["selectors"],
            "Required format queue ordering or metadata bindings differ")
    require(len(queue["owners"]) == 3 and all(row in inputs["kotlinSources"] for row in queue["owners"])
            and sum(row["bytes"] for row in queue["owners"]) == 10859
            and len(queue["newOwnerDeclarations"]) == 28
            and {row["selector"] for row in queue["newOwnerDeclarations"]}
                | set(queue["promotedExistingDeclarations"]) == set(queue["additionalSelectors34"])
            and len(queue["promotedExistingDeclarations"]) == 6
            and all(row in inputs["selection"]["declarations"] for row in queue["newOwnerDeclarations"])
            and inputs["selection"]["groups"][-1]["selectors"] == queue["additionalSelectors34"]
            and len(inputs["expectedOwners"]) == 32,
            "New whole-owner declarations or existing-case promotion differs")
    return [queue["pins"]] + queue["files"] + predecessor["sourceFiles"] + [predecessor["historyCouncil"]]


def bookend(config, inputs):
    app_rows, app_classes, old_app_classes = full_app_proof(inputs)
    keys = ("controllingAllocation", "descriptiveClosure", "wordAdoption", "earlierHelperSource", "focusedSourceAudit",
            "testCompilerAudit", "testJavaInputAudit", "testJavaOutputAudit", "testJavaProfile", "testClassInventory",
            "compilerIdentityEntryAudit", "javaExecutable", "appRuntimeR", "testManifest", "testServiceRegistration")
    rows = config["protectedNine"] + config["frozenPins"] + [config["inputs"], config["budget"]]
    rows += [inputs[key] for key in keys] + inputs["kotlinSources"] + inputs["reusedTestJavaSources"]
    rows += inputs["recordedTestLibraries"] + inputs["orderedCompilerBootstrapClasspath"] + inputs["nativePreservation"] + app_rows
    rows += [group["manifest"] for group in inputs["selection"]["groups"]]
    rows += failed_predecessor(inputs)
    rows += required_format_queue(inputs)
    for row in inputs["selection"]["worksheetOracle"], inputs["selection"]["nativePageHelperEquality"]:
        rows.append(row["old"])
    checked = {}
    for row in rows:
        name = row["path"]
        if name not in checked:
            checked[name] = pin(name, physical_path=inputs["literalClasspathAliases"].get(name))
        require(same_pin(checked[name], row), f"Source/interface/preserved input drifted: {name}")
    java_trees = {}
    for role in ("reusedAppJavaOnly", "reusedTestJavaOnly"):
        java_trees[role] = class_tree(inputs[role + "ClassesRoot"], {row["path"]: row for row in inputs[role + "Classes"]})
    inventory = read(inputs["testClassInventory"])
    old_test = []
    for output in inventory["outputs"]:
        wanted = {str(Path(output["path"]) / row["relativePath"]): dict(
            path=str(Path(output["path"]) / row["relativePath"]), bytes=row["bytes"], sha256=row["sha256"])
            for row in output["files"]}
        old_test.extend(class_tree(output["path"], wanted))
    app = read(inputs["fullApp"]["inputs"])
    ui = app["uiModule"]
    with zipfile.ZipFile(ui["archive"]["path"]) as jar:
        blob = jar.read(ui["entry"])
    require(len(blob) == ui["bytes"] and hashlib.sha256(blob).hexdigest() == ui["sha256"], "Qualified UI module changed")
    return dict(files=list(checked.values()), appClasses=app_classes, oldAppClasses=old_app_classes,
                oldTestClasses=old_test, javaOnly=java_trees)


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
    inputs, bill, argv = prepare(config)
    require(argv == command["compilerArgv"] and command["cwd"] == str(PHASE)
            and command["environment"] == {"HOME": str(PHASE / "home"), "TMPDIR": str(PHASE / "tmp"),
                                           "LANG": "C.UTF-8", "LC_ALL": "C.UTF-8"}, "Exact JVM argv or environment differs")
    require(not PHASE.exists() and not PHASE.is_symlink(), "Actual namespace is already used")
    admission = (config_pin, driver, command_pin, acceptance_pin, finance_pin)
    errors = []
    child = {}
    result = None
    with os.fdopen(os.open(LOCK, os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as locked:
        lock = locked.fileno()
        lock_guard(lock, config["lockIdentity"])
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        lock_guard(lock, config["lockIdentity"])
        finance_snapshot(bill, finance)
        before = bookend(config, inputs)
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
            require(bookend(config, inputs) == before, "Canonical/interface/protected/preserved bookends drifted")
            for row in admission:
                require_pin(row)
            lock_guard(lock, config["lockIdentity"])
            output = output_proof(inputs, bill) if not errors else None
            result = emit("RESULT.json", dict(scope=SCOPE, actualCompiler=child, errors=errors,
                status="FULL_TEST_MODULE_COMPILED" if not errors else "COMPILE_FAILED", output=output,
                sourceManifest=config["inputs"], kotlinSourceCount=60, sourceFileCount=63, generatedJavaContributors=1,
                k2ContributorCount=64, selectedCount=126, selectedAPP=121, selectedUI=5, physicalTestDeclarations=362,
                unselectedDeclarations=236, reusedJavaOnlyClasses=inputs["reusedTestJavaOnlyClasses"],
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
    for key in ("config-sha256", "command-sha256", "acceptance-sha256", "finance-sha256"):
        parser.add_argument("--" + key, required=True)
    parser.add_argument("--acceptance", required=True, type=Path)
    parser.add_argument("--finance", required=True, type=Path)
    raise SystemExit(dispatch(parser.parse_args()))
