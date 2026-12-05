#!/usr/bin/env python3
"""Produce one incremental runtime UI JAR from two whole Source owners and a closed qualified baseline."""
import argparse
import copy
import re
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
SCOPE = "TWO_OWNER_INCREMENTAL_UI_WHOLE_JAR_PROVENANCE"
B = Path("/dev/shm/alldoc-control8a-build-c64cc5a")
LOCK = Path("/dev/shm/alldoc-prod-combined-debug-build.lock")
EXPECTED_HERE = B / "source-proposals/ui-two-owner-incremental-qualification-20261205/successor-04-canonical-owner-order-20261205"
PHASE = HERE / "ui-actual-03"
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



def git_blob(path):
    path = Path(path)
    digest = hashlib.sha1(b"blob " + str(path.stat().st_size).encode() + b"\0")
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def git_tree(rows):
    root = {}
    for row in rows:
        parts = row["relativePath"].split("/")
        require(all(part not in ("", ".", "..") for part in parts), "Invalid Source inventory path")
        node = root
        for part in parts[:-1]:
            node = node.setdefault(part, {})
        require(parts[-1] not in node, "Duplicate Source inventory member")
        node[parts[-1]] = row["mode"], row["gitBlob"]

    def encode(node):
        data = b""
        for name, value in sorted(node.items(), key=lambda item: (item[0] + ("/" if isinstance(item[1], dict) else "")).encode()):
            mode, value_hash = ("40000", encode(value)) if isinstance(value, dict) else value
            data += mode.encode() + b" " + name.encode() + b"\0" + bytes.fromhex(value_hash)
        return hashlib.sha1(b"tree " + str(len(data)).encode() + b"\0" + data).hexdigest()

    return encode(root)


def source_association(inputs):
    source = inputs["sourceAssociation"]
    root = Path(source["root"])
    wanted = {row["relativePath"]: row for row in source["before"]}
    actual = []
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), f"Source tree alias: {path}")
        if not path.is_file() or path == root / "VERIFIED_BUILD_INPUTS.json":
            continue
        relative = path.relative_to(root).as_posix()
        require(relative in wanted, f"Unexpected old projection member: {relative}")
        row = wanted[relative]
        actual_pin = pin(path)
        require((actual_pin["bytes"], actual_pin["sha256"]) == (row["bytes"], row["sha256"]), "Old full Source member differs")
        mode = "100755" if path.stat().st_mode & 0o111 else "100644"
        require(row["mode"] == mode and git_blob(path) == row["gitBlob"], "Source Git blob/mode differs")
        actual.append(row)
    require(len(actual) == source["membershipBefore"] == 1441 and {r["relativePath"] for r in actual} == wanted.keys()
            and git_tree(actual) == source["baseTree"] == "0fe35364d787cd7c2fff03fed11d73f0821031b7", "Old Source tree association differs")
    after = dict(wanted)
    for change in source["changes"]:
        candidate = change["source"]
        require_pin(candidate)
        after[change["relativePath"]] = dict(relativePath=change["relativePath"], mode="100644",
            bytes=candidate["bytes"], sha256=candidate["sha256"], gitBlob=git_blob(candidate["path"]))
    ordered = sorted(after.values(), key=lambda row: row["relativePath"])
    require(ordered == source["after"] and len(ordered) == source["membershipAfter"] == 1442
            and git_tree(ordered) == source["composedTree"] == "b88964486fbf04e111e9b81fa109a41108481413",
            "Composed three-change Source tree differs")
    composition = read(inputs["composition"])
    patch = Path(inputs["composedPatch"]["path"]).read_text()
    old_patch = Path(composition["sourceRefs"][0]["path"]).read_text()

    def sections(text):
        result = {}
        for section in text.split("diff --git ")[1:]:
            first = section.splitlines()[0]
            left, right = first.split(" ")
            require(left[2:] == right[2:] and left[0:2] == "a/" and right[0:2] == "b/", "Unsupported patch path form")
            require(left[2:] not in result, "Duplicate fullblob patch section")
            require(re.search(r"^index [a-f0-9]{40}\.\.[a-f0-9]{40}(?: 100644)?$", section, re.M), "Non-fullblob patch index")
            result[left[2:]] = section
        return result

    before_sections, after_sections = sections(old_patch), sections(patch)
    common = set(before_sections) & set(after_sections)
    require(len(before_sections) == 69 and len(after_sections) == 71
            and sum(before_sections[key] == after_sections[key] for key in common) == 68
            and len(set(after_sections) - set(before_sections)) == 2, "Owned patch section conservation differs")
    for change in source["changes"]:
        postimage = re.search(r"^index [a-f0-9]{40}\.\.([a-f0-9]{40})", after_sections[change["relativePath"]], re.M)[1]
        require(postimage == git_blob(change["source"]["path"]), "Candidate/fullblob patch association differs")
    return dict(baseTree=source["baseTree"], composedTree=source["composedTree"], filesBefore=1441, filesAfter=1442,
                sourceCommitClaim=False, sourceMaterialized=False)


def zip_inventory(path):
    with zipfile.ZipFile(path) as jar:
        entries = jar.infolist()
        require(len(entries) == len({entry.filename for entry in entries}), f"Duplicate ZIP names: {path}")
        rows, directories = [], []
        for entry in entries:
            name = entry.filename
            require(not name.startswith("/") and ".." not in name.split("/"), "Unsafe JAR entry")
            if entry.is_dir():
                directories.append(name)
            else:
                data = jar.read(entry)
                rows.append(dict(name=name, bytes=len(data), sha256=hashlib.sha256(data).hexdigest()))
    return sorted(rows, key=lambda row: row["name"]), sorted(directories)


def base_proof(inputs):
    rows, directories = zip_inventory(inputs["baseJar"]["path"])
    require(rows == inputs["basePayload"] and directories == inputs["baseDirectories"] and len(rows) == 1578,
            "Whole baseline runtime payload differs")
    outputs = read(inputs["uiOutputAudit"])
    byte_proof = read(inputs["uiByteProof"])
    qualified_proof = read(inputs["uiOutputProof"])
    result = read(inputs["uiResult"])
    terminal = read(inputs["uiTerminal"])
    release = read(inputs["uiRelease"])
    authority = read(inputs["classAuthority"])
    require(result["exitCode"] == result["gradleExitCode"] == terminal["exitCode"] == 0 and release["released"] is True
            and authority["rootResult"] == release["result"] == inputs["uiResult"]
            and authority["actualTerminal"] == result["terminal"] == inputs["uiTerminal"]
            and authority["release"] == inputs["uiRelease"]
            and byte_proof["actualUiCompileJar"] == inputs["baseJar"]
            and byte_proof["actualUiOwnR"] == inputs["uiOwnR"]
            and qualified_proof["actualUiCompileJar"] == inputs["baseJar"]
            and qualified_proof["actualUiOwnR"] == inputs["uiOwnR"]
            and result["sourceIdentity"] == byte_proof["sourceIdentity"] == qualified_proof["sourceIdentity"]
                == "a1ace334533fca19ce149c79897e4f24b2dc3325ea79c12e198bd4d32e47f5ff"
            and authority["outputByteProof"] == inputs["uiByteProof"]
            and authority["qualifiedOutputProof"] == inputs["uiOutputProof"]
            and authority["compilerEvidence"]["uiInputs"] == inputs["uiInputAudit"]
            and authority["compilerEvidence"]["uiOutputs"] == inputs["uiOutputAudit"],
            "Qualified baseline closure/role/source-identity graph differs")
    by_name = {row["name"]: row for row in rows}
    require(len(outputs["files"]) == 1568 and len({row["relativePath"] for row in outputs["files"]}) == 1568,
            "Qualified Kotlin/module inventory differs")
    for row in outputs["files"]:
        require(by_name[row["relativePath"]] == dict(name=row["relativePath"], bytes=row["bytes"], sha256=row["sha256"]),
                "Runtime JAR differs from qualified whole Kotlin output")
    r_rows, r_dirs = zip_inventory(inputs["uiOwnR"]["path"])
    require(len(r_rows) == 10 and not r_dirs and all(row["name"].endswith(".class") for row in r_rows)
            and {row["name"] for row in rows} == {row["relativePath"] for row in outputs["files"]} | {row["name"] for row in r_rows},
            "Unexpected baseline R/fullbody membership")
    require(all(by_name[row["name"]] == row for row in r_rows), "Qualified R payload changed")
    require(by_name[inputs["fullModule"]["name"]] == inputs["fullModule"], "Full baseline module differs")
    return dict(payloadFiles=1578, kotlinAndModuleFiles=1568, rClasses=10, directories=len(directories))


def preserved(inputs):
    checked = []
    for proof in inputs["preservedCompilations"]:
        result = read(proof["result"])
        terminal = read(proof["terminal"])
        release = read(proof["release"])
        seal = read(proof["sourceSeal"])
        require(result["status"] in ("FULL_MODULE_COMPILED", "FULL_TEST_MODULE_COMPILED")
                and terminal["status"] == "CLOSED0" and terminal["exitCode"] == 0 and release["released"] is True
                and terminal["result"] == release["result"] == proof["result"]
                and terminal["release"] == proof["release"], "Preserved APP/TEST proof is not closed")
        files = result["output"]["files"]
        require(len(files) == proof["outputFiles"] and proof["outputFiles"] in (2011, 528), "Preserved compiler output count differs")
        root = Path(proof["outputRoot"])
        actual = set()
        for path in sorted(root.rglob("*")):
            require(not path.is_symlink(), "Preserved output alias")
            if path.is_file():
                actual.add(str(path))
        require(actual == {row["path"] for row in files.values()}, "Preserved whole output membership differs")
        checked += [proof[key] for key in ("sourceSeal", "result", "terminal", "release")] + seal["files"] + list(files.values())
    return checked


def failed_predecessor(inputs):
    proof = inputs["failedPredecessor"]
    closure = read(proof["closure"])
    seal = read(closure["sourcePins"])
    require(proof["root"] == str(HERE.parent)
            and proof["phaseMustBeAbsent"] == str(HERE.parent / "ui-actual-01")
            and not os.path.lexists(proof["phaseMustBeAbsent"])
            and closure["status"] == proof["status"] == "ORIGINAL_UI_R2_PRELOCK_SOURCE_REFUSAL_CLOSED1"
            and closure["originalDriverWaitExit"] == 1 and closure["noReplay"] is True
            and closure["phaseAbsent"] is True and closure["noSharedLockAcquisition"] is True
            and closure["noJvmStageStarted"] is True and closure["newJar"] is None
            and closure["sourcePins"] in proof["sourceFiles"] and closure["driver"] in proof["sourceFiles"]
            and all(row in proof["sourceFiles"] for row in seal["files"])
            and closure["council"] == proof["council"]
            and closure["retainedRecords"] == proof["retainedRecords"]
            and closure["originalWaitEvidence"] == proof["originalToolResult"],
            "Original pre-lock UI Source refusal or preserved Source associations differ")
    checks = closure["predicateChecks"]
    require(checks == dict(kotlinCount420=True, javaEmpty=True, librariesCount35=True,
                           orderedLibrariesExact=True, pluginsEmpty=True, friendsEmpty=True,
                           aliasesExact=True, setupArgumentsExact=False),
            "Original finite recipe refusal checks differ")
    audit = read(inputs["uiInputAudit"])
    roles = inputs["qualifiedUiRecipeRoles"]
    rejected = list(audit["currentSetupArgumentList"])
    rejected[2] = roles["retainedPhysicalDestination"]
    require(closure["recordedSetupArguments"] == audit["currentSetupArgumentList"]
            and closure["recordedSetupArguments"][2] == roles["recordedDestinationLiteral"]
            and closure["rejectedExpectedSetupArguments"] == rejected,
            "Original failure historical-destination mismatch differs")
    return ([proof[key] for key in ("closure", "council", "originalToolResult")]
            + proof["sourceFiles"] + proof["historyFiles"] + proof["retainedRecords"])


def bookend(config, inputs):
    keys = ("composition", "compositionCouncil", "composedPatch", "uiOwnR", "classAuthority",
            "uiInputAudit", "uiOutputAudit", "uiByteProof", "uiOutputProof", "uiResult", "uiTerminal", "uiRelease",
            "compilerIdentityEntryAudit", "javaExecutable", "javacExecutable", "baseJar")
    composition = read(inputs["composition"])
    rows = config["protectedNine"] + [config["inputs"], config["budget"]] + [inputs[key] for key in keys]
    rows += inputs["runtimeSources"] + inputs["orderedLibraries"] + inputs["orderedCompilerBootstrapClasspath"]
    rows += inputs["nativePreservation"] + inputs["jdkPins"] + inputs["handoffs"]
    rows += [inputs["sourceAssociation"]["receipt"]] + composition["sourceRefs"] + preserved(inputs)
    rows += failed_predecessor(inputs)
    checked = {}
    for row in rows:
        name = row["path"]
        if name not in checked:
            checked[name] = pin(name, physical_path=inputs["literalClasspathAliases"].get(name))
        require(same_pin(checked[name], row), f"Source/baseline/dependency/preserved input drifted: {name}")
    return dict(files=list(checked.values()), sourceAssociation=source_association(inputs), base=base_proof(inputs))


def prepare(config):
    inputs = read(config["inputs"])
    bill = read(config["budget"])
    audit = read(inputs["uiInputAudit"])
    compiler = read(inputs["compilerIdentityEntryAudit"])
    require(HERE == EXPECTED_HERE and HERE.resolve(strict=True) == HERE and inputs["scope"] == config["scope"] == bill["scope"] == SCOPE
            and config["actualPhase"] == str(PHASE) and bill["inputs"] == config["inputs"], "Exact producer Source association differs")
    require([Path(row["path"]).name for row in inputs["runtimeSources"]] == ["NativeMaterialButtonView.kt", "AllDocPageStatusTextPainter.kt"]
            and [row["bytes"] for row in inputs["runtimeSources"]] == [27216, 3211], "Exactly two whole runtime Source files required")
    composition = read(inputs["composition"])
    require(inputs["runtimeSources"] == [composition["buttonFiles"][0]["acceptedSource"], composition["addedHelper"]["acceptedSource"]]
            and composition["combinedPatch"] == inputs["composedPatch"] and composition["newOwnedSections"] == 71
            and composition["unchangedOldOwnedSections"] == 68 and composition["replacedOldOwnedSections"] == 1
            and composition["addedSections"] == 2, "Composed candidate identities differ")
    roles = inputs["qualifiedUiRecipeRoles"]
    literal = str(B / "app-only-primary-0fe-current-20261204-01/build/native-ui/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")
    physical = str(B / "primary-0fe-current-ui-output-20261204-01/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")
    output_audit = read(inputs["uiOutputAudit"])
    byte_proof = read(inputs["uiByteProof"])
    qualified_proof = read(inputs["uiOutputProof"])
    qualified_result = read(inputs["uiResult"])
    authority = read(inputs["classAuthority"])
    require(roles["recordedDestinationLiteral"] == literal
            and roles["retainedPhysicalDestination"] == physical
            and audit["currentSetupArgumentBean"]["getDestination"] == output_audit["path"] == literal
            and audit["destination"] == output_audit["physicalPath"]
                == byte_proof["uiDestination"] == qualified_proof["uiDestination"] == physical
            and qualified_result["compilerAudits"]["UI"]["inputs"]
                == authority["compilerEvidence"]["uiInputs"] == inputs["uiInputAudit"]
            and qualified_result["compilerAudits"]["UI"]["outputs"]
                == authority["compilerEvidence"]["uiOutputs"] == inputs["uiOutputAudit"],
            "Qualified historical literal/retained physical UI destination roles differ")
    simple = lambda row: {key: row[key] for key in ("path", "bytes", "sha256")}
    require(len(audit["kotlinSources"]) == 420 and audit["javaSources"] == []
            and len(audit["orderedTaskLibraries"]) == 35 and inputs["orderedLibraries"] == [simple(row) for row in audit["orderedTaskLibraries"]]
            and audit["compilerPluginClasspath"] == inputs["plugins"] == [] and audit["nullableLegacyFriendPaths"] == []
            and inputs["literalClasspathAliases"] == {row["path"]: row["physicalPath"] for row in audit["orderedTaskLibraries"]
                if row["path"] != row["physicalPath"]}
            and audit["currentSetupArgumentList"] == ["-Xallow-no-source-files", "-d", literal,
                "-jvm-target", "17", "-module-name", "native-ui", "-no-reflect", "-no-stdlib", "-jvm-default=no-compatibility"],
            "Qualified UI compiler recipe differs")
    before = {row["relativePath"]: row for row in inputs["sourceAssociation"]["before"]}
    source_root = Path(inputs["sourceAssociation"]["root"])
    require(len({row["physicalPath"] for row in audit["kotlinSources"]}) == 420,
            "Duplicate qualified UI Kotlin source identities")
    for row in audit["kotlinSources"]:
        physical = Path(row["physicalPath"])
        require(row["exists"] and not row["directory"] and Path(row["path"]).resolve(strict=True) == physical
                and physical.is_relative_to(source_root), "Qualified UI source path/physical association differs")
        relative = physical.relative_to(source_root).as_posix()
        require(relative in before and (row["bytes"], row["sha256"])
                == (before[relative]["bytes"], before[relative]["sha256"]),
                "Qualified 420-source audit differs from complete old Source tree")
    require(compiler["canonicalVersion"] == inputs["compilerVersion"] == "2.4.21"
            and compiler["defaultCompilerClasspath"] == inputs["orderedCompilerBootstrapClasspath"]
            and len(inputs["orderedCompilerBootstrapClasspath"]) == 14, "Pinned compiler bootstrap differs")
    require(len(inputs["oldOwnedEntries"]) == 6 and "smallthingz/ui/components/NativeMaterialButtonStyle.class" in inputs["oldOwnedEntries"],
            "Six owners including public Style required")
    for row in inputs["orderedLibraries"]:
        with zipfile.ZipFile(row["path"]) as jar:
            require(not set(jar.namelist()) & set(inputs["oldOwnedEntries"]), "Old self-owner fallback in normal dependencies")
    require(bill["maximumSimultaneousJvmCount"] == 1 and sum(bill["rssComponents"].values()) == bill["fullStageRssBytesRequired"] == 1152 * 1024**2
            and bill["rssComponents"]["maxHeap"] == 512 * 1024**2 and bill["rssComponents"]["maxMetaspace"] == 256 * 1024**2
            and sum(bill["shmComponents"].values()) == 96 * 1024**2
            and bill["additionalBytesRequired"] == {"/workspace/alldoc": 131072, "/dev/shm": 96 * 1024**2}
            and bill["independentlyRetainedFreeBytes"] == {"/workspace/alldoc": 31719424, "/dev/shm": 16777216}
            and bill["rootGeneratedOutputGrowthBytes"] == bill["retainedInputsCapacityCreditBytes"] == bill["sourceCopiesBytes"] == 0
            and bill["additionalMemoryBytesRequired"] == bill["fullStageRssBytesRequired"] + sum(bill["additionalBytesRequired"].values()),
            "Whole multi-stage sequential one-JVM cost differs")
    boot = os.pathsep.join(row["path"] for row in inputs["orderedCompilerBootstrapClasspath"])
    common = ["-Xmx512m", "-XX:MaxMetaspaceSize=256m", "-XX:-UsePerfData", "-Dfile.encoding=UTF-8",
              f"-Djava.io.tmpdir={PHASE / 'tmp'}", f"-Duser.home={PHASE / 'home'}", f"-XX:ErrorFile={PHASE}/hs_err_pid%p.log"]
    javac_vm = ["-J-Xmx256m", "-J-XX:MaxMetaspaceSize=192m", "-J-XX:-UsePerfData", "-J-Dfile.encoding=UTF-8",
                f"-J-Djava.io.tmpdir={PHASE / 'tmp'}", f"-J-Duser.home={PHASE / 'home'}", f"-J-XX:ErrorFile={PHASE}/hs_err_pid%p.log"]
    java = [inputs["javaExecutable"]["path"], *common, "-cp", str(PHASE / "proof-helper") + os.pathsep + boot, "UiAbiProof"]
    stages = [
        dict(name="javac", argv=[inputs["javacExecutable"]["path"], *javac_vm, "--release", "17", "-proc:none", "-encoding", "UTF-8",
             "-classpath", boot, "-d", str(PHASE / "proof-helper"), str(HERE / "UiAbiProof.java")]),
        dict(name="baseline", argv=[*java, "baseline", inputs["baseJar"]["path"]]),
        dict(name="kotlin", argv=[inputs["javaExecutable"]["path"], *common, "-cp", boot, inputs["compilerMainClass"],
             "-Xallow-no-source-files", "-classpath", os.pathsep.join([row["path"] for row in inputs["orderedLibraries"]] + [str(PHASE / "filtered-baseline.jar")]),
             "-d", str(PHASE / "classes"), "-Xfriend-paths=" + str(PHASE / "filtered-baseline.jar"),
             "-jvm-target", "17", "-module-name", "native-ui", "-no-reflect", "-no-stdlib", "-jvm-default=no-compatibility",
             *(row["path"] for row in inputs["runtimeSources"])]),
        dict(name="abi", argv=[*java, "qualify", inputs["baseJar"]["path"], str(PHASE / "classes")])]
    failed_predecessor(inputs)
    return inputs, bill, stages


def run_child(stage, env, lock, child):
    name, argv = stage["name"], stage["argv"]
    log_path = PHASE / (name + ".log")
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
            require(not signals, "Stage cancelled before launch")
            process = subprocess.Popen(argv, cwd=PHASE, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                       stderr=subprocess.STDOUT, pass_fds=(lock,), start_new_session=True)
            if signals:
                stop_owned_process()
            child.update(stage=name, pid=process.pid, parentPid=os.getpid(), startedNs=time.time_ns())
            try:
                emit("PROCESS-" + name + ".json", child)
                count = 0
                while chunk := process.stdout.read(65536):
                    count += len(chunk)
                    require(count <= 2 * 1024**2, "Stage log exceeded its 2 MiB allocation")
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
        require(not signals and child["exitCode"] == 0, f"Owned {name} stage failed: {child.get('exitCode')}")
    finally:
        for signum, handler in handlers.items():
            signal.signal(signum, handler)
    return json.loads(log_path.read_text()) if name in ("baseline", "abi") else None


def finish_jar(path):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
    sync()


def filtered_baseline(inputs, bill):
    path = PHASE / "filtered-baseline.jar"
    removed = set(inputs["oldOwnedEntries"])
    with zipfile.ZipFile(inputs["baseJar"]["path"]) as base, zipfile.ZipFile(path, "x") as target:
        for entry in base.infolist():
            if entry.filename not in removed:
                target.writestr(copy.copy(entry), base.read(entry))
    finish_jar(path)
    rows, directories = zip_inventory(path)
    require(rows == [row for row in inputs["basePayload"] if row["name"] not in removed]
            and directories == inputs["baseDirectories"] and path.stat().st_blocks * 512 <= bill["shmComponents"]["filteredJar"],
            "Filtered runtime baseline conservation/allocation failed")
    return pin(path)


def whole_jar(inputs, bill, proof):
    require(proof["status"] == "ABI_OWNERSHIP_AND_EMPTY_PARTIAL_MODULE_PROVED"
            and proof["oldOwners"] == inputs["oldOwnedEntries"] and proof["partialModulePackageParts"] == proof["partialModuleMetadataParts"] == 0
            and proof["fullModuleSha256"] == inputs["fullModule"]["sha256"], "Structural qualification did not pass")
    root = PHASE / "classes"
    names = set(proof["newOwners"])
    actual = {path.relative_to(root).as_posix() for path in root.rglob("*") if path.is_file()}
    require(actual == names | {inputs["fullModule"]["name"]}, "Qualified emitted ownership inventory differs")
    for path in root.rglob("*"):
        require(not path.is_symlink(), "New class output alias")
    allocated = root.stat().st_blocks * 512 + sum(path.stat().st_blocks * 512 for path in root.rglob("*"))
    helper_allocated = sum(path.stat().st_blocks * 512 for path in (PHASE / "proof-helper").rglob("*"))
    require(allocated + helper_allocated <= bill["shmComponents"]["helperAndKotlinClasses"], "Class/helper output allocation exceeds full cost")
    path = PHASE / "composed-runtime-ui.jar"
    with zipfile.ZipFile(inputs["baseJar"]["path"]) as base, zipfile.ZipFile(path, "x") as target:
        for entry in base.infolist():
            if entry.filename not in inputs["oldOwnedEntries"]:
                target.writestr(copy.copy(entry), base.read(entry))
        for name in sorted(names):
            entry = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
            entry.compress_type = zipfile.ZIP_DEFLATED
            entry.external_attr = 0o100644 << 16
            target.writestr(entry, (root / name).read_bytes())
    finish_jar(path)
    rows, directories = zip_inventory(path)
    baseline = {row["name"]: row for row in inputs["basePayload"] if row["name"] not in inputs["oldOwnedEntries"]}
    expected = dict(baseline)
    for name in names:
        row = pin(root / name)
        expected[name] = dict(name=name, bytes=row["bytes"], sha256=row["sha256"])
    require(rows == sorted(expected.values(), key=lambda row: row["name"]) and directories == inputs["baseDirectories"]
            and path.stat().st_blocks * 512 <= bill["shmComponents"]["wholeJar"], "Reopened whole runtime JAR conservation failed")
    return dict(jar=pin(path), payload=rows, directories=directories, baseJar=inputs["baseJar"],
                removedOldSourceOwners=inputs["oldOwnedEntries"], emittedOwners=sorted(names),
                retainedPayloadFiles=len(baseline), module=inputs["fullModule"],
                fullModuleCarriedByteExact=True, compiledWholeKotlinSources=2,
                sourceAssociationTree=inputs["sourceAssociation"]["composedTree"],
                producerKind="TWO_WHOLE_SOURCE_INCREMENTAL_RUNTIME_JAR",
                explicitFriendProfile=inputs["friendProfile"], normalGradleProducer=False, whole420SourceRecompile=False,
                appOrTestRecompiled=False, apkProduced=False, runtimeQualified=False)


def dispatch(args):
    config_pin, config = pin(HERE / "CONFIG.json", True)
    command_pin, command = pin(HERE / "COMMAND.json", True)
    driver = pin(Path(__file__).resolve())
    helper = pin(HERE / "UiAbiProof.java")
    require(config_pin["sha256"] == args.config_sha256 and command_pin["sha256"] == args.command_sha256
            and config["scope"] == command["scope"] == SCOPE and command["config"] == config_pin
            and command["driver"] == driver and command["helper"] == helper, "Exact driver/helper/command/config bindings differ")
    acceptance_pin, acceptance = pin(args.acceptance.resolve(strict=True), True)
    finance_pin, finance = pin(args.finance.resolve(strict=True), True)
    require(Path(acceptance_pin["path"]).is_relative_to(B) and Path(finance_pin["path"]).is_relative_to(B), "Council/finance evidence outside exact B")
    require(acceptance_pin["sha256"] == args.acceptance_sha256 and acceptance["decision"] == "ACCEPT"
            and acceptance["council"] == "Zeno" and acceptance["scope"] == SCOPE and acceptance["command"] == command_pin
            and acceptance["config"] == config_pin and acceptance["driver"] == driver and acceptance["helper"] == helper,
            "Exact Zeno producer CODE acceptance required")
    require(finance_pin["sha256"] == args.finance_sha256 and finance["operator"] == "Turing"
            and finance["scope"] == SCOPE and finance["acceptance"] == acceptance_pin
            and finance["command"] == command_pin and finance["budget"] == config["budget"]
            and type(finance["observedAtNs"]) is int and 0 <= time.time_ns() - finance["observedAtNs"] <= 300_000_000_000,
            "Fresh whole-pipeline Turing finance required")
    inputs, bill, stages = prepare(config)
    require(command["stages"] == stages and command["cwd"] == str(PHASE)
            and command["environment"] == {"HOME": str(PHASE / "home"), "TMPDIR": str(PHASE / "tmp"),
                                           "LANG": "C.UTF-8", "LC_ALL": "C.UTF-8"}, "Exact stage argv/environment differs")
    require(not os.path.lexists(PHASE), "Actual producer namespace already used")
    admission = (config_pin, command_pin, driver, helper, acceptance_pin, finance_pin)
    errors, children = [], []
    child, result, output = {}, None, None
    with os.fdopen(os.open(LOCK, os.O_RDWR | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as locked:
        lock = locked.fileno()
        lock_guard(lock, config["lockIdentity"])
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        lock_guard(lock, config["lockIdentity"])
        finance_snapshot(bill, finance)
        before = bookend(config, inputs)
        for row in admission:
            require_pin(row)
        actual_finance = finance_snapshot(bill, finance)
        PHASE.mkdir(mode=0o700)
        try:
            for name in ("classes", "proof-helper", "tmp", "home"):
                (PHASE / name).mkdir(mode=0o700)
            emit("START.json", dict(scope=SCOPE, pid=os.getpid(), command=command_pin, acceptance=acceptance_pin,
                                    finance=finance_pin, actualFinance=actual_finance, protectedInputs=before))
            for stage in stages:
                child = {}
                children.append(child)
                proof = run_child(stage, command["environment"], lock, child)
                if stage["name"] == "baseline":
                    require(proof["oldOwners"] == inputs["oldOwnedEntries"] and proof["basePayloadCount"] == 1578
                            and proof["fullModuleSha256"] == inputs["fullModule"]["sha256"], "Base SourceFile/module proof differs")
                    emit("BASE-STRUCTURE.json", proof)
                    emit("FILTERED-BASELINE.json", filtered_baseline(inputs, bill))
                if stage["name"] == "abi":
                    emit("ABI-PROOF.json", proof)
                    output = whole_jar(inputs, bill, proof)
                    emit("WHOLE-JAR-PROOF.json", output)
        except BaseException as error:
            errors.append(repr(error))
        try:
            require(bookend(config, inputs) == before, "Input/source/preserved output bookends drifted")
            for row in admission:
                require_pin(row)
            lock_guard(lock, config["lockIdentity"])
            require(errors or output is not None, "Whole JAR proof missing")
            result = emit("RESULT.json", dict(scope=SCOPE, status="INCREMENTAL_UI_WHOLE_JAR_PRODUCED" if not errors else "UI_PRODUCER_FAILED",
                stages=children, errors=errors, output=output if not errors else None, guardsMatch=True,
                runtimeSourceCount=2, inheritedRuntimeBaseline=inputs["baseJar"], normalGradleProducer=False,
                whole420SourceRecompile=False, appOrTestRecompiled=False, testsExecuted=False, apkProduced=False,
                runtimeQualified=False, sourceManifest=config["inputs"], verifiedSourceTree=inputs["sourceAssociation"]["composedTree"]))
        except BaseException as error:
            errors.append(repr(error))
        fcntl.flock(lock, fcntl.LOCK_UN)
    # R2 independent closing emission pattern. These are best-effort writes on the
    # same SHM filesystem, with no overwrite/retry and no ENOSPC durability promise.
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
                        exitCode=0 if result and not errors else 1,
                        lastChildExitCode=child.get("exitCode"), lastChildStage=child.get("stage"),
                        pid=os.getpid(), lastChildPid=child.get("pid"), result=result, release=release,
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
