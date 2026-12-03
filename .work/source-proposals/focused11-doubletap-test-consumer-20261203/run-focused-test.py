#!/usr/bin/env python3
"""Run the reviewed ordinary Gradle command once, retaining TEST outputs by rename."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import signal
import subprocess
import sys
import time

PROPOSAL = Path(__file__).resolve().parent
BINDINGS = json.loads((PROPOSAL / 'BINDINGS.json').read_text())
PHASE = Path(BINDINGS['phase'])
CHECKOUT = Path(BINDINGS['checkout'])
APP = Path(BINDINGS['sharedAppBuild'])
ROOT = Path('/workspace/alldoc')
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
SAMPLER = ROOT / '.work/qualification/markdown-caret-r4-stable-compile-20261203/resource_telemetry.py'
QUARANTINE = PHASE / 'prior-test-outputs'
SOURCE = Path(BINDINGS['sourcePins']['path'])
ROTATION_PATHS = ('generated/source/buildConfig/androidTest/debug',
 'generated/ap_generated_sources/debugAndroidTest',
 'intermediates/built_in_kotlinc/debugAndroidTest',
 'intermediates/javac/debugAndroidTest',
 'kotlin/compileDebugAndroidTestKotlin',
 'tmp/compileDebugAndroidTestJavaWithJavac',
 'intermediates/desugar_graph/debugAndroidTest',
 'intermediates/dex/debugAndroidTest',
 'intermediates/dex_archive_input_jar_hashes/debugAndroidTest',
 'intermediates/dex_number_of_buckets_file/debugAndroidTest',
 'intermediates/external_file_lib_dex_archives/debugAndroidTest',
 'intermediates/external_libs_dex_archive/debugAndroidTest',
 'intermediates/external_libs_dex_archive_with_artifact_transforms/debugAndroidTest',
 'intermediates/global_synthetics_dex/debugAndroidTest',
 'intermediates/global_synthetics_external_lib/debugAndroidTest',
 'intermediates/global_synthetics_external_libs_artifact_transform/debugAndroidTest',
 'intermediates/global_synthetics_file_lib/debugAndroidTest',
 'intermediates/global_synthetics_mixed_scope/debugAndroidTest',
 'intermediates/global_synthetics_project/debugAndroidTest',
 'intermediates/global_synthetics_subproject/debugAndroidTest',
 'intermediates/mixed_scope_dex_archive/debugAndroidTest',
 'intermediates/project_dex_archive/debugAndroidTest',
 'intermediates/sub_project_dex_archive/debugAndroidTest',
 'intermediates/java_res_compressed_jar/debugAndroidTest',
 'intermediates/merged_java_res/debugAndroidTest',
 'intermediates/incremental/packageDebugAndroidTest',
 'intermediates/apk_ide_redirect_file/debugAndroidTest',
 'outputs/apk/androidTest/debug')
APP_SOURCE = json.loads(Path(BINDINGS['appSourcePins']['path']).read_text())
TEST_SOURCE = json.loads(SOURCE.read_text())
LIVE = list(BINDINGS['signedKeepers']) + list(BINDINGS['custodyGuards']) + [BINDINGS[key] for key in
    ('previousUnsignedTest', 'previousSignedTest', 'previousTestCloudClosure')] + [BINDINGS[key] for key in
    ('retainedApp', 'retainedAppMetadata', 'appRJar', 'appFrozenPair', 'sourcePins', 'selectors', 'sourceCouncil', 'appSourcePins', 'appScopedInputs')]
LIVE += [dict(path=row['target'], bytes=row['expected']['bytes'], sha256=row['expected']['sha256'])
         for row in APP_SOURCE['files']]
LIVE += [{key: row[key] for key in ('path', 'bytes', 'sha256')}
         for row in TEST_SOURCE['kotlinSources'] + TEST_SOURCE['javaSources'] +
         [TEST_SOURCE['manifest'], TEST_SOURCE['serviceRegistration']]]
LIVE += [dict(BINDINGS['retainedApp'], path=str(APP / 'outputs/apk/debug/app-arm64-v8a-debug-unsigned.apk')),
         dict(BINDINGS['retainedAppMetadata'], path=str(APP / 'outputs/apk/debug/output-metadata.json'))]
WATCH = [ROOT / name for name in (
    ".git/HEAD", ".git/index", "README.md", "docs/STATE.md", "docs/UI_REFERENCE.md",
    "app/src/main/assets/diagrams/viz-global.js", "native/render/QUALIFICATION.md",
    "app/src/main/java/app/smallthingz/alldoc/ui/ReaderUiTrace.kt",
    "scripts/native-ui-compile-trace.init.gradle",
)]


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def pin(path):
    path = Path(path)
    with path.open("rb") as stream:
        return dict(path=str(path), bytes=os.fstat(stream.fileno()).st_size,
                    sha256=hashlib.file_digest(stream, "sha256").hexdigest())


def emit(name, value):
    with (PHASE / name).open("x") as stream:
        json.dump(value, stream, indent=2)
        stream.write("\n")
    return pin(PHASE / name)


def active_gradle():
    active = []
    for proc in Path("/proc").iterdir():
        if not proc.name.isdigit():
            continue
        try:
            args = (proc / "cmdline").read_bytes().decode(errors="replace").split("\0")
        except (FileNotFoundError, ProcessLookupError, PermissionError):
            continue
        if Path(args[0]).name == "java" and any(
            token in arg for arg in args for token in ("org.gradle.", "GradleDaemon", "KotlinCompileDaemon", "kotlin.daemon")
        ):
            active.append(dict(pid=int(proc.name), argv=args))
    return active


def inventory(directory):
    rows = []
    for path in sorted(directory.rglob("*")):
        require(not path.is_symlink(), f"Unexpected generated symlink {path}")
        if path.is_file():
            info = path.stat()
            rows.append(dict(pin(path), relative=str(path.relative_to(directory)),
                             device=info.st_dev, inode=info.st_ino, mtimeNs=info.st_mtime_ns))
    return rows


def current_guards(validate=True):
    if validate:
        for row in LIVE:
            require(pin(row['path']) == row, f"Current artifact changed {row['path']}")
    rows = []
    for path in [*(Path(row['path']) for row in LIVE), *WATCH]:
        try:
            rows.append(pin(path))
        except OSError as error:
            rows.append(dict(path=str(path), error=str(error)))
    for name in BINDINGS['expectedAbsent']:
        absent = not os.path.lexists(name)
        if validate:
            require(absent, f'Archived historical raw path reappeared {name}')
        rows.append(dict(path=name, expectedAbsent=True, absent=absent))
    rows += inventory(Path(BINDINGS['mainClasses']))
    rows += inventory(APP / 'intermediates/javac/debug')
    rows += [pin(path) for path in sorted(Path(BINDINGS['projectedUi']).rglob('*')) if path.is_file()]
    return rows


def run(args):
    require(not any((PHASE / name).exists() for name in
                    ("LOCK.json", "START.json", "RESULT.json", "LOCK-RELEASED.json", "prior-test-outputs")),
            "This phase already contains an attempt")
    with LOCK.open("rb") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        PHASE.mkdir(mode=0o700)
        result = dict(status="GUARD_REFUSAL", exitCode=None)
        result_pin = None
        try:
            require(not active_gradle(), "Another Gradle or Kotlin JVM is active")
            acceptance_pin = pin(args.acceptance.resolve(strict=True))
            require(acceptance_pin['sha256'] == args.acceptance_sha256, 'Council receipt hash differs')
            acceptance = json.loads(Path(acceptance_pin['path']).read_text())
            require(acceptance['decision'] == 'ACCEPT' and acceptance['scope'] == 'focused11-test-only-assembly'
                    and acceptance['checkout'] == str(CHECKOUT) and acceptance['phase'] == str(PHASE),
                    'Require this exact focused11 operational acceptance')
            names = ('BINDINGS.json', 'ORDINARY-COMMAND.json', 'source-set.init.gradle',
                     'assemble-graph.init.gradle', 'run-focused-test.py', 'REVIEW-PACKET.md', 'LAUNCHER-HANDOFF.md')
            require(all(acceptance['sha256'].get(name) == pin(PROPOSAL / name)['sha256'] for name in names),
                    'Operational Council file pins differ')
            command_path = PROPOSAL / 'ORDINARY-COMMAND.json'
            command = json.loads(command_path.read_text())
            require(command['bindings'] == pin(PROPOSAL / 'BINDINGS.json')
                    and command['sourcePins'] == pin(SOURCE), 'Command bindings differ')
            require(pin(BINDINGS['sourceCouncil']['path']) == BINDINGS['sourceCouncil'], 'Source acceptance changed')
            require(pin(BINDINGS['appSourcePins']['path']) == BINDINGS['appSourcePins']
                    and pin(CHECKOUT / 'SCOPED-INPUTS.json') == BINDINGS['appScopedInputs'], 'Immutable f8 stage binding changed')
            argv, env = command['argv'], command['environment']
            result.update(appSourceCheckpoint=BINDINGS['appSourceCheckpoint'], appSourceTree=BINDINGS['appSourceTree'],
                          testSourceCheckpoint=BINDINGS['testSourceCheckpoint'], testSourceTree=BINDINGS['testSourceTree'])
            require(command['cwd'] == str(CHECKOUT) and argv[-1:] == [':app:assembleDebugAndroidTest'],
                    'Ordinary TEST command checkout or requested task differs')
            compile_dir = SAMPLER.parent
            producer = BINDINGS['uiProducer']
            producer_rows = {key: producer[key] for key in ('raw', 'outputs', 'result')}
            proof = runpy.run_path(str(compile_dir / 'native_ui_output_proof.py'))
            proof['verify_producer'].__globals__['DEST'] = Path(producer['logicalDestination'])
            nativeUiDestination = Path(producer['physicalDestination'])
            ui_digest = proof['verify_producer'](Path(producer['phase']), producer_rows, nativeUiDestination, pin)
            emit('LOCK.json', dict(pid=os.getpid(), nonblockingAcquired=True, acceptance=acceptance_pin))
            before = current_guards()
            emit("GUARDS-BEFORE.json", dict(inputs=before))
            require(Path("/sys/fs/cgroup/memory.max").read_text().strip() == "8589934592", "Expected fixed 8 GiB cgroup")
            rotation = []
            for relative in ROTATION_PATHS:
                path = APP / relative
                require(path.resolve() == path, f"Unexpected TEST output alias {path}")
                require(not path.exists() or path.is_dir(), f"Expected TEST output directory {path}")
                rotation.append(dict(path=str(path), quarantine=str(QUARANTINE / relative),
                                     present=path.exists(), files=inventory(path) if path.exists() else []))
            emit("TEST-OUTPUT-ROTATION-INTENT.json", dict(entries=rotation, reclaimedBytes=0))
            QUARANTINE.mkdir(mode=0o700)
            for entry in rotation:
                if entry["present"]:
                    quarantineDestination = Path(entry["quarantine"])
                    quarantineDestination.parent.mkdir(parents=True, exist_ok=True)
                    os.rename(entry["path"], quarantineDestination)
                require(not os.path.lexists(entry["path"]), "TEST output survived rotation")
            rotation_pin = emit("TEST-OUTPUT-ROTATION.json", dict(status="RENAMED_TEST_OUTPUTS", entries=rotation, reclaimedBytes=0))
            tmp = Path(env["TMPDIR"])
            require(tmp.parent == PHASE and tmp.resolve() == tmp, "Expected phase-local JVM temporary directory")
            tmp.mkdir(mode=0o700)
            started_ns = time.time_ns()
            emit("START.json", dict(pid=os.getpid(), argv=argv, environment=env, cwd=str(CHECKOUT),
                 command=pin(command_path), startedNs=started_ns, rotation=rotation_pin,
                 producer=producer_rows, nativeUiDestinationSha256=ui_digest, acceptance=acceptance_pin,
                 capacity=dict(rootFreeBytes=shutil.disk_usage(ROOT).free, ramFreeBytes=shutil.disk_usage(PHASE).free,
                               memoryCurrent=Path("/sys/fs/cgroup/memory.current").read_text().strip(), memoryMax=8589934592)))
            telemetry = runpy.run_path(str(SAMPLER))["ResourceTelemetry"]
            monotonic_start = time.monotonic()
            with (PHASE / "command.log").open("xb") as log, telemetry(CHECKOUT, PHASE) as resources:
                with subprocess.Popen(argv, cwd=CHECKOUT, env=env, stdout=log, stderr=subprocess.STDOUT,
                                      start_new_session=True, pass_fds=(lock.fileno(),)) as child:
                    def forward(signum, _frame):
                        if child.poll() is None:
                            try:
                                os.killpg(child.pid, signum)
                            except ProcessLookupError:
                                pass
                    handlers = {sig: signal.signal(sig, forward) for sig in (signal.SIGINT, signal.SIGTERM)}
                    try:
                        process = dict(pid=child.pid, session=os.getsid(child.pid), parentPid=os.getpid())
                        emit("PROCESS.json", process)
                        code = resources.wait(child)
                        result.update(exitCode=code, status='GRADLE_FAILURE' if code else 'ASSEMBLY_PROOF_FAILURE')
                        terminal = emit("ACTUAL-TERMINAL.json", dict(process, exitCode=code, seconds=time.monotonic() - monotonic_start))
                        resources.finish(child.pid, code)
                    finally:
                        for sig, handler in handlers.items():
                            signal.signal(sig, handler)
            after = current_guards(validate=False)
            emit("GUARDS-AFTER.json", dict(inputs=after, matches=after == before))
            require(after == before and not active_gradle(), "Guard or JVM closure differs")
            result.update(status="GRADLE_FAILURE", exitCode=code, terminal=terminal, rotation=rotation_pin)
            require(code == 0, f"Gradle exited {code}")
            lines = (PHASE / "command.log").read_text(errors="replace").splitlines()
            tasks = [":app:compileDebugAndroidTestKotlin", ":app:compileDebugAndroidTestJavaWithJavac",
                     ":app:generateDebugAndroidTestBuildConfig", ":app:dexBuilderDebugAndroidTest",
                     ":app:mergeProjectDexDebugAndroidTest", ":app:packageDebugAndroidTest"]
            outcomes = {task: [line for line in lines if line.split()[:3] == [">", "Task", task]]
                        for task in tasks + [":app:compileDebugKotlin", ":native-ui:compileDebugKotlin"]}
            for task in tasks:
                require(outcomes[task] == [f"> Task {task}"], f"Fresh task required {task}")
            require(outcomes[':app:compileDebugKotlin'] == ['> Task :app:compileDebugKotlin UP-TO-DATE'],
                    'APP Kotlin must reuse the actual frozen f8 classes')
            require(outcomes[':native-ui:compileDebugKotlin'] == ['> Task :native-ui:compileDebugKotlin SKIPPED'],
                    'UI Kotlin must report verified current R6 SKIPPED reuse')
            for task in (":app:assembleDebug", ":app:packageDebug"):
                require(not any(line.split()[:3] == [">", "Task", task] for line in lines), "APP packaging appeared")
            graph = json.loads((PHASE / "TASK-GRAPH.json").read_text())
            require(graph["allowed"] is True, "Graph refused the command")
            audits = {name: pin(PHASE / name) for name in
                      ("FOCUSED-SOURCES.json", "FOCUSED-KOTLIN-SOURCES.json", "FOCUSED-JAVA-SOURCES.json")}
            for name, row in audits.items():
                audit = json.loads(Path(row["path"]).read_text())
                require(audit["allowed"] is True and audit["sourcePinsSha256"] == pin(SOURCE)["sha256"], "Source audit differs")
            output = APP / "outputs/apk/androidTest/debug"
            apk, metadata = output / "app-debug-androidTest.apk", output / "output-metadata.json"
            meta = json.loads(metadata.read_text())
            require(meta["applicationId"] == "app.smallthingz.alldoc.test" and meta["variantName"] == "debugAndroidTest"
                    and len(meta["elements"]) == 1 and meta["elements"][0]["outputFile"] == apk.name
                    and meta["elements"][0]["filters"] == [], "Unexpected TEST output metadata")
            old_inodes = {(row["device"], row["inode"]) for entry in rotation for row in entry["files"]}
            for entry in rotation:
                if entry["present"]:
                    preserved = inventory(Path(entry["quarantine"]))
                    require([{k: v for k, v in row.items() if k != "path"} for row in preserved] ==
                            [{k: v for k, v in row.items() if k != "path"} for row in entry["files"]],
                            "Quarantined TEST output changed")
            fresh = inventory(APP / "intermediates/built_in_kotlinc/debugAndroidTest")
            fresh += inventory(APP / "intermediates/javac/debugAndroidTest")
            fresh += inventory(APP / "intermediates/project_dex_archive/debugAndroidTest")
            fresh += inventory(APP / "intermediates/dex/debugAndroidTest")
            fresh += [dict(pin(path), device=path.stat().st_dev, inode=path.stat().st_ino,
                           mtimeNs=path.stat().st_mtime_ns) for path in (apk, metadata)]
            require(any(row["path"].endswith(".dex") for row in fresh), "Fresh TEST DEX evidence missing")
            require(fresh and all((row["device"], row["inode"]) not in old_inodes for row in fresh), "TEST output reused a quarantined inode")
            freshness = emit("TEST-OUTPUT-FRESHNESS.json", dict(startedNs=started_ns, outputs=fresh, taskLines=outcomes, rotation=rotation_pin))
            require(shutil.disk_usage(PHASE).free > apk.stat().st_size + metadata.stat().st_size, "Insufficient capacity for TEST freeze")
            frozen = PHASE / "frozen-test"
            frozen.mkdir(mode=0o700)
            shutil.copyfile(apk, frozen / "test-unsigned.apk")
            shutil.copyfile(metadata, frozen / "test-output-metadata.json")
            require(pin(apk)["sha256"] == pin(frozen / "test-unsigned.apk")["sha256"] and
                    pin(metadata)["sha256"] == pin(frozen / "test-output-metadata.json")["sha256"], "TEST freeze copy differs")
            reuse_pin = pin(PHASE / 'NATIVE-UI-REUSE.json')
            reuse = json.loads(Path(reuse_pin['path']).read_text())
            require(reuse['allowed'] is True and reuse['producer'] == producer
                    and reuse['sourcePinsSha256'] == pin(SOURCE)['sha256'], 'Current UI reuse audit differs')
            require(proof['verify_producer'](Path(producer['phase']), producer_rows, nativeUiDestination, pin) == ui_digest,
                    'Current R6 UI producer changed during TEST assembly')
            ui_proof = emit('KOTLIN-INPUTS-REF.json', dict(task=':native-ui:compileDebugKotlin',
                outcome='SKIPPED_VERIFIED_CURRENT_R6_REUSE', producer=producer_rows,
                compileStore=producer['phase'], assemblyStore=str(PHASE), reuseAudit=reuse_pin,
                destinationSha256=ui_digest, focusedSourceClosure=pin(SOURCE),
                graph=pin(PHASE / 'TASK-GRAPH.json'), terminal=pin(PHASE / 'ACTUAL-TERMINAL.json'),
                guardsBefore=pin(PHASE / 'GUARDS-BEFORE.json'), guardsAfter=pin(PHASE / 'GUARDS-AFTER.json')))
            result.update(status="FOCUSED_TEST_ASSEMBLED", nativeUiProof=ui_proof, producer=producer_rows, taskLines=outcomes, focusedSourceClosure=pin(SOURCE),
                          sourceAudits=audits, freshness=freshness, guardsBefore=pin(PHASE / "GUARDS-BEFORE.json"),
                          guardsAfter=pin(PHASE / "GUARDS-AFTER.json"), graph=pin(PHASE / "TASK-GRAPH.json"),
                          app=BINDINGS['retainedApp'], test=pin(frozen / "test-unsigned.apk"), testMetadata=pin(frozen / "test-output-metadata.json"))
            complete = emit("COMPLETE.json", result)
        except Exception as error:
            result["error"] = f"{type(error).__name__}: {error}"
            if result["exitCode"] == 0:
                result["status"] = "ASSEMBLY_PROOF_FAILURE"
        finally:
            result_pin = emit("RESULT.json", result)
            frozen_pair = None
            if result["status"] == "FOCUSED_TEST_ASSEMBLED":
                frozen_pair = emit("FROZEN-PAIR.json", dict(appSourceCheckpoint=BINDINGS['appSourceCheckpoint'], appSourceTree=BINDINGS['appSourceTree'],
                    testSourceCheckpoint=BINDINGS['testSourceCheckpoint'], testSourceTree=BINDINGS['testSourceTree'],
                    app=result['app'], test=result['test'],
                    appMetadata=BINDINGS['retainedAppMetadata'], testMetadata=result["testMetadata"], focusedSourceClosure=pin(SOURCE),
                    assemblyResult=result_pin, assemblyComplete=complete, sourceAudits=audits,
                    rotation=rotation_pin, freshness=freshness, nativeUiProof=ui_proof,
                    archiveNativePins=BINDINGS['archiveNativePins'],
                    guardsBefore=result["guardsBefore"], guardsAfter=result["guardsAfter"]))
            fcntl.flock(lock, fcntl.LOCK_UN)
            emit("LOCK-RELEASED.json", dict(pid=os.getpid(), released=True, result=result_pin, frozenPair=frozen_pair))
        return 0 if result["status"] == "FOCUSED_TEST_ASSEMBLED" else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    sys.exit(run(parser.parse_args()))
