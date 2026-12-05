#!/usr/bin/env python3
"""Compile the complete canonical APP Kotlin module with qualified Java interfaces."""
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
SCOPE = "FULL_MODULE_COMPILE_ONLY_PROVENANCE"
B = Path("/dev/shm/alldoc-control8a-build-c64cc5a")
LOCK = Path("/dev/shm/alldoc-prod-combined-debug-build.lock")
PHASE = HERE / "full-app-actual-01"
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
            require(not signals, "Diagnostic cancelled before launch")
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
        require(not signals, "Diagnostic cancelled by outer driver signal")
    finally:
        for signum, handler in handlers.items():
            signal.signal(signum, handler)



def java_tree(inputs):
    root = Path(inputs["javaOnlyClassesRoot"])
    wanted = {row["path"]: row for row in inputs["javaOnlyClasses"]}
    require(root.resolve(strict=True) == root and root.is_dir(), "Invalid Java-only directory")
    files = {}
    dirs = set()
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), f"Java-only output alias: {path}")
        if path.is_dir():
            dirs.add(path)
        else:
            require(str(path) in wanted, f"Non-Java fallback in Java-only directory: {path}")
            row = pin(path)
            require(same_pin(row, wanted[str(path)]), f"Java-only class differs: {path}")
            files[str(path)] = row
    expected_dirs = {parent for path in wanted for parent in Path(path).parents if parent.is_relative_to(root)}
    require(set(files) == set(wanted) and dirs == expected_dirs - {root}, "Java-only tree membership differs")
    require(len(files) == 1 and next(iter(files)) == str(root / "app/smallthingz/alldoc/BuildConfig.class"),
            "Expected the single qualified BuildConfig class")
    return list(files.values())


def source_membership(inputs):
    actual = set()
    for root in inputs["sourceRoots"]:
        directory = Path(root)
        require(directory.resolve(strict=True) == directory, "Canonical source root is aliased")
        for path in directory.rglob("*"):
            require(not path.is_symlink(), f"Canonical source alias: {path}")
            if path.is_file() and path.suffix in (".kt", ".java"):
                actual.add(str(path))
    require(actual == {row["path"] for row in inputs["canonicalKotlinSources"]} and len(actual) == 246,
            "Complete canonical Kotlin/Java source membership differs")


def generation_membership(inputs):
    root = Path(inputs["canonicalRoot"])
    expected = {row["canonical"]["path"] for row in inputs["generatedInterfaceInputs"]
                if row["relativePath"].startswith(("app/src/main/res/", "app/src/debug/res/"))}
    actual = set()
    for subdir in ("app/src/main/res", "app/src/debug/res"):
        directory = root / subdir
        if not directory.exists():
            continue
        require(directory.resolve(strict=True) == directory, "Canonical resource root is aliased")
        for path in directory.rglob("*"):
            require(not path.is_symlink(), f"Resource alias: {path}")
            if path.is_file():
                actual.add(str(path))
    require(actual == expected and len(expected) == 61, "Canonical resource membership differs")


def prepare(config):
    inputs = read(config["inputs"])
    bill = read(config["budget"])
    app = read(inputs["appCompilerInputAudit"])
    java = read(inputs["appJavaInputAudit"])
    java_out = read(inputs["appJavaOutputAudit"])
    data = read(inputs["appClassDataAudit"])
    compiler = read(inputs["compilerIdentityEntryAudit"])
    context = read(inputs["qualifiedDependencyContext"])
    terminal = read(inputs["qualifiedDependencyTerminal"])
    release = read(inputs["qualifiedDependencyRelease"])
    require(inputs["scope"] == bill["scope"] == SCOPE and bill["inputs"] == config["inputs"]
            and config["actualPhase"] == str(PHASE) and HERE == B / "source-proposals/post-open-oom-full-kotlin-cohort-20261205/app"
            and HERE.resolve(strict=True) == HERE, "Source packet association differs")
    require(terminal["exitCode"] == 0 and release["released"] is True
            and context["rootTerminal"] == inputs["qualifiedDependencyTerminal"]
            and context["rootRelease"] == inputs["qualifiedDependencyRelease"]
            and release["result"] == context["rootResult"], "Historical interface producer is not closed")
    sources = inputs["canonicalKotlinSources"]
    relative = lambda path: path.split("/app/src/", 1)[1]
    require(inputs["canonicalRoot"] == "/workspace/alldoc"
            and inputs["sourceRoots"] == ["/workspace/alldoc/app/src/main/java", "/workspace/alldoc/app/src/debug/java"]
            and len(sources) == 246 and sum(row["bytes"] for row in sources) == inputs["canonicalSourceBytes"] == 4195432
            and [relative(row["path"]) for row in sources] == [relative(row["path"]) for row in app["kotlinSources"]]
            and all(row["path"].startswith(tuple(root + "/" for root in inputs["sourceRoots"])) for row in sources),
            "Canonical all-source identity or contributor ordering differs")
    deltas = [dict(relativePath="app/src/" + relative(old["path"]), qualifiedSha256=old["sha256"],
                   canonicalSha256=current["sha256"]) for old, current in zip(app["kotlinSources"], sources, strict=True)
              if old["sha256"] != current["sha256"]]
    require(deltas == inputs["historicalSourceHashDeltas"] and len(deltas) == 6,
            "Exact six canonical changes from the qualified source recipe differ")
    libraries = inputs["orderedAppLibraries"]
    simple = lambda row: {key: row[key] for key in ("path", "bytes", "sha256")}
    require(inputs["qualifiedOrderedAppLibraries"] == [simple(row) for row in app["orderedTaskLibraries"]]
            and libraries == [inputs["uiCompileJar"] if index == inputs["qualifiedUiReplacement"]["index"] else row
                              for index, row in enumerate(inputs["qualifiedOrderedAppLibraries"])]
            and app["orderedExistingCompilerDependencies"] == app["orderedTaskLibraries"]
            and len(libraries) == len({row["path"] for row in libraries}) == 46
            and all(row["exists"] and not row["directory"] for row in app["orderedTaskLibraries"])
            and inputs["literalClasspathAliases"] == {row["path"]: row["physicalPath"]
                for row in app["orderedTaskLibraries"] if row["path"] != row["physicalPath"]}
            and len(inputs["literalClasspathAliases"]) == 25, "APP dependency order, roles or aliases differ")
    require(app["compilerPluginClasspath"] == inputs["compilerPlugins"] == []
            and app["nullableLegacyFriendPaths"] == app["currentSetupArgumentBean"]["getFriendPaths"]
                == inputs["normalFriends"] == []
            and app["preSourceEffectiveFreeCompilerArgs"] == ["-Xuse-inline-scopes-numbers"]
            and app["currentSetupArgumentList"] == ["-Xallow-no-source-files", "-d", app["destination"],
                "-jvm-target", "17", "-module-name", "app", "-no-reflect", "-no-stdlib", "-Xuse-inline-scopes-numbers"]
            and inputs["normalModuleName"] == "app" and inputs["expectedModule"] == "META-INF/app.kotlin_module",
            "Normal APP switches, module, friends or plugins differ")
    bootstrap = inputs["orderedCompilerBootstrapClasspath"]
    require(len(bootstrap) == 14 and compiler["defaultCompilerClasspath"] == bootstrap
            and compiler["canonicalVersion"] == inputs["compilerVersion"] == "2.4.21"
            and inputs["compilerMainClass"] == "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "Kotlin bootstrap differs")
    require(app["javaSources"] == java["sources"] and len(java["sources"]) == 1
            and inputs["generatedBuildConfigJava"] == simple(java["sources"][0])
            and inputs["generatedBuildConfigJava"] == simple(app["diagnosticBuildConfig"]["file"])
            and java["sourceCompatibility"] == java["targetCompatibility"] == "17"
            and java["compilerArgs"] == ["-XDstringConcat=inline"] and java["bootstrapClasspath"] is None
            and java["orderedClasspath"][:46] == app["orderedTaskLibraries"]
            and len(java["orderedClasspath"]) == 47 and java["orderedClasspath"][-1]["path"] == app["destination"],
            "Qualified generated Java source/producer association differs")
    root = inputs["javaOnlyClassesRoot"]
    java_files = [dict(path=str(Path(root) / row["relativePath"]), bytes=row["bytes"], sha256=row["sha256"])
                  for row in java_out["files"]]
    require(java["destination"] == java_out["path"] == java_out["physicalPath"] == root
            and java_out["directory"] and java_out["exists"] and java_files == inputs["javaOnlyClasses"]
            and data["appJavaOutputs"] == java_out and data["appJavaDestination"] == root
            and data["diagnosticBuildConfig"] == app["diagnosticBuildConfig"]
            and inputs["orderedCompileClasspath"] == [row["path"] for row in libraries] + [root]
            and root not in [row["path"] for row in libraries], "Java-only interface output association differs")
    require(data["actualAppOwnR"] == context["APP"]["actualOwnR"] == inputs["ownR"] == libraries[2]
            and data["actualAppRuntimeR"] == context["APP"]["actualRuntimeR"] == inputs["runtimeR"]
            and inputs["qualifiedUiReplacement"]["qualifiedOldUi"] == context["UI"]["compileJar"]
            and inputs["qualifiedUiReplacement"]["newUi"] == inputs["uiCompileJar"]
            and inputs["uiCompileJar"] in libraries and inputs["uiModule"]["archive"] == inputs["uiCompileJar"],
            "Qualified own/runtime R or UI provenance differs")
    actions = read(inputs["producerActionsAudit"])
    for task in (":app:generateDebugBuildConfig", ":app:processDebugResources", ":app:compileDebugJavaWithJavac"):
        action = actions["tasks"][task]
        require(action["executed"] and action["didWork"] and not action["skipped"] and action["failure"] is None,
                f"Qualified Java/resource producer did not run: {task}")
    evidence = dict(kotlinInputs=inputs["appCompilerInputAudit"], javaInputs=inputs["appJavaInputAudit"],
                    javaOutputs=inputs["appJavaOutputAudit"], producerActions=inputs["producerActionsAudit"])
    require(all(data["compilerEvidence"][key] == value for key, value in evidence.items()),
            "In-graph compiler provenance audit differs")
    binding = read(inputs["historicalGenerationBindings"])
    ordinary = read(inputs["historicalOrdinaryCommand"])
    scoped = read(inputs["scopedGenerationInputs"])
    require(binding["scopedInputs"] == inputs["scopedGenerationInputs"]
            and binding["projectProperties"] == inputs["recordedProjectProperties"]
            and "-PalldocReaderTiming=true" in ordinary["argv"]
            and "-PalldocQualifiedPdfPaperWorkerSha256=" + inputs["recordedProjectProperties"]["alldocQualifiedPdfPaperWorkerSha256"]
                in ordinary["argv"]
            and inputs["recordedProjectProperties"]["alldocQualifiedPdfPaperWorkerSha256"]
                in {row["sha256"] for row in inputs["nativePreservation"]},
            "Recorded BuildConfig property/native lineage differs")
    staged = {row["relativePath"]: row for row in scoped["files"]}
    for row in inputs["generatedInterfaceInputs"]:
        old = staged[row["relativePath"]]
        require(simple(old) == row["qualified"]
                and row["canonical"]["path"] == str(Path(inputs["canonicalRoot"]) / row["relativePath"])
                and (row["qualified"]["bytes"], row["qualified"]["sha256"])
                    == (row["canonical"]["bytes"], row["canonical"]["sha256"]),
                "Canonical generation inputs differ from qualified producer inputs")
    require(len(inputs["generatedInterfaceInputs"]) == 67, "Expected exact configuration and resource generation inputs")
    build_source = Path(inputs["generatedBuildConfigJava"]["path"]).read_text()
    for key, value in inputs["generatedBuildConfigValues"].items():
        literal = 'Boolean.parseBoolean("true")' if key == "DEBUG" else str(value).lower()
        require(f"public static final boolean {key} = {literal};" in build_source,
                f"Qualified BuildConfig value differs: {key}")
    require(bill["oneJvmOnly"] is True and bill["soleActualOperator"] == "Turing"
            and bill["rssComponents"]["maxCompilerHeap"] == 1024 * 1024**2
            and bill["rssComponents"]["maxCompilerMetaspace"] == 512 * 1024**2
            and sum(bill["rssComponents"].values()) == bill["fullCompileRssBytesRequired"] == 2240 * 1024**2
            and sum(bill["shmComponents"].values()) == 96 * 1024**2
            and bill["additionalBytesRequired"] == {"/workspace/alldoc": 131072, "/dev/shm": 96 * 1024**2}
            and bill["independentlyRetainedFreeBytes"] == {"/workspace/alldoc": 31719424, "/dev/shm": 16777216}
            and bill["rootGeneratedOutputGrowthBytes"] == bill["sourceCopiesBytes"] == bill["existingOutputsCapacityCreditBytes"] == 0
            and bill["additionalMemoryBytesRequired"] == bill["fullCompileRssBytesRequired"] + sum(bill["additionalBytesRequired"].values()),
            "Whole full-module one-JVM resource bill differs")
    forbidden = {app["destination"], data["actualAppCompileJar"]["path"]}
    require(not set(inputs["orderedCompileClasspath"]) & forbidden
            and all(not Path(path).is_relative_to(HERE) for path in inputs["orderedCompileClasspath"]),
            "Stale APP Kotlin or new output fallback")
    argv = [inputs["javaExecutable"]["path"], "-Xmx1024m", "-XX:MaxMetaspaceSize=512m", "-XX:-UsePerfData",
            "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={PHASE / 'tmp'}", f"-Duser.home={PHASE / 'home'}",
            f"-XX:ErrorFile={PHASE}/hs_err_pid%p.log", "-cp", os.pathsep.join(row["path"] for row in bootstrap),
            inputs["compilerMainClass"], "-Xallow-no-source-files", "-classpath",
            os.pathsep.join(inputs["orderedCompileClasspath"]), "-d", str(PHASE / "classes"),
            "-jvm-target", "17", "-module-name", "app", "-no-reflect", "-no-stdlib", "-Xuse-inline-scopes-numbers",
            *(row["path"] for row in sources), inputs["generatedBuildConfigJava"]["path"]]
    return inputs, bill, argv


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
            and result["actualUiJar"] == binding["actualUiJar"] == inputs["uiCompileJar"],
            "Original six-file library adoption is not joined/closed")
    require(original["status"] == "ORIGINAL_CHANGED_UI_S4_WHOLE_JAR_CLOSED0"
            and original["originalExecution"]["observedExitCode"] == 0
            and original["sourcePins"] == binding["producerSourcePins"] == proof["producerSourcePins"]
            and original["qualifiedWholeJar"] == whole["jar"] == ui_result["output"]["jar"] == inputs["uiCompileJar"]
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


def bookend(config, inputs):
    source_membership(inputs)
    generation_membership(inputs)
    audit_keys = ("appCompilerInputAudit", "appJavaInputAudit", "appJavaOutputAudit", "appClassDataAudit",
                  "producerActionsAudit", "historicalGenerationBindings", "historicalOrdinaryCommand",
                  "scopedGenerationInputs", "qualifiedDependencyContext", "qualifiedDependencyTerminal",
                  "qualifiedDependencyRelease", "compilerIdentityEntryAudit", "javaExecutable")
    rows = (config["protectedNine"] + config["frozenPins"] + [config["inputs"], config["budget"]]
            + [inputs[key] for key in audit_keys] + inputs["canonicalKotlinSources"]
            + inputs["orderedCompilerBootstrapClasspath"] + inputs["orderedAppLibraries"]
            + [inputs["generatedBuildConfigJava"], inputs["runtimeR"], inputs["historicalOutputSizing"]["audit"]] + inputs["nativePreservation"]
            + [row[role] for row in inputs["generatedInterfaceInputs"] for role in ("canonical", "qualified")])
    require([(row["name"], row["outputFileCount"]) for row in inputs["preservedOperations"]]
            == [("PROD4", 269), ("TEST", 134)], "Exact completed operation roles differ")
    for operation in inputs["preservedOperations"]:
        rows += preserved_operation(operation)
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
            and source_cut["appSources"] == inputs["canonicalKotlinSources"], "Actual Newton Source cut differs")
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

    adopted_rows, preserved_aliases = library_rows(inputs)
    rows += adopted_rows
    aliases = dict(preserved_aliases, **inputs["literalClasspathAliases"])
    checked = {}
    for row in rows:
        named = row["path"]
        if named not in checked:
            checked[named] = pin(named, physical_path=aliases.get(named))
        require(same_pin(checked[named], row), f"Source, generated interface or preserved input differs: {named}")
    for row in inputs["classpathNamespaceInventories"]:
        require(row["archive"] == inputs["orderedAppLibraries"][row["index"]], "Library namespace association differs")
        with zipfile.ZipFile(row["archive"]["path"]) as jar:
            names = jar.namelist()
        app_names = sorted(name for name in names if name.startswith("app/smallthingz/alldoc/") and name.endswith(".class"))
        require("META-INF/app.kotlin_module" not in names and app_names == row["appNamespaceClasses"]
                and (not app_names or row["index"] in (2, 4)), "Historical APP owner collision in dependencies")
        if row["index"] == 2:
            require(len(app_names) == 9 and all(name.startswith("app/smallthingz/alldoc/R") for name in app_names),
                    "Own R namespace differs")
        if row["index"] == 4:
            require(len(app_names) == 44 and all(name.startswith("app/smallthingz/alldoc/api/") for name in app_names),
                    "Qualified API namespace differs")
    require(len(inputs["classpathNamespaceInventories"]) == 46, "Library namespace inventory is incomplete")
    for row in inputs["rArchiveInventories"]:
        require(row["archive"] == inputs["ownR" if row["role"] == "actualAppOwnR" else "runtimeR"], "R archive role differs")
        with zipfile.ZipFile(row["archive"]["path"]) as jar:
            require(sorted(jar.namelist()) == row["entries"], "Qualified R-only archive inventory differs")
    module = inputs["uiModule"]
    with zipfile.ZipFile(module["archive"]["path"]) as jar:
        blob = jar.read(module["entry"])
    require(len(blob) == module["bytes"] and hashlib.sha256(blob).hexdigest() == module["sha256"],
            "Qualified UI Kotlin module differs")
    return dict(files=list(checked.values()), javaOnly=java_tree(inputs))


def output_proof(inputs, bill):
    root = PHASE / "classes"
    rows = {}
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), f"Output alias: {path}")
        if path.is_dir():
            continue
        name = path.relative_to(root).as_posix()
        require(name.endswith(".class") or name == inputs["expectedModule"], f"Unexpected module output: {name}")
        if name.endswith(".class"):
            with path.open("rb") as src:
                require(src.read(4) == b"\xca\xfe\xba\xbe", f"Invalid class header: {name}")
        row = pin(path)
        require(row["bytes"] > 0, f"Empty output: {name}")
        rows[name] = row
    require(set(inputs["expectedOutputOwners"] + [inputs["expectedModule"]]) <= rows.keys(),
            "Expected complete-module owners or app metadata missing")
    require(not set(row["path"] for row in inputs["javaOnlyClasses"]) & {row["path"] for row in rows.values()}
            and "app/smallthingz/alldoc/BuildConfig.class" not in rows, "Java-only interface appeared as Kotlin output")
    allocated = root.lstat().st_blocks * 512 + sum(path.lstat().st_blocks * 512 for path in root.rglob("*"))
    require(allocated <= bill["shmComponents"]["classesAndModule"], "Full output allocation exceeds priced capacity")
    return dict(files=rows, count=len(rows), classFiles=sum(name.endswith(".class") for name in rows),
                logicalBytes=sum(row["bytes"] for row in rows.values()), allocatedBytes=allocated,
                module=rows[inputs["expectedModule"]],
                owners={name: rows[name] for name in inputs["expectedOutputOwners"]})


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
            require(child["exitCode"] == 0, f"Full Kotlin module compile exited {child['exitCode']}")
        except BaseException as error:
            errors.append(repr(error))
        try:
            require(bookend(config, inputs) == before, "Canonical/interface/protected/preserved bookends drifted")
            for row in admission:
                require_pin(row)
            lock_guard(lock, config["lockIdentity"])
            output = output_proof(inputs, bill) if not errors else None
            result = emit("RESULT.json", dict(scope=SCOPE, actualCompiler=child, errors=errors,
                status="FULL_MODULE_COMPILED" if not errors else "COMPILE_FAILED", output=output,
                sourceManifest=config["inputs"], sourceCount=246, qualifiedUiJar=inputs["uiCompileJar"],
                libraryAdoption=inputs["libraryAdoption"]["result"], generatedJava=inputs["generatedBuildConfigJava"],
                javaOnlyClasses=inputs["javaOnlyClasses"], classpath=inputs["orderedCompileClasspath"],
                friends=[], plugins=[], guardsMatch=True, testsExecuted=False, apkProduced=False, runtimeQualified=False,
                normalAppProducer=False, current71Qualified=False,
                jvmProcessCap=dict(heapBytes=1024 * 1024**2, metaspaceBytes=512 * 1024**2,
                                   fullRssBudgetBytes=bill["fullCompileRssBytesRequired"], retryAllowed=False),
                executionKind="DIRECT_K2JVMCOMPILER_FULL_APP_MODULE"))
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
