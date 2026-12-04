#!/usr/bin/env python3
"""Compile live AllDoc APP and focus sources with pinned standalone JVM compilers."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import stat
import subprocess
import time
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = Path("/workspace/alldoc")
B = Path("/dev/shm/alldoc-control8a-build-c64cc5a")
PHASE = HERE / "actual-01"
LOCK = Path("/dev/shm/alldoc-prod-combined-debug-build.lock")
SCOPE = "alldoc-canonical-product-delta-standalone-compile-only"
compilers = []


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def signature(st):
    return (st.st_dev, st.st_ino, st.st_nlink, st.st_size, st.st_mode, st.st_mtime_ns, st.st_ctime_ns)


def record(path, body=None):
    path = Path(path)
    if body is not None:
        return dict(path=str(path), bytes=len(body), sha256=hashlib.sha256(body).hexdigest())
    with path.open("rb") as src:
        before = os.fstat(src.fileno())
        require(stat.S_ISREG(before.st_mode), f"Expected regular file: {path}")
        digest = hashlib.file_digest(src, "sha256").hexdigest()
        require(signature(before) == signature(os.fstat(src.fileno())) == signature(path.stat()),
                f"Input changed: {path}")
    return dict(path=str(path), bytes=before.st_size, sha256=digest)


def expected(row):
    return {k: row[k] for k in ("path", "bytes", "sha256")}


def verify(row):
    path = Path(row["path"])
    require(str(path.resolve(strict=True)) == row.get("physicalPath", row["path"]), f"Physical path changed: {path}")
    require(record(path) == expected(row), f"Pinned bytes changed: {path}")


def read(row):
    path = Path(row["path"])
    with path.open("rb") as src:
        before = os.fstat(src.fileno())
        body = src.read()
        require(signature(before) == signature(os.fstat(src.fileno())) == signature(path.stat()),
                f"Input changed: {path}")
    require(record(path, body) == expected(row) and path.resolve(strict=True) == path,
            f"Pinned JSON changed: {path}")
    return json.loads(body)


def sync_dir(path):
    fd = os.open(path, os.O_DIRECTORY | os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def emit(name, value):
    path = PHASE / name
    with path.open("xb") as out:
        out.write((json.dumps(value, indent=2) + "\n").encode())
        out.flush()
        os.fsync(out.fileno())
    sync_dir(PHASE)
    return record(path)


def snapshot(directory):
    root = Path(directory)
    require(root.is_dir() and root.resolve(strict=True) == root, f"Physical output directory required: {root}")
    result = []
    for path in sorted(root.rglob("*")):
        require(not path.is_symlink(), f"Output alias: {path}")
        if path.is_file():
            item = record(path)
            result.append(dict(relativePath=path.relative_to(root).as_posix(),
                               bytes=item["bytes"], sha256=item["sha256"]))
    return result


def files(root, suffix=None):
    return {str(p) for p in root.rglob("*") if p.is_file() and (suffix is None or p.suffix == suffix)}


def exact_tree(directory, entries):
    require(snapshot(directory) == sorted(entries, key=lambda item: item["relativePath"]),
            f"Frozen class inventory differs: {directory}")


def lock_generation(fd, pin):
    for st in (os.fstat(fd), LOCK.lstat()):
        observed = dict(dev=st.st_dev, ino=st.st_ino, nlink=st.st_nlink,
                        mode=stat.S_IMODE(st.st_mode), uid=st.st_uid, gid=st.st_gid)
        require(stat.S_ISREG(st.st_mode) and observed == pin, "Existing EXNB lock generation differs")


def resources():
    result = {}
    for key, path in (("root", ROOT), ("shm", B)):
        fs = os.statvfs(path)
        result[key] = fs.f_bavail * fs.f_frsize
    return result


def memory_plan(additional, expected_max):
    cg = Path("/sys/fs/cgroup")
    current_before = int((cg / "memory.current").read_text())
    maximum = int((cg / "memory.max").read_text())
    stats = {key: int(value) for key, value in
             (line.split() for line in (cg / "memory.stat").read_text().splitlines())}
    current_after = int((cg / "memory.current").read_text())
    current = max(current_before, current_after)
    require(maximum == expected_max == int((cg / "memory.max").read_text()),
            "Cgroup maximum changed from the fresh Turing admission")
    candidate = max(0, stats["file"] - stats["shmem"] - stats["file_dirty"] - stats["file_writeback"])
    need = max(0, current + additional - maximum)
    eligible = min(current, candidate)
    return dict(currentBefore=current_before, currentAfter=current_after, maxBytes=maximum,
                requiredReclaimBytes=need, eligibleCleanNonShmemBytes=eligible,
                additionalBytes=additional, fits=need <= eligible,
                actualReclaimMeasured=False, settingsChanged=False)


def preflight(config, finance):
    free = resources()
    required = config["budget"]["additionalBytes"]
    reserve = config["budget"]["otherLaneReserveBytes"]
    for role in ("root", "shm"):
        require(type(finance["availableBytes"][role]) is int and type(finance["otherLaneReserveBytes"][role]) is int
                and finance["otherLaneReserveBytes"][role] >= reserve[role], f"Exact {role} finance/reserve required")
        needed = required[role] + finance["otherLaneReserveBytes"][role]
        require(min(finance["availableBytes"][role], free[role]) >= needed, f"{role} capacity does not fit")
    memory = memory_plan(config["budget"]["rssBytes"] + sum(required.values()), finance["memoryMaxBytes"])
    require(memory["fits"], "Clean non-SHM cache-aware memory plan does not fit")
    return dict(free=free, budget=config["budget"], otherLaneReserveBytes=finance["otherLaneReserveBytes"], memory=memory)


def verify_inputs(config, app, test, selected):
    kotlin_paths = {r["path"] for r in app["selectedSources"]}
    require(len(kotlin_paths) == len(app["selectedSources"]) == 246
            and kotlin_paths == set.union(*(files(ROOT / f"app/src/{role}/java", ".kt") for role in ("main", "debug"))),
            "Canonical APP Kotlin membership differs")
    require({row["path"] for row in app["normalJavaSourcePins"]}
            == set.union(*(files(ROOT / f"app/src/{role}/java", ".java") for role in ("main", "debug"))),
            "Canonical APP Java membership differs")
    require({r["path"] for r in config["resources"]}
            == set.union(*(files(ROOT / f"app/src/{role}/res") for role in ("main", "debug"))),
            "Current resource input membership differs")
    require(test["selectors"] == selected["selectors"] and test["selectedOwnerMethods"] == selected["selectedOwnerMethods"]
            and len(set(test["selectors"])) == 7 == test["selectedCount"]
            and test["expectedOwnedTestAnnotations"] == sum(test["expectedOwnedTestAnnotationsByClass"].values()),
            "Focused Android declaration/selection association differs")
    test_rows = test["kotlinSources"] + test["javaSources"]
    require(len({r["path"] for r in test_rows}) == test["sourceFileCount"] == len(test_rows)
            and sum(r["bytes"] for r in test_rows) == test["sourceBytes"], "Focused Android input membership differs")
    checked = {}
    rows = (app["selectedSources"] + app["normalJavaSourcePins"] + test_rows + [test["manifest"], test["serviceRegistration"]]
            + config["resources"] + config["guards"] + config["native4"] + config["bootstrap"] + config["generatorClasspath"]
            + list(config["jdk"].values()) + list(config["resourceInterfaces"].values())
            + list(config["inputs"].values()) + [config["generatorSource"], config["ui"]["jar"]])
    rows += [r for libraries in config["classpaths"].values() for r in libraries if "output" not in r]
    for row in rows:
        prior = checked.get(row["path"])
        require(prior is None or expected(prior) == expected(row), f"Conflicting byte pins: {row['path']}")
        if prior is None:
            verify(row)
            checked[row["path"]] = row
    with zipfile.ZipFile(config["ui"]["jar"]["path"]) as jar:
        module = config["ui"]["module"]
        data = jar.read(module["relativePath"])
        require(len(data) == module["bytes"] and hashlib.sha256(data).hexdigest() == module["sha256"],
                "Qualified UI0fe module differs")
    for tree in config["frozenInventories"]:
        value = read(tree["receipt"])
        if tree["kind"] == "TEST":
            for item in value["outputs"]:
                exact_tree(item["path"], [{k: row[k] for k in ("relativePath", "bytes", "sha256")}
                                          for row in item["files"]])
        else:
            exact_tree(value["physicalPath"], value["files"])
    return dict(uniqueInputFiles=len(checked), appFiles=len(app["selectedSources"]), testFiles=len(test_rows),
                resFiles=len(config["resources"]), frozenInventories=len(config["frozenInventories"]))


def cli(config, label, argv, env, locks):
    lock_generation(locks, config["lockGeneration"])
    process = subprocess.Popen(argv, cwd=PHASE, env=env, stdin=subprocess.DEVNULL,
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                               start_new_session=True, pass_fds=(locks,))
    info = dict(role=label, pid=process.pid, argv=argv, cwd=str(PHASE))
    compilers.append(info)
    try:
        info["process"] = emit(label + "-PROCESS.json", info.copy())
        log_path = PHASE / (label + ".log")
        with log_path.open("xb") as log:
            written = 0
            while chunk := process.stdout.read(65536):
                written += len(chunk)
                require(written <= 4 * 1024 * 1024, f"{label} log exceeds phase bill")
                log.write(chunk)
            log.flush()
            os.fsync(log.fileno())
        info["log"] = record(log_path)
    except BaseException:
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGKILL)
        raise
    finally:
        process.stdout.close()
        info["exitCode"] = process.wait()
        info["terminal"] = emit(label + "-TERMINAL.json", info.copy())
    require(info["exitCode"] == 0, f"{label} actual exit {info['exitCode']}")


def output_paths():
    names = {"appKotlin": "app/kotlin", "appJava": "app/java", "appJar": "app/classes.jar",
             "testKotlin": "android-test/kotlin", "testJava": "android-test/java"}
    return {role: PHASE / name for role, name in names.items()}


def cp(rows, outputs):
    return os.pathsep.join(str(outputs[row["output"]]) if "output" in row else row["path"] for row in rows)


def build_config(config, outputs, env, lock):
    gradle = Path(config["buildConfig"]["buildGradle"]["path"]).read_text()
    namespace = re.findall(r"(?m)^\s*namespace '([\w.]+)'", gradle)
    variant = re.findall(r"(?m)^\s*applicationId '([\w.]+)'; minSdk 28; targetSdk 37; versionCode (\d+); versionName '([\w.]+)'", gradle)
    property_map = dict(re.findall(r"buildConfigField 'boolean', '([A-Z_]+)', providers\.gradleProperty\('([\w]+)'\)\.map \{ it\.toBoolean\(\)\.toString\(\) \}\.getOrElse\('false'\)", gradle))
    require(len(variant) == 1 and namespace == [variant[0][0]]
            and property_map == config["buildConfig"]["booleanProperties"]
            and "buildConfigField 'boolean', 'PDF_PAPER_GRAIN_QUALIFIED', (!qualifiedPdfPaperWorker.isEmpty()).toString()" in gradle,
            "The checked canonical debug BuildConfig model differs")
    args = [str(PHASE / "generated/app"), str(PHASE / "generated/test"), *variant[0],
            str(bool(config["buildConfig"]["pdfPaperWorkerSha256"])).lower()]
    cli(config, "BUILDCONFIG", [config["jdk"]["java"]["path"], "-Xmx384m", "-Dfile.encoding=UTF-8",
                                "--class-path", cp(config["generatorClasspath"], outputs),
                                config["generatorSource"]["path"], *args], env, lock)
    written = [PHASE / "generated" / role / Path(*namespace[0].split(".")) / suffix
               for role, suffix in (("app", "BuildConfig.java"), ("test", "test/BuildConfig.java"))]
    for path in written:
        source = path.read_text()
        for field, value in {"DIAGRAM_TIMING": "false", "LIBRARY_OBSERVATION": "false", "MATH_GRIP_OBSERVATION": "false",
                             "PDF_PAPER_GRAIN_QUALIFIED": args[-1], "READER_TIMING": "true"}.items():
            require(f"boolean {field} = {value};" in source, f"Generated BuildConfig field differs: {field}")
        require('boolean DEBUG = Boolean.parseBoolean("true");' in source, "Generated DEBUG field differs")
    emit("GENERATED-INTERFACES.json", dict(tier="FRESH_AGP_GENERATOR_API_FROM_PINNED_CANONICAL_PROPERTIES",
                                           generated=[record(p) for p in written],
                                           resourceSymbols=config["resourceInterfaces"]))
    return written


def compile_jar(outputs, runtime_r):
    jar_path = outputs["appJar"]
    entries = {}
    for role in ("appKotlin", "appJava"):
        for row in snapshot(outputs[role]):
            name = row["relativePath"]
            require(name not in entries, f"Duplicate fresh APP member: {name}")
            entries[name] = (outputs[role] / name).read_bytes()
    with zipfile.ZipFile(runtime_r) as members:
        for info in members.infolist():
            if info.filename.endswith(".class"):
                require(info.filename not in entries, f"Duplicate resource/interface member: {info.filename}")
                entries[info.filename] = members.read(info)
    require("META-INF/app.kotlin_module" in entries and "app/smallthingz/alldoc/BuildConfig.class" in entries,
            "Fresh APP module or compiled BuildConfig missing")
    with zipfile.ZipFile(jar_path, "x", compression=zipfile.ZIP_DEFLATED) as out:
        for name in sorted(entries):
            out.writestr(zipfile.ZipInfo(name), entries[name], compress_type=zipfile.ZIP_DEFLATED)
    with zipfile.ZipFile(jar_path) as jar:
        require(sorted(jar.namelist()) == sorted(entries)
                and all(jar.read(name) == data for name, data in entries.items()), "Whole APP JAR union differs")
    return dict(jar=record(jar_path), byteVerifiedMembers=len(entries))


def compile_sources(config, app, test, lock):
    outputs = output_paths()
    for role in ("appKotlin", "appJava", "testKotlin", "testJava"):
        outputs[role].mkdir(parents=True)
    tmp = PHASE / "tmp"
    home = PHASE / "home"
    tmp.mkdir()
    home.mkdir()
    env = dict(HOME=str(home), TMPDIR=str(tmp), LANG="C.UTF-8", LC_ALL="C.UTF-8",
               JAVA_TOOL_OPTIONS=f"-Djava.io.tmpdir={tmp} -Duser.home={home} -XX:ErrorFile={PHASE}/hs_err_pid%p.log")
    app_config, test_config = build_config(config, outputs, env, lock)
    kotlin = [config["jdk"]["java"]["path"], "-Xmx1536m", "-XX:MaxMetaspaceSize=384m",
              "-Dfile.encoding=UTF-8", "-cp", cp(config["bootstrap"], outputs),
              "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler"]
    java = [config["jdk"]["javac"]["path"], "-J-Xmx512m", "-proc:none", "-encoding", "UTF-8"]
    libraries = config["classpaths"]
    options = config["compilerOptions"]
    java_app = [str(app_config)] + [r["path"] for r in app["normalJavaSourcePins"]]
    cli(config, "APP-KOTLIN", kotlin + [options["allowNoSources"], "-classpath", cp(libraries["appKotlin"], outputs),
                                         "-d", str(outputs["appKotlin"])] + options["appFlags"]
        + java_app + [r["path"] for r in app["selectedSources"]], env, lock)
    cli(config, "APP-JAVA", java + options["appJavaFlags"] + ["-classpath", cp(libraries["appJava"], outputs),
                                                              "-d", str(outputs["appJava"])] + java_app, env, lock)
    app_proof = compile_jar(outputs, config["resourceInterfaces"]["appRuntimeR"]["path"])
    require(len(snapshot(outputs["appKotlin"])) > 246, "Fresh full APP class tree unexpectedly small")
    app_proof.update(status="FRESH_DIRECT_CLI_APP_PROOF", source=config["inputs"]["app"],
                     runtimeR=config["resourceInterfaces"]["appRuntimeR"], oldAppJarUsed=False)
    app_proof_pin = emit("APP-CLASSDATA.json", app_proof)

    friends = [str(outputs["appJar"]), config["ui"]["jar"]["path"]]
    android_cp = cp(libraries["testKotlin"], outputs)
    require(all(android_cp.split(os.pathsep).count(friend) == 1 for friend in friends), "Fresh ordered friend union differs")
    java_test = [str(test_config)] + [r["path"] for r in test["javaSources"]]
    cli(config, "ANDROID-TEST-KOTLIN", kotlin + [options["allowNoSources"], "-classpath", android_cp,
        "-d", str(outputs["testKotlin"]), "-Xfriend-paths=" + ",".join(friends)] + options["testFlags"]
        + java_test + [r["path"] for r in test["kotlinSources"]], env, lock)
    cli(config, "ANDROID-TEST-JAVA", java + options["testJavaFlags"] + ["-classpath", cp(libraries["testJava"], outputs),
        "-d", str(outputs["testJava"])] + java_test, env, lock)

    test_files = snapshot(outputs["testKotlin"])
    require(any(r["relativePath"] == "META-INF/app.kotlin_module" for r in test_files),
            "Android TEST Kotlin module missing")
    by_name = {r["relativePath"]: r for r in test_files}
    owners = {item.split("#")[0] for item in test["selectors"]}
    for owner in owners:
        require(owner.replace(".", "/") + ".class" in by_name, f"Compiled Android owner missing: {owner}")
    test_java = snapshot(outputs["testJava"])
    require(len([r for r in test_java if r["relativePath"].endswith(".class")]) >= len(java_test),
            "Fresh Android Java closure missing")
    return dict(app=app_proof_pin, androidTest=emit("TEST-CLASSDATA.json", dict(
        status="FRESH_DIRECT_CLI_ANDROID_CLASS_BYTES", source=config["inputs"]["test"], friends=friends,
        kotlin=test_files, java=test_java, selectedMethods=test["selectors"], selectedMethodsExecuted=False,
        junitRegistrationQualified=False)))
