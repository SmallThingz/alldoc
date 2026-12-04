#!/usr/bin/env python3
"""One Kotlin TEST syntax/linkage diagnostic with a closed production overlay."""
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
SCOPE = "page-decoration-and-word-kotlin-test-source-diagnostic"
B = HERE.parents[2]
MODULE = "alldoc-page-word-test-diagnostic"
LOCK = Path("/dev/shm/alldoc-prod-combined-debug-build.lock")
PHASE = HERE / "test-diagnostic-actual-01"
TARGETS = ("NativePageDecorationTest.kt", "DarkSemanticDetailWindowTest.kt")
EXPECTED_OUTPUTS = tuple(f"app/smallthingz/alldoc/ui/{name[:-3]}.class" for name in TARGETS)
PRODUCTION_MODULE = "META-INF/alldoc-product-delta-diagnostic.kotlin_module"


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


def tree_pins(root, inventory):
    root = Path(root)
    require(root.resolve(strict=True) == root and root.is_dir(), f"Invalid class tree: {root}")
    expected_dirs = {parent.as_posix() for name in inventory for parent in Path(name).parents
                     if parent != Path(".")}
    dirs = set()
    actual = {}
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), f"Class tree alias: {path}")
        leaf = path.relative_to(root).as_posix()
        if path.is_dir():
            dirs.add(leaf)
            continue
        require(leaf in inventory, f"Unexpected class tree member: {path}")
        row = pin(path)
        require(same_pin(row, inventory[leaf]), f"Changed class tree member: {path}")
        actual[leaf] = row
    require(actual.keys() == inventory.keys() and dirs == expected_dirs, f"Class tree membership differs: {root}")
    return actual


def production_inventory(inputs, source_pins):
    proof = inputs["productionDiagnostic"]
    handoff = read(proof["handoff"])
    outside = read(proof["originalClosure"])
    result = read(proof["result"])
    terminal = read(proof["terminal"])
    release = read(proof["release"])
    require(handoff["originalClosure"] == proof["originalClosure"]
            and handoff["actualDriverAndCompilerExitCode"] == 0 and handoff["sharedGuardWindowClosed"] is True
            and handoff["activeOrUncertainOwnedOsJob"] is None
            and outside["status"] == "ORIGINAL_FOUR_SOURCE_DIAGNOSTIC_CLOSED0"
            and outside["actualToolExitCode"] == outside["compilerExitCode"] == 0
            and outside["guardsMatch"] is True and outside["released"] is True
            and outside["noRetryOrParallelAttempt"] is True, "Production operator closure differs")
    for key in ("result", "terminal", "release"):
        require(outside[key] == handoff[key] == proof[key], f"Production closure disagrees on {key}")
    require(terminal["status"] == "CLOSED0" and terminal["exitCode"] == terminal["compilerExitCode"] == 0
            and terminal["result"] == release["result"] == proof["result"]
            and terminal["release"] == proof["release"] and release["released"] is True
            and terminal["pid"] == release["pid"] == outside["actualDriverPid"]
            and terminal["compilerPid"] == outside["actualCompilerPid"]
            and result["status"] == "FOUR_FILE_DIAGNOSTIC_COMPILED" and result["guardsMatch"] is True
            and result["actualCompiler"]["exitCode"] == 0
            and result["actualCompiler"]["pid"] == terminal["compilerPid"], "Production terminal graph differs")
    classes = proof["classesRoot"]
    rows = result["output"]
    require(classes == handoff["newProductionDiagnosticClassesRoot"]
            and outside["outputFiles"] == handoff["allOutputFiles"] == len(rows) == 269
            and outside["outputLogicalBytes"] == handoff["allOutputLogicalBytes"]
            == sum(row["bytes"] for row in rows.values()) == 2380883
            and sum(name.endswith(".class") for name in rows) == 268
            and PRODUCTION_MODULE in rows, "Production overlay membership differs")
    owners = handoff["ownerAndModulePins"]
    require_pin(handoff["sourcePins"])
    require(handoff["sourcePins"] == outside["sourcePins"]
            and handoff["actualFourSources"] == outside["fourActualSourcePins"] == source_pins
            and owners == proof["ownerAndModulePins"] and len(owners) == 5
            and all(rows[name] == row for name, row in owners.items())
            and PRODUCTION_MODULE in owners and proof["totalFiles"] == 269,
            "Production owner, module, or source pins differ")
    return rows


def prepare(config):
    bill = read(config["budget"])
    inputs = read(config["inputs"])
    test = read(inputs["qualifiedTestCompilerArgvAudit"])
    java = read(inputs["qualifiedTestJavaInputAudit"])
    class_audit = read(inputs["qualifiedTestClassInventory"])
    prod = read(inputs["existingProductionDiagnosticInputs"])
    compiler = read(prod["compilerIdentityEntryAudit"])
    selected = inputs["selectedTestSources"]
    support = inputs["helperSources"]
    sources = selected + support
    require(inputs["scope"] == SCOPE and inputs["kotlinModuleName"] == MODULE
            and bill["inputs"] == config["inputs"] and inputs["allTestSources"] == sources
            and tuple(Path(row["path"]).name for row in selected) == TARGETS
            and len(support) == 20 and sum(row["bytes"] for row in sources) == 491150
            and len(sources) == len({Path(row["path"]).name for row in sources})
            and all(row["path"].endswith(".kt") and
                    not row["path"].startswith("/workspace/alldoc/app/src/main/") for row in sources),
            "Exact selected TEST and support Kotlin roles differ")
    bootstrap = inputs["orderedCompilerBootstrapClasspath"]
    require(bootstrap == compiler["defaultCompilerClasspath"] == prod["orderedCompilerBootstrapClasspath"]
            and len(bootstrap) == 14
            and compiler["canonicalVersion"] == prod["compilerVersion"] == inputs["compilerVersion"] == "2.4.21"
            and prod["compilerMainClass"] == inputs["compilerMainClass"] == "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"
            and prod["javaExecutable"] == inputs["javaExecutable"]
            and prod["nativePreservation"] == inputs["nativePreservation"], "Compiler bootstrap identity differs")
    old = test["parsedCompilerClasspath"]
    task = test["orderedTaskLibraries"]
    java_cp = java["orderedClasspath"]
    libraries = inputs["orderedRecordedTestClasspath"]
    require(len(libraries) == len(old) == len(task) == 58
            and len(java_cp) == 59 and len(set(old)) == 58, "Historical TEST classpath shape differs")
    for literal, observed, java_row, library in zip(old, task, java_cp[:-1], libraries, strict=True):
        require(literal == observed["path"] == java_row["path"] == library["path"]
                and observed["exists"] and java_row["exists"] and not java_row["directory"]
                and observed["physical"] == java_row["physicalPath"]
                and same_pin(java_row, library), f"Historical TEST dependency differs: {literal}")
    require({row["path"]: row["physical"] for row in task if row["path"] != row["physical"]}
            == inputs["literalClasspathAliases"] and len(inputs["literalClasspathAliases"]) == 32,
            "Historical TEST aliases differ")
    friends = prod["orderedDiagnosticFriends"]
    historic = [row["path"] for row in friends]
    require(historic == test["literalFriends"] == test["parsedFriends"]
            and all(path in old for path in historic), "Historical APP/UI friend spelling or order differs")
    original = test["allContributorCli"]
    old_output = original[4]
    require(original[:13] == ["-Xallow-no-source-files", "-classpath", os.pathsep.join(old),
                             "-d", old_output, "-Xfriend-paths=" + ",".join(historic),
                             "-jvm-target", "17", "-module-name", "app", "-no-reflect", "-no-stdlib",
                             "-Xuse-inline-scopes-numbers"]
            and java_cp[-1]["path"] == old_output and java_cp[-1]["directory"]
            and all(path.endswith((".kt", ".java")) for path in original[13:]),
            "Original TEST contributors or excluded Kotlin destination differ")
    fixture = inputs["unchangedFixtureJava"]
    java_root = fixture["classesRoot"]
    java_matches = [row["files"] for row in class_audit["outputs"] if row["path"] == java_root]
    require(java["destination"] == java_root and java_matches == [fixture["files"]]
            and len(fixture["files"]) == 8 and all(row["relativePath"].endswith(".class") for row in fixture["files"]),
            "Qualified TEST Java output role differs")
    java_inventory = {row["relativePath"]: row for row in fixture["files"]}
    overlay = inputs["productionDiagnostic"]["classesRoot"]
    require(len({overlay, java_root, old_output, str(PHASE / "classes")}) == 4
            and not set((overlay, java_root, old_output, str(PHASE / "classes"))) & set(old)
            and inputs["diagnosticClasspath"] == [overlay, *old, java_root]
            and inputs["diagnosticFriends"] == [overlay, *historic]
            and inputs["historicalJarFriendModules"] == prod["friendModules"],
            "Unexpected TEST classpath/friend substitution")
    require(bill["scope"] == SCOPE and bill["rssComponents"]["maxCompilerHeap"] == 896 * 1024**2
            and bill["rssComponents"]["maxCompilerMetaspace"] == 384 * 1024**2
            and sum(bill["rssComponents"].values()) == bill["fullCompileRssBytesRequired"] == 1920 * 1024**2
            and bill["rootGeneratedOutputGrowthBytes"] == 0
            and bill["additionalBytesRequired"] == {"/workspace/alldoc": 131072, "/dev/shm": 40 * 1024**2}
            and bill["rootFreeReserveBytes"] == 131072
            and sum(bill["shmComponents"].values()) == 40 * 1024**2
            and bill["oneJvmOnly"] is True and bill["soleActualOperator"] == "Turing"
            and bill["additionalMemoryBytesRequired"] == bill["fullCompileRssBytesRequired"]
                + sum(bill["additionalBytesRequired"].values()), "Whole one-JVM filesystem/RSS bill differs")
    argv = [prod["javaExecutable"]["path"], "-Xmx896m", "-XX:MaxMetaspaceSize=384m", "-XX:-UsePerfData",
            "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={PHASE / 'tmp'}", f"-Duser.home={PHASE / 'home'}",
            f"-XX:ErrorFile={PHASE}/hs_err_pid%p.log", "-cp", os.pathsep.join(r["path"] for r in bootstrap),
            prod["compilerMainClass"], "-Xallow-no-source-files", "-classpath",
            os.pathsep.join(inputs["diagnosticClasspath"]), "-d", str(PHASE / "classes"),
            "-Xfriend-paths=" + ",".join(inputs["diagnosticFriends"]), "-jvm-target", "17", "-module-name", MODULE,
            "-no-reflect", "-no-stdlib", "-Xuse-inline-scopes-numbers", *(row["path"] for row in sources)]
    return inputs, prod, java_inventory, bill, argv


def bookend(config, inputs, prod, java_inventory):
    checked = {}
    proof = inputs["productionDiagnostic"]
    audit_keys = ("qualifiedDependencyContext", "qualifiedDependencyTerminal", "qualifiedDependencyRelease",
                  "compilerIdentityEntryAudit", "javaExecutable")
    lineage_keys = ("descriptiveIntake", "descriptiveTestLineage", "actualWordAdoptionAddendum",
                    "existingProductionDiagnosticInputs", "qualifiedTestCompilerArgvAudit",
                    "qualifiedTestJavaInputAudit", "qualifiedTestClassInventory")
    rows = (config["protectedNine"] + config["frozenPins"] + inputs["allTestSources"]
            + [config["inputs"], config["budget"]]
            + [inputs[key] for key in lineage_keys]
            + [proof[key] for key in ("handoff", "originalClosure", "result", "terminal", "release")]
            + [prod[key] for key in audit_keys] + prod["productionSources"] + inputs["nativePreservation"]
            + inputs["orderedCompilerBootstrapClasspath"] + prod["orderedDiagnosticFriends"]
            + inputs["orderedRecordedTestClasspath"] + inputs["unchangedFixtureJava"]["sources"])
    aliases = inputs["literalClasspathAliases"]
    for row in rows:
        named = row["path"]
        if named not in checked:
            checked[named] = pin(named, physical_path=aliases.get(named))
        require(same_pin(checked[named], row), f"Source or frozen input drifted: {named}")
    for row, friend in zip(inputs["historicalJarFriendModules"], prod["orderedDiagnosticFriends"], strict=True):
        require(row["archive"] == friend, "Friend module archive differs")
        with zipfile.ZipFile(friend["path"]) as jar:
            blob = jar.read(row["entry"])
        require(len(blob) == row["bytes"] and hashlib.sha256(blob).hexdigest() == row["sha256"],
                "Friend Kotlin module bytes differ")
    return dict(files=list(checked.values()), productionOverlay=tree_pins(proof["classesRoot"], production_inventory(inputs, prod["productionSources"])),
                existingTestJava=tree_pins(inputs["unchangedFixtureJava"]["classesRoot"], java_inventory))


def finance_snapshot(bill, finance):
    require(0 <= time.time_ns() - finance["observedAtNs"] <= 300_000_000_000, "Turing finance expired")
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


def output_proof(module):
    root = PHASE / "classes"
    rows = {}
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), f"Unexpected output alias: {path}")
        if not path.is_file():
            continue
        name = path.relative_to(root).as_posix()
        require(name.endswith(".class") or name == f"META-INF/{module}.kotlin_module", f"Unexpected output: {name}")
        if name.endswith(".class"):
            with path.open("rb") as src:
                require(src.read(4) == b"\xca\xfe\xba\xbe", f"Invalid class header: {name}")
        row = pin(path)
        require(row["bytes"] > 0, f"Empty output: {name}")
        rows[name] = row
    require(set((*EXPECTED_OUTPUTS, f"META-INF/{module}.kotlin_module")) <= rows.keys(),
            "One or more expected diagnostic class owners/module missing")
    allocated = root.stat().st_blocks * 512 + sum(path.lstat().st_blocks * 512 for path in root.rglob("*"))
    require(allocated <= 10 * 1024**2, "Diagnostic class output exceeds its allocation")
    return rows


def dispatch(args):
    config_pin, config = pin(HERE / "TEST-DIAGNOSTIC-CONFIG.json", True)
    require(config_pin["sha256"] == args.config_sha256 and config["scope"] == SCOPE,
            "Exact diagnostic config digest differs")
    driver = pin(Path(__file__).resolve())
    command_pin, command = pin(HERE / "TEST-DIAGNOSTIC-COMMAND.json", True)
    require(command_pin["sha256"] == args.command_sha256 and command["config"] == config_pin
            and command["driver"] == driver and command["scope"] == SCOPE
            and command["environment"] == {"HOME": str(PHASE / "home"), "TMPDIR": str(PHASE / "tmp"),
                                           "LANG": "C.UTF-8", "LC_ALL": "C.UTF-8"},
            "Exact command/driver association differs")
    acceptance_pin, acceptance = pin(args.acceptance.resolve(strict=True), True)
    finance_pin, finance = pin(args.finance.resolve(strict=True), True)
    require(Path(acceptance_pin["path"]).is_relative_to(B)
            and Path(finance_pin["path"]).is_relative_to(B), "Council/finance files must be in B")
    require(acceptance_pin["sha256"] == args.acceptance_sha256
            and acceptance["decision"] == "ACCEPT" and acceptance["scope"] == SCOPE and acceptance["council"] == "Zeno"
            and acceptance["command"] == command_pin and acceptance["config"] == config_pin
            and acceptance["driver"] == driver, "Exact Zeno successor Source ACCEPT required")
    require(finance_pin["sha256"] == args.finance_sha256 and finance["scope"] == SCOPE
            and finance["operator"] == "Turing" and finance["acceptance"] == acceptance_pin
            and finance["command"] == command_pin and finance["budget"] == config["budget"]
            and type(finance["observedAtNs"]) is int and 0 <= time.time_ns() - finance["observedAtNs"] <= 300_000_000_000,
            "Fresh Turing finance association differs")
    admission = (config_pin, driver, command_pin, acceptance_pin, finance_pin)
    inputs, prod, java_inventory, bill, argv = prepare(config)
    require(argv == command["compilerArgv"] and command["cwd"] == str(PHASE), "Exact compiler argv differs")
    require(not PHASE.exists() and not PHASE.is_symlink(), "Diagnostic namespace already exists")
    errors = []
    child = {}
    result = None
    with os.fdopen(os.open(LOCK, os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as locked:
        lock = locked.fileno()
        lock_guard(lock, config["lockIdentity"])
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        lock_guard(lock, config["lockIdentity"])
        finance_snapshot(bill, finance)
        before = bookend(config, inputs, prod, java_inventory)
        for row in admission:
            require_pin(row)
        finance_actual = finance_snapshot(bill, finance)
        PHASE.mkdir(mode=0o700)
        for name in ("classes", "tmp", "home"):
            (PHASE / name).mkdir(mode=0o700)
        emit("START.json", dict(scope=SCOPE, pid=os.getpid(), command=command_pin, acceptance=acceptance_pin,
                                finance=finance_pin, actualFinance=finance_actual, protectedInputs=before))
        try:
            wait_for_compiler(argv, command["environment"], lock, child)
            require(child["exitCode"] == 0, f"Kotlin diagnostic exited {child['exitCode']}")
        except BaseException as error:
            errors.append(repr(error))
        try:
            require(bookend(config, inputs, prod, java_inventory) == before, "Canonical/protected/frozen bookends drifted")
            for row in admission:
                require_pin(row)
            lock_guard(lock, config["lockIdentity"])
            result = emit("RESULT.json", dict(scope=SCOPE, actualCompiler=child, errors=errors,
                status="TWO_TEST_SOURCE_DIAGNOSTIC_COMPILED" if not errors else "DIAGNOSTIC_FAILED",
                output=output_proof(MODULE) if not errors else None,
                guardsMatch=True, productionRecompiled=False, normalTestConsumer=False,
                current71Qualified=False, testsExecuted=False))
        except BaseException as error:
            errors.append(repr(error))
        fcntl.flock(lock, fcntl.LOCK_UN)
    release = emit("LOCK-RELEASED.json", dict(released=True, result=result, pid=os.getpid()))
    terminal = dict(status="CLOSED0" if result and not errors else "CLOSED1",
                    exitCode=0 if result and not errors else 1, compilerExitCode=child.get("exitCode"),
                    pid=os.getpid(), compilerPid=child.get("pid"), result=result, release=release, errors=errors)
    terminal_pin = emit("TERMINAL.json", terminal)
    print(json.dumps(dict(terminal=terminal_pin, **terminal)), flush=True)
    return terminal["exitCode"]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("config-sha256", "command-sha256", "acceptance-sha256", "finance-sha256"):
        parser.add_argument("--" + key, required=True)
    parser.add_argument("--acceptance", required=True, type=Path)
    parser.add_argument("--finance", required=True, type=Path)
    raise SystemExit(dispatch(parser.parse_args()))
