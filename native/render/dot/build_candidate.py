#!/usr/bin/env python3
"""Build the selected release-source DOT dependencies out of tree; never install or run them."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shlex
import shutil
import subprocess
import tarfile
import tempfile
import time
import urllib.request


ARCHIVES = (
    "plugin/dot_layout/.libs/libgvplugin_dot_layout.a",
    "plugin/core/.libs/libgvplugin_core.a",
    "lib/gvc/.libs/libgvc.a", "lib/pathplan/.libs/libpathplan.a",
    "lib/cgraph/.libs/libcgraph.a", "lib/cdt/.libs/libcdt.a",
    "lib/xdot/.libs/libxdot.a", "lib/util/.libs/libutil_C.a",
)
TARGETS = (
    (".", ("graphviz_version.h",)),
    ("lib/util", ("libutil_C.la",)), ("lib/cdt", ("libcdt.la",)),
    ("lib/xdot", ("libxdot.la",)),
    ("lib/cgraph", ("grammar.h", "scan.c")), ("lib/cgraph", ("libcgraph.la",)),
    ("lib/pathplan", ("libpathplan.la",)), ("lib/ortho", ("libortho_C.la",)),
    ("lib/common", ("colortbl.h", "entities.h", "htmlparse.h")),
    ("lib/common", ("libcommon_C.la",)), ("lib/pack", ("libpack_C.la",)),
    ("lib/label", ("liblabel_C.la",)), ("lib/gvc", ("libgvc.la",)),
    ("lib/dotgen", ("libdotgen_C.la",)),
    ("plugin/core", ("libgvplugin_core.la",)),
    ("plugin/dot_layout", ("libgvplugin_dot_layout.la",)),
)
DISABLED_LIBRARIES = (
    "devil", "webp", "poppler", "rsvg", "ghostscript", "pangocairo", "lasi",
    "freetype2", "gdk", "gdk-pixbuf", "gtk", "gtkgl", "gtkglext", "gts", "ann",
    "glade", "qt", "quartz", "gdiplus", "libgd", "glut", "smyrna", "sfdp",
    "digcola", "ipsepcola", "aalib",
)
DISABLED_BINDINGS = ("sharp", "d", "go", "guile", "java", "javascript", "lua",
                     "perl", "php", "python", "python3", "r", "ruby", "tcl")
WORKER_INPUTS = ("CMakeLists.txt", "dot_worker.cc", "dot_parse.c",
                 "graphviz_plugins.c", "build_candidate.py")
BASE_FLAGS = "-O2 -DNDEBUG -fPIC -fstack-protector-strong -ffunction-sections -fdata-sections -D_FORTIFY_SOURCE=2"


def digest_stream(stream):
    digest = hashlib.sha256()
    while block := stream.read(1024 * 1024):
        digest.update(block)
    return digest.hexdigest()


def file_identity(path):
    with path.open("rb") as stream:
        return {"bytes": path.stat().st_size, "sha256": digest_stream(stream)}


def verify_projection(source_root, component, extraction=None):
    """Compare the one existing extraction to its pinned archive without writing it."""
    pin = component["source"]
    archive = source_root / pin["file"]
    if file_identity(archive) != {"bytes": pin["bytes"], "sha256": pin["sha256"]}:
        raise RuntimeError("Source archive does not match existing closure: " + str(archive))
    directory = extraction or source_root / pin["file"].removesuffix(".tar.gz")
    if directory.is_symlink() or not directory.is_dir():
        raise RuntimeError("Source projection is not a directory: " + str(directory))
    expected = set()
    observed = []
    with tarfile.open(archive, "r:gz") as bundle:
        for member in bundle:
            name = PurePosixPath(member.name)
            if not name.parts or name.parts[0] != directory.name or ".." in name.parts:
                raise RuntimeError("Unexpected source archive member: " + member.name)
            relative = Path(*name.parts[1:])
            if relative == Path("."):
                continue
            destination = directory / relative
            expected.add(relative.as_posix())
            expected.update(parent.as_posix() for parent in relative.parents if parent != Path("."))
            if member.isdir():
                if destination.is_symlink() or not destination.is_dir():
                    raise RuntimeError("Source directory differs: " + str(destination))
                value = "directory"
            elif member.issym():
                if not destination.is_symlink() or os.readlink(destination) != member.linkname:
                    raise RuntimeError("Source link differs: " + str(destination))
                value = "link:" + member.linkname
            elif member.isfile() or member.islnk():
                if destination.is_symlink() or not destination.is_file():
                    raise RuntimeError("Source file differs: " + str(destination))
                with bundle.extractfile(member) as stream:
                    expected_hash = digest_stream(stream)
                actual = file_identity(destination)
                if actual["sha256"] != expected_hash:
                    raise RuntimeError("Source file differs: " + str(destination))
                if member.isfile() and (destination.stat().st_mode & 0o100) != (member.mode & 0o100):
                    raise RuntimeError("Source executable permission differs: " + str(destination))
                value = actual["sha256"]
            else:
                raise RuntimeError("Unsupported source member type: " + member.name)
            observed.append((relative.as_posix(), value,
                             None if member.isdir() else destination.lstat().st_mode & 0o777))
    actual_names = set()
    for parent, directories, files in os.walk(directory, followlinks=False):
        for name in directories + files:
            actual_names.add((Path(parent) / name).relative_to(directory).as_posix())
    if actual_names != expected:
        raise RuntimeError("Source extraction has missing/extra entries: " + str(directory))
    tree_hash = hashlib.sha256(json.dumps(sorted(observed), separators=(",", ":")).encode()).hexdigest()
    return {"directory": str(directory), "archive": str(archive), "archiveSha256": pin["sha256"],
            "treeSha256": tree_hash, "entries": len(expected)}


def materialize_sources(source_root, selected, offline=False):
    """Reuse one pinned projection, fetching/extracting only missing inputs."""
    source_root.mkdir(parents=True, exist_ok=True)
    observed = {}
    with (source_root / ".dot-sources.lock").open("a") as source_lock:
        fcntl.flock(source_lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        for component_id, component in selected.items():
            pin = component["source"]
            filename = pin["file"]
            if Path(filename).name != filename or not filename.endswith(".tar.gz"):
                raise RuntimeError("Invalid pinned archive filename")
            archive = source_root / filename
            expected = {"sha256": pin["sha256"], "bytes": pin["bytes"]}
            if archive.exists() or archive.is_symlink():
                if archive.is_symlink() or not archive.is_file() or file_identity(archive) != expected:
                    raise RuntimeError("Existing source archive differs: " + str(archive))
            else:
                if offline:
                    raise RuntimeError("Pinned source archive is missing in offline mode: " + str(archive))
                if not pin["url"].startswith("https://"):
                    raise RuntimeError("Pinned source URL must use HTTPS")
                temporary = None
                try:
                    with tempfile.NamedTemporaryFile(prefix=".dot-download-", dir=source_root, delete=False) as output:
                        temporary = Path(output.name)
                        count = 0
                        with urllib.request.urlopen(pin["url"], timeout=60) as response:
                            while block := response.read(1024 * 1024):
                                count += len(block)
                                if count > pin["bytes"]:
                                    raise RuntimeError("Source download exceeds its pinned size")
                                output.write(block)
                        output.flush()
                        os.fsync(output.fileno())
                    if file_identity(temporary) != expected:
                        raise RuntimeError("Downloaded source archive does not match its pin")
                    # Link publishes exclusively; never replace an existing archive.
                    os.link(temporary, archive)
                finally:
                    if temporary is not None:
                        temporary.unlink(missing_ok=True)
            directory = source_root / filename.removesuffix(".tar.gz")
            if not directory.exists() and not directory.is_symlink():
                with tempfile.TemporaryDirectory(prefix=".dot-extract-", dir=source_root) as staging:
                    staging = Path(staging)
                    with tarfile.open(archive, "r:gz") as bundle:
                        for member in bundle.getmembers():
                            name = PurePosixPath(member.name)
                            if not name.parts or name.parts[0] != directory.name or ".." in name.parts:
                                raise RuntimeError("Unexpected source archive member: " + member.name)
                        bundle.extractall(staging, filter="data")
                    extracted = staging / directory.name
                    verify_projection(source_root, component, extraction=extracted)
                    if directory.exists() or directory.is_symlink():
                        raise RuntimeError("Source destination appeared during materialization")
                    extracted.rename(directory)
            observed[component_id] = verify_projection(source_root, component)
    return observed


def cmake_cache(cache):
    values = {}
    for line in cache.read_text().splitlines():
        if line and not line.startswith(("#", "//")) and ":" in line and "=" in line:
            key, value = line.split("=", 1)
            values[key.split(":", 1)[0]] = value
    return values


def select_source_root(requested, repo, output, selected):
    if requested is not None:
        return requested.resolve(), "explicit"
    build = output / "expat"
    cache = build / "CMakeCache.txt"
    if cache.exists():
        values = cmake_cache(cache)
        source = values.get("CMAKE_HOME_DIRECTORY")
        expected_name = selected["Expat-2.8.5"]["source"]["file"].removesuffix(".tar.gz")
        if (not source or Path(source).name != expected_name or
                Path(values.get("CMAKE_CACHEFILE_DIR", "")).resolve() != build):
            raise RuntimeError("Existing Expat source configuration needs explicit reconciliation")
        # This exact current cache location is verified against the archive pins below.
        return Path(source).resolve().parent, "existing-expat-configuration"
    return repo / "build/native/render/sources", "default"


def worker_relocation(repo, source, build, receipt, configuration):
    """Refresh only the recognized historical worker's CMake source identity."""
    cache = build / "CMakeCache.txt"
    if not cache.exists():
        return []
    values = cmake_cache(cache)
    cached_source = values.get("CMAKE_HOME_DIRECTORY")
    if cached_source and Path(cached_source).resolve() == source:
        return []
    legacy = repo / ".tmp/native-substitution-20261117/dot-native"
    if (source != repo / "native/render/dot" or not cached_source or
            Path(cached_source).resolve() != legacy or
            values.get("CMAKE_PROJECT_NAME") != "AllDocDotCandidate" or
            Path(values.get("CMAKE_CACHEFILE_DIR", "")).resolve() != build):
        raise RuntimeError("Unrecognized CMake worker source relocation; preserve and reconcile its existing configuration")
    for key, expected in configuration.items():
        actual = values.get(key)
        matches = (actual is not None and Path(actual).resolve() == expected.resolve()
                   if isinstance(expected, Path) else actual == expected)
        if not matches:
            raise RuntimeError("CMake worker promotion would change its selected configuration: " + key)
    preserved = build.parent / "worker-source-promotion-original"
    preserved.mkdir(exist_ok=True)
    files = [cache]
    for filename in ("CMakeSystem.cmake", "CMakeCCompiler.cmake", "CMakeCXXCompiler.cmake"):
        files.extend(sorted((build / "CMakeFiles").glob("*/" + filename)))
    records = []
    for original in files:
        relative = original.relative_to(build)
        saved = preserved / relative
        expected = file_identity(original)
        saved.parent.mkdir(parents=True, exist_ok=True)
        if saved.exists():
            if file_identity(saved) != expected:
                raise RuntimeError("Prior CMake relocation evidence differs: " + str(saved))
        else:
            with original.open("rb") as input_file, saved.open("xb") as output_file:
                shutil.copyfileobj(input_file, output_file)
            if file_identity(saved) != expected:
                raise RuntimeError("Preserved CMake metadata differs: " + str(saved))
        records.append({"path": str(original), "preserved": str(saved), **expected})
    receipt["workerSourceRelocation"] = {
        "from": cached_source, "to": str(source), "buildDirectory": str(build),
        "method": "one-time worker-only CMake --fresh", "preserved": records,
        "verifiedConfiguration": {key: str(value) for key, value in configuration.items()},
        "limit": "Regenerates worker metadata/objects; sibling Graphviz/Expat outputs are retained.",
    }
    return ["--fresh"]


def resolve_tool(value):
    found = shutil.which(value)
    if not found:
        raise RuntimeError("Required tool is unavailable: " + value)
    # NDK target wrappers can derive the target from argv[0]; keep their invocation name.
    return str(Path(found).absolute())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("target", choices=("host", "arm64-v8a", "x86_64"))
    parser.add_argument("--repo-root", required=True, type=Path)
    parser.add_argument("--source-root", type=Path, help="One shared archive/projection cache; defaults to build/native/render/sources")
    parser.add_argument("--output", type=Path, help="Defaults to existing build/native/dot-candidate")
    parser.add_argument("--cmake", default="cmake", help="CMake >=3.24 executable; resolved from PATH by default")
    parser.add_argument("--offline", action="store_true", help="Reuse existing pinned archives only; do not download")
    parser.add_argument("--font-include", type=Path, help="Defaults to native/render/core/include")
    parser.add_argument("--worker-source", type=Path, default=Path(__file__).resolve().parent)
    parser.add_argument("--ndk", type=Path, default=Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or Path.home()/".android/sdk")/"ndk/30.0.16248370")
    parser.add_argument("--jobs", type=int, default=None)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--evaluation-executable", action="store_true", help="Build the unmanaged evaluation worker; never execute it")
    modes.add_argument("--managed-font-fixture", action="store_true", help="Build the explicit fake-font fixture; never execute it")
    args = parser.parse_args()
    if args.jobs is not None and args.jobs <= 0:
        parser.error("jobs must be positive")
    repo = args.repo_root.resolve(strict=True)
    worker = args.worker_source.resolve(strict=True)
    output = (args.output or repo / "build/native/dot-candidate").resolve() / args.target
    closure_path = repo / "third_party/diagram-source-closure.json"
    closure = json.loads(closure_path.read_text())
    selected = {item["id"]: item for item in closure["components"]
                if item["id"] in ("Graphviz-16.1.0", "Expat-2.8.5")}
    if len(selected) != 2:
        raise RuntimeError("Existing diagram source closure lacks the selected releases")
    sources, source_selection = select_source_root(args.source_root, repo, output, selected)
    managed = not args.evaluation_executable
    font_include = (args.font_include or repo / "native/render/core/include").resolve(strict=managed)
    worker_inputs = list(WORKER_INPUTS)
    if managed:
        worker_inputs.append("graphviz_font_shim.c")
    if args.evaluation_executable:
        worker_inputs.append("dot_main.cc")
    if args.managed_font_fixture:
        worker_inputs.append("graphviz_font_shim_fixture.c")
    def worker_identities():
        identities = {name: file_identity(worker / name) for name in worker_inputs}
        if managed:
            for key, filename in (("fontAbi", "alldoc_diagram_fonts.h"), ("selectionAbi", "alldoc_dot_selection.h")):
                header = font_include / filename
                identities[key] = {"path": str(header), **file_identity(header)}
        return identities
    if not output.is_relative_to(repo / "build") or output.is_relative_to(sources) or output.is_relative_to(worker):
        parser.error("output must be under checkout build and outside all sources")
    output.mkdir(parents=True, exist_ok=True)
    with (output / "build.lock").open("a") as owned_lock:
        fcntl.flock(owned_lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        receipt = {"target": args.target, "status": "preparing", "started": time.time(), "commands": [],
                   "sourceClosure": file_identity(closure_path), "workerExecuted": False,
                   "androidRuntimeQualified": False, "optionalJobs": args.jobs, "configuration": "Release",
                   "managedFonts": managed, "managedFontFixture": args.managed_font_fixture,
                   "evaluationExecutable": args.evaluation_executable, "sourceRoot": str(sources),
                   "sourceSelection": source_selection}
        def persist():
            temporary = output / "build-current.json.new"
            temporary.write_text(json.dumps(receipt, indent=2) + "\n")
            temporary.replace(output / "build-current.json")
        def event(value):
            with (output / "build-events.jsonl").open("a") as journal:
                journal.write(json.dumps(value, separators=(",", ":")) + "\n")
                journal.flush()
            persist()
        def run(command, cwd, env):
            item = {"argv": [str(arg) for arg in command], "cwd": str(cwd), "started": time.time()}
            receipt["commands"].append(item)
            event({"event": "dispatch", **item})
            print("STAGE " + " ".join(item["argv"]), flush=True)
            result = subprocess.run(item["argv"], cwd=cwd, env=env)
            item.update(exitCode=result.returncode, finished=time.time())
            event({"event": "returned", **item})
            if result.returncode:
                raise subprocess.CalledProcessError(result.returncode, item["argv"])
        failures = []
        before = None
        try:
            before = materialize_sources(sources, selected, offline=args.offline)
            receipt["sourcesBefore"] = before
            receipt["workerSourcesBefore"] = worker_identities()
            env = os.environ.copy()
            cc = cxx = None
            cmake_target = []
            configure_target = []
            migration_configuration = {"CMAKE_BUILD_TYPE": "Release"}
            if args.target != "host":
                ndk = args.ndk.resolve(strict=True)
                properties = (ndk / "source.properties").read_text()
                revision = re.search(r"^Pkg.Revision\s*=\s*(\S+)", properties, re.M)
                if not revision or not revision[1].startswith("30."):
                    raise RuntimeError("The selected Android producer requires NDK 30")
                tools = ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin"
                triple = "aarch64-linux-android" if args.target == "arm64-v8a" else "x86_64-linux-android"
                cc = resolve_tool(str(tools / (triple + "28-clang")))
                cxx = resolve_tool(str(tools / (triple + "28-clang++")))
                env.update(AR=resolve_tool(str(tools / "llvm-ar")), RANLIB=resolve_tool(str(tools / "llvm-ranlib")),
                           NM=resolve_tool(str(tools / "llvm-nm")), STRIP=resolve_tool(str(tools / "llvm-strip")))
                cmake_target = ["-DCMAKE_TOOLCHAIN_FILE=" + str(ndk / "build/cmake/android.toolchain.cmake"),
                                "-DANDROID_ABI=" + args.target, "-DANDROID_PLATFORM=android-28", "-DANDROID_STL=c++_static"]
                migration_configuration.update(
                    CMAKE_TOOLCHAIN_FILE=ndk / "build/cmake/android.toolchain.cmake",
                    ANDROID_ABI=args.target, ANDROID_PLATFORM="android-28", ANDROID_STL="c++_static")
                configure_target = ["--host=" + triple]
                receipt["androidToolchain"] = {"ndk": str(ndk), "revision": revision[1], "api": 28,
                                               "properties": file_identity(ndk / "source.properties")}
            else:
                cc = resolve_tool(env.get("CC", "cc"))
                cxx = resolve_tool(env.get("CXX", "c++"))
                migration_configuration.update(CMAKE_C_COMPILER=Path(cc), CMAKE_CXX_COMPILER=Path(cxx))
            env.update(CC=cc, CXX=cxx, PKG_CONFIG="false")
            for name in ("CFLAGS", "CXXFLAGS"):
                env[name] = BASE_FLAGS + (" " + env[name] if env.get(name) else "")
            receipt["compileEnvironment"] = {name: env.get(name) for name in ("CC", "CXX", "CFLAGS", "CXXFLAGS", "CPPFLAGS", "LDFLAGS", "AR", "RANLIB", "NM", "PKG_CONFIG")}
            gv_source = Path(before["Graphviz-16.1.0"]["directory"])
            expat_source = Path(before["Expat-2.8.5"]["directory"])
            expat_build, gv_build, worker_build = (output / name for name in ("expat", "graphviz", "worker"))
            for directory in (expat_build, gv_build, worker_build):
                directory.mkdir(exist_ok=True)
            relocation = worker_relocation(repo, worker, worker_build, receipt, migration_configuration)
            cmake = resolve_tool(args.cmake)
            make = resolve_tool("make")
            # Defaults retain caller/toolchain parallelism; only an explicit --jobs adds an override.
            cmake_jobs = ["--parallel", str(args.jobs)] if args.jobs is not None else []
            make_jobs = ["-j", str(args.jobs)] if args.jobs is not None else []
            common_cmake = ["-DCMAKE_BUILD_TYPE=Release", "-DCMAKE_POSITION_INDEPENDENT_CODE=ON",
                            "-DCMAKE_C_FLAGS_RELEASE=-O2 -DNDEBUG", "-DCMAKE_CXX_FLAGS_RELEASE=-O2 -DNDEBUG"] + cmake_target
            # Android's toolchain owns its canonical clang paths and target; wrappers remain for Autotools.
            if args.target == "host":
                common_cmake += ["-DCMAKE_C_COMPILER=" + cc, "-DCMAKE_CXX_COMPILER=" + cxx]
            run([cmake, "-S", expat_source, "-B", expat_build, *common_cmake,
                 "-DCMAKE_ARCHIVE_OUTPUT_DIRECTORY=" + str(expat_build),
                 "-DCMAKE_ARCHIVE_OUTPUT_DIRECTORY_RELEASE=" + str(expat_build),
                 "-DEXPAT_SHARED_LIBS=OFF", "-DEXPAT_BUILD_TOOLS=OFF", "-DEXPAT_BUILD_EXAMPLES=OFF",
                 "-DEXPAT_BUILD_TESTS=OFF", "-DEXPAT_BUILD_DOCS=OFF", "-DEXPAT_BUILD_FUZZERS=OFF",
                 "-DEXPAT_BUILD_PKGCONFIG=OFF", "-DEXPAT_ENABLE_INSTALL=OFF", "-DEXPAT_CHAR_TYPE=char"], repo, env)
            run([cmake, "--build", expat_build, "--config", "Release", "--target", "expat", *cmake_jobs], repo, env)
            expat_archive = expat_build / "libexpat.a"
            if not expat_archive.is_file():
                raise RuntimeError("Selected Expat static archive is absent")
            env["EXPAT_CFLAGS"] = "-I" + shlex.quote(str(expat_source / "lib")) + " -I" + shlex.quote(str(expat_build))
            # A raw .a here becomes a nested libtool archive member; keep Expat a link dependency.
            env["EXPAT_LIBS"] = "-L" + shlex.quote(str(expat_build)) + " -lexpat"
            receipt["expatEnvironment"] = {name: env[name] for name in ("EXPAT_CFLAGS", "EXPAT_LIBS")}
            if configure_target:
                build_triplet = subprocess.check_output(["sh", str(gv_source / "config/config.guess")], cwd=gv_build, text=True).strip()
                configure_target.append("--build=" + build_triplet)
                receipt["configureBuildTriplet"] = build_triplet
            run(["sh", gv_source / "configure", "--enable-static", "--disable-shared", "--with-pic",
                 "--disable-ltdl", "--disable-swig", "--disable-man-pdfs", "--without-demos", "--without-x",
                 "--with-expat=yes", "--with-ortho=yes", *configure_target,
                 *("--disable-" + name for name in DISABLED_BINDINGS),
                 *("--without-" + name for name in DISABLED_LIBRARIES)], gv_build, env)
            config = (gv_build / "config.h").read_text()
            for feature in ("HAVE_EXPAT", "ORTHO"):
                if not re.search(r"^\s*#\s*define\s+" + feature + r"\s+1\b", config, re.M):
                    raise RuntimeError("Graphviz configuration did not enable " + feature)
            if re.search(r"^\s*#\s*define\s+ENABLE_LTDL\b", config, re.M):
                raise RuntimeError("Unexpected demand-loaded Graphviz plugins")
            receipt["graphvizConfig"] = {**file_identity(gv_build / "config.h"),
                "zlib": bool(re.search(r"^\s*#\s*define\s+HAVE_LIBZ\s+1\b", config, re.M))}
            # Reconfigured linker flags must relink these two cached archives, preserving objects.
            makefile_link_dependencies = {
                "libcommon_C.la": "EXTRA_libcommon_C_la_DEPENDENCIES=Makefile",
                "libgvc.la": "EXTRA_libgvc_la_DEPENDENCIES=Makefile",
            }
            for directory, targets in TARGETS:
                link_dependencies = [makefile_link_dependencies[target] for target in targets
                                     if target in makefile_link_dependencies]
                run([make, "-C", gv_build / directory, *make_jobs, *link_dependencies, *targets], repo, env)
            receipt["staticArchives"] = {name: file_identity(gv_build / name) for name in ARCHIVES}
            receipt["staticArchives"]["expat/libexpat.a"] = file_identity(expat_archive)
            receipt["requiredFinalLink"] = {
                "options": ["-Wl,--wrap=gv_fopen"],
                "rescanArchivesInOrder": [str(gv_build / name) for name in ARCHIVES],
                "followingLibraries": [str(expat_archive), "m"] + (["z"] if receipt["graphvizConfig"]["zlib"] else []),
                "followingLibrariesScope": "Graphviz/Expat additions, not the complete C++ toolchain runtime closure.",
                "cxxLinkDriver": cxx,
                "cxxRuntimeContract": "C++17 with the same target/compiler runtime; Android uses the selected NDK 30/API 28 c++_static configuration. An external C/Cargo final-link owner must supply the matching C++/ABI runtime and verify its actual support-library closure; do not infer it from this archive list.",
                "condition": "CMake INTERFACE options do not travel inside the backend archive. Every other final-link owner, including Cargo, must forward the wrap/rescan/platform-library contract and audit the actual final ELF. Backend-only output does not prove file-policy enforcement.",
                "finalElfAudited": False,
            }
            target = ("alldoc_dot_candidate" if args.evaluation_executable else
                      "alldoc_dot_font_fixture" if args.managed_font_fixture else "alldoc_dot_backend")
            link_map = worker_build / (target + ".map")
            run([cmake, *relocation, "-S", worker, "-B", worker_build, *common_cmake,
                 "-DCMAKE_ARCHIVE_OUTPUT_DIRECTORY=" + str(worker_build),
                 "-DCMAKE_ARCHIVE_OUTPUT_DIRECTORY_RELEASE=" + str(worker_build),
                 "-DCMAKE_RUNTIME_OUTPUT_DIRECTORY=" + str(worker_build),
                 "-DCMAKE_RUNTIME_OUTPUT_DIRECTORY_RELEASE=" + str(worker_build),
                 "-DALLDOC_GRAPHVIZ_SOURCE=" + str(gv_source), "-DALLDOC_GRAPHVIZ_BUILD=" + str(gv_build),
                 "-DEXPAT_LIBRARY=" + str(expat_archive), "-DEXPAT_INCLUDE_DIR=" + str(expat_source / "lib"),
                 "-DCMAKE_EXPORT_COMPILE_COMMANDS=ON", "-DCMAKE_EXE_LINKER_FLAGS=" + env.get("LDFLAGS", "") + " -Wl,-Map," + shlex.quote(str(link_map)),
                 "-DALLDOC_DOT_EVALUATION_EXECUTABLE=" + ("ON" if args.evaluation_executable else "OFF"),
                 "-DALLDOC_DOT_MANAGED_FONTS=" + ("ON" if managed else "OFF"),
                 "-DALLDOC_DOT_MANAGED_FONT_FIXTURE=" + ("ON" if args.managed_font_fixture else "OFF"),
                 "-DALLDOC_DIAGRAM_FONT_INCLUDE_DIR=" + (str(font_include) if managed else "")], repo, env)
            run([cmake, "--build", worker_build, "--config", "Release", "--target", target, *cmake_jobs], repo, env)
            artifact = worker_build / (target if args.evaluation_executable or args.managed_font_fixture else "liballdoc_dot_backend.a")
            receipt["artifact"] = {"path": str(artifact), **file_identity(artifact)}
            if args.evaluation_executable or args.managed_font_fixture:
                readelf = resolve_tool(str(tools / "llvm-readelf")) if args.target != "host" else resolve_tool("readelf")
                nm = env.get("NM") or resolve_tool("nm")
                for name, command in (("elf-dynamic.txt", [readelf, "--dynamic", str(artifact)]),
                                      ("elf-symbols.txt", [readelf, "--wide", "--symbols", str(artifact)]),
                                      ("elf-undefined.txt", [nm, "--undefined-only", str(artifact)])):
                    result = subprocess.run(command, cwd=repo, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=True)
                    (worker_build / name).write_bytes(result.stdout)
                symbols = (worker_build / "elf-symbols.txt").read_text()
                wrapper_rows = [line.split() for line in symbols.splitlines()
                                if line.split() and line.split()[-1] == "__wrap_gv_fopen"]
                if not any(len(row) >= 8 and row[-2] != "UND" for row in wrapper_rows):
                    raise RuntimeError("Final ELF is missing a defined document-file wrapper")
                receipt["linkMap"] = file_identity(link_map)
                receipt["elfInspection"] = {name: file_identity(worker_build / name) for name in
                    ("elf-dynamic.txt", "elf-symbols.txt", "elf-undefined.txt")}
                receipt["elfInspectionLimit"] = "Saved NEEDED/undefined-symbol evidence requires native review; dynamic platform imports are not proof of a static-all-code ELF. No worker execution."
        except BaseException as failure:
            failures.append(failure)
        finally:
            if before is not None:
                try:
                    after = {name: verify_projection(sources, item) for name, item in selected.items()}
                    receipt["sourcesAfter"] = after
                    if before != after:
                        raise RuntimeError("The producer modified an upstream source projection")
                    worker_after = worker_identities()
                    if ("workerSourcesBefore" in receipt and worker_after != receipt["workerSourcesBefore"]) or file_identity(closure_path) != receipt["sourceClosure"]:
                        raise RuntimeError("Producer inputs changed during build")
                except BaseException as failure:
                    failures.append(failure)
            receipt.update(status="failed" if failures else "built-unexecuted", finished=time.time(),
                           failures=[repr(failure) for failure in failures])
            event({"event": "terminal", "status": receipt["status"], "finished": receipt["finished"], "failures": receipt["failures"]})
        if failures:
            raise BaseExceptionGroup("DOT candidate build failed", failures)
        print(json.dumps({"status": receipt["status"], "artifact": receipt["artifact"],
                          "receipt": str(output / "build-current.json")}), flush=True)


if __name__ == "__main__":
    main()
