#!/usr/bin/env python3
"""One four-source Kotlin diagnostic against historical APP/UI dependencies."""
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
SCOPE = "four-file-kotlin-diagnostic-compile-only"
LOCK = Path("/dev/shm/alldoc-prod-combined-debug-build.lock")
PHASE = HERE / "diagnostic-actual-01"
TARGETS = ("ReaderModel.kt", "WorksheetTilePlan.kt", "WorkbookProcess.kt", "NativeReaderPages.kt")
EXPECTED_OUTPUTS = (
    "app/smallthingz/alldoc/ui/ReaderModel.class",
    "app/smallthingz/alldoc/ui/WorksheetTilePlanKt.class",
    "app/smallthingz/alldoc/render/WorkbookProcess.class",
    "app/smallthingz/alldoc/ui/NativeReaderPages.class",
)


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


def prepare(config):
    inputs = read(config["inputs"])
    bill = read(config["budget"])
    sources = inputs["productionSources"]
    require(tuple(Path(r["path"]).name for r in sources) == TARGETS and sources == bill["sources"],
            "Exact four canonical source roles differ")
    app_audit = read(inputs["appCompilerInputAudit"])
    compiler = read(inputs["compilerIdentityEntryAudit"])
    audit_friends = read(inputs["appUiFriendSpellingAudit"])
    context = read(inputs["qualifiedDependencyContext"])
    terminal = read(inputs["qualifiedDependencyTerminal"])
    release = read(inputs["qualifiedDependencyRelease"])
    require(terminal["exitCode"] == 0 and release["released"] is True
            and context["rootTerminal"] == inputs["qualifiedDependencyTerminal"]
            and context["rootRelease"] == inputs["qualifiedDependencyRelease"]
            and release["result"] == context["rootResult"], "Qualified historical context is not closed")
    bootstrap = inputs["orderedCompilerBootstrapClasspath"]
    require(compiler["defaultCompilerClasspath"] == bootstrap and len(bootstrap) == 14
            and compiler["canonicalVersion"] == inputs["compilerVersion"] == "2.4.21"
            and inputs["compilerMainClass"] == "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "Compiler authority differs")
    libraries = inputs["orderedRecordedAppClasspath"]
    audited = [{key: row[key] for key in ("path", "bytes", "sha256")} for row in app_audit["orderedTaskLibraries"]]
    friends = inputs["orderedDiagnosticFriends"]
    require(libraries == audited and len(libraries) == 46
            and all(not row["directory"] and row["exists"] for row in app_audit["orderedTaskLibraries"])
            and {row["path"]: row["physicalPath"] for row in app_audit["orderedTaskLibraries"]
                 if row["path"] != row["physicalPath"]} == config["literalClasspathAliases"]
            and inputs["diagnosticClasspath"] == libraries + friends[:1]
            and len({row["path"] for row in inputs["diagnosticClasspath"]}) == 47, "Ordered classpath authority differs")
    require([row["path"] for row in friends] == audit_friends["literalFriends"] == audit_friends["parsedFriends"]
            and friends[0] == context["APP"]["actualCompileJar"]
            and same_pin(friends[1], context["UI"]["compileJar"]), "Historical APP/UI friend union differs")
    require(not app_audit["compilerPluginClasspath"], "Unexpected compiler plugins")
    original = app_audit["currentSetupArgumentList"]
    require(original == ["-Xallow-no-source-files", "-d", app_audit["destination"], "-jvm-target", "17",
                         "-module-name", "app", "-no-reflect", "-no-stdlib", "-Xuse-inline-scopes-numbers"],
            "Recorded APP compiler switches differ")
    require(bill["rssComponents"]["maxCompilerHeap"] == 768 * 1024**2
            and bill["rssComponents"]["maxCompilerMetaspace"] == 384 * 1024**2
            and sum(bill["rssComponents"].values()) == bill["fullCompileRssBytesRequired"]
            and bill["rootGeneratedOutputGrowthBytes"] == 0
            and bill["additionalMemoryBytesRequired"] == bill["fullCompileRssBytesRequired"] + sum(bill["additionalBytesRequired"].values()),
            "Whole one-JVM filesystem/RSS bill differs")
    module = inputs["kotlinModuleName"]
    require(module == "alldoc-product-delta-diagnostic", "Expected distinct diagnostic module")
    argv = [inputs["javaExecutable"]["path"], "-Xmx768m", "-XX:MaxMetaspaceSize=384m", "-XX:-UsePerfData",
            "-Dfile.encoding=UTF-8", f"-Djava.io.tmpdir={PHASE / 'tmp'}", f"-Duser.home={PHASE / 'home'}",
            f"-XX:ErrorFile={PHASE}/hs_err_pid%p.log", "-cp", os.pathsep.join(r["path"] for r in bootstrap),
            inputs["compilerMainClass"], "-Xallow-no-source-files", "-classpath",
            os.pathsep.join(r["path"] for r in inputs["diagnosticClasspath"]),
            "-d", str(PHASE / "classes"), "-Xfriend-paths=" + ",".join(r["path"] for r in friends),
            "-jvm-target", "17", "-module-name", module, "-no-reflect", "-no-stdlib",
            "-Xuse-inline-scopes-numbers", *(r["path"] for r in sources)]
    return inputs, bill, argv


def bookend(config, inputs):
    checked = {}
    audit_keys = ("qualifiedDependencyContext", "qualifiedDependencyTerminal", "qualifiedDependencyRelease",
                  "appCompilerInputAudit", "appUiFriendSpellingAudit", "compilerIdentityEntryAudit", "javaExecutable")
    rows = (config["protectedNine"] + config["frozenPins"] + [config["inputs"], config["budget"]]
            + [inputs[key] for key in audit_keys] + inputs["productionSources"] + inputs["nativePreservation"]
            + inputs["orderedCompilerBootstrapClasspath"] + inputs["diagnosticClasspath"])
    for row in rows:
        named = row["path"]
        if named not in checked:
            checked[named] = pin(named, physical_path=config["literalClasspathAliases"].get(named))
        require(same_pin(checked[named], row), f"Source or frozen input drifted: {named}")
    for row, friend in zip(inputs["friendModules"], inputs["orderedDiagnosticFriends"], strict=True):
        require(row["archive"] == friend, "Friend module archive differs")
        with zipfile.ZipFile(friend["path"]) as jar:
            blob = jar.read(row["entry"])
        require(len(blob) == row["bytes"] and hashlib.sha256(blob).hexdigest() == row["sha256"],
                "Friend Kotlin module bytes differ")
    return list(checked.values())


def finance_snapshot(bill, finance):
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
    require(sum(row["bytes"] for row in rows.values()) <= 8 * 1024**2, "Diagnostic class output exceeds its allocation")
    return rows


def dispatch(args):
    config_pin, config = pin(HERE / "DIAGNOSTIC-CONFIG.json", True)
    require(config_pin["sha256"] == args.config_sha256 and config["scope"] == SCOPE,
            "Exact diagnostic config digest differs")
    driver = pin(Path(__file__).resolve())
    command_pin, command = pin(HERE / "DIAGNOSTIC-COMMAND.json", True)
    require(command_pin["sha256"] == args.command_sha256 and command["config"] == config_pin
            and command["driver"] == driver, "Exact command/driver association differs")
    acceptance_pin, acceptance = pin(args.acceptance.resolve(strict=True), True)
    finance_pin, finance = pin(args.finance.resolve(strict=True), True)
    require(Path(acceptance_pin["path"]).is_relative_to(HERE.parents[1])
            and Path(finance_pin["path"]).is_relative_to(HERE.parents[1]), "Council/finance files must be in B")
    require(acceptance_pin["sha256"] == args.acceptance_sha256
            and acceptance["decision"] == "ACCEPT" and acceptance["scope"] == SCOPE
            and acceptance["command"] == command_pin and acceptance["config"] == config_pin
            and acceptance["driver"] == driver, "Exact Zeno successor Source ACCEPT required")
    require(finance_pin["sha256"] == args.finance_sha256 and finance["scope"] == SCOPE
            and finance["operator"] == "Turing" and finance["acceptance"] == acceptance_pin
            and finance["command"] == command_pin and finance["budget"] == config["budget"]
            and type(finance["observedAtNs"]) is int and 0 <= time.time_ns() - finance["observedAtNs"] <= 300_000_000_000,
            "Fresh Turing finance association differs")
    inputs, bill, argv = prepare(config)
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
        before = bookend(config, inputs)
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
            require(bookend(config, inputs) == before, "Canonical/protected/frozen bookends drifted")
            lock_guard(lock, config["lockIdentity"])
            result = emit("RESULT.json", dict(scope=SCOPE, actualCompiler=child, errors=errors,
                status="FOUR_FILE_DIAGNOSTIC_COMPILED" if not errors else "DIAGNOSTIC_FAILED",
                output=output_proof(inputs["kotlinModuleName"]) if not errors else None,
                guardsMatch=True, normalAppProducer=False, current71Qualified=False, testsExecuted=False))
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
