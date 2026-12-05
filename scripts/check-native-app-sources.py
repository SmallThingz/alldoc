#!/usr/bin/env python3
"""Check the AllDoc migration source contract, without Cargo, Gradle or an SDK.

This is a regression check of known source forms, not a Rust/Gradle interpreter.
Review changes to the supported production inputs rather than silently skipping them.
"""
import argparse
import os
import re
import subprocess
import sys
import tomllib
from pathlib import Path
from xml.etree import ElementTree as ET

APP = Path("native/alldoc-app")
# Only published revisions reviewed for the app/alldoc reader API belong here.
READER_COMPONENTS = {"dd565e1e4b927cf0ec7577df4e72607683995698",
                     "99e29f6abbd73380ed12cf83837d2df0424e85f8",
                     "92ef5733eaaaa13c69f8c469cad8b56dfbec1e73",
                     "c5b9fe2d44b43baf2ab8617da9b8995d024e73c9"}
APPROVED_COMPONENTS = READER_COMPONENTS | {"79845aa500d2e0a210350aa23eb3fdef0a3d62d3",
                       "93fd412dfa1133f3abae1a14ac665e583b940999",
                       "55e3bf3ae0964b550bdaeb52cd78b57d39285359"}
CORE_URL = "https://github.com/SmallThingz/native-ui.git"
COMP_URL = "https://github.com/SmallThingz/native-ui-components.git"
LINK = Path("third_party/native-ui-rust")
ANDROID = "{http://schemas.android.com/apk/res/android}"
MAIN = Path("android/src/main/AndroidManifest.xml")
FOREIGN = set(".kt .kts .java .aidl .smali .c .cc .cpp .cxx .h .hpp .s .class .dex .so .jar .aar .apk".split())
JNI = re.compile(r"\b(?:jni(?:_sys)?|jni_(?:str|sig)|JNIEnv|JavaVM|JNI_On\w+|Java_\w+|RegisterNatives|JNINativeMethod)\b")


class PolicyError(ValueError):
    pass


def need(ok, message):
    if not ok:
        raise PolicyError(message)


def read(path):
    return path.read_text(encoding="utf-8")


def git(root, *args):
    return subprocess.run(["git", "-C", root, *args], check=True, text=True,
                          env={**os.environ, "GIT_NO_LAZY_FETCH": "1"},
                          stdout=subprocess.PIPE).stdout.strip()


def target_files(app):
    """Generated directories are excluded only at their known output locations."""
    skip = {app / "target", app / "android/build", app / "android/.gradle"}

    def visit(folder):
        for path in sorted(folder.iterdir()):
            if path in skip:
                continue
            need(not path.is_symlink(), f"unreviewed source symlink: {path}")
            if path.is_dir():
                yield from visit(path)
            else:
                yield path
    return visit(app)


def package_edges(manifest):
    return [(k, v if isinstance(v, dict) else {"version": v})
            for k, v in manifest.get("dependencies", {}).items()]


def pins(root, app, m, tree, expected_core=None, expected_components=None):
    edges = package_edges(m)
    need(not any(k in m for k in ("target", "replace", "build-dependencies"))
         and not m.get("features") and not m.get("workspace", {}).get("members"),
         "review new target/feature/build/workspace edges; static policy covers unconditional dependencies")
    aliases = {}
    for pkg in ("native-ui", "smallthingz-native-ui"):
        found = [(k, v) for k, v in edges if v.get("package", k) == pkg]
        need(len(found) == 1, f"require exactly one normal dependency on {pkg}")
        k, dep = found[0]
        aliases[pkg] = k.replace("-", "_")
        need(not dep.get("optional") and not dep.get("workspace") and not ({"tag", "branch"} & dep.keys()),
             f"{pkg} must be an unconditional pinned production dependency")
        if pkg == "smallthingz-native-ui":
            need(dep.get("git") == COMP_URL and dep.get("rev") in APPROVED_COMPONENTS and expected_components in (None, dep["rev"]) and "path" not in dep,
                 "wrong components production origin/revision")
            print(f"Components pin: {dep['rev']}")
            features = set(dep.get("features", []))
            need(not features.intersection({"alldoc-pdf", "saf-document", "rust-settings-toggle"}), "unreviewed ordinary Android adapter profile")
            need("alldoc-reader" not in features or dep["rev"] in READER_COMPONENTS,
                 "alldoc-reader requires a reviewed reader-capable Components pin")
        else:
            core = dep
    patches = m.get("patch", {})
    for source, values in patches.items():
        for key, value in values.items():
            name = value.get("package", key) if isinstance(value, dict) else key
            need(name != "smallthingz-native-ui" and
                 (name not in ("native-ui", "skia-rs-core") or source == CORE_URL),
                 f"unexpected {name} source replacement in {source}")

    need(tree is None or tree == "HEAD" or re.fullmatch("[a-f0-9]{40}", tree), "use HEAD or a full local checkpoint")
    record = git(root, "ls-tree", tree, "--", str(LINK)) if tree else ""
    pin = re.fullmatch(rf"160000 commit ([0-9a-f]{{40}})\t{re.escape(str(LINK))}", record)
    revision = pin[1] if pin else expected_core
    need(revision and re.fullmatch("[a-f0-9]{40}", revision) and expected_core in (None, revision),
         f"{tree}: missing or inconsistent core pin; direct git requires a coordinator pin")
    for path, label in ((app / "Cargo.toml", "SmallThingz/native-ui at "),
                        (app / "android/build.gradle", "output of native-ui ")):
        if path.exists():
            for annotated in re.findall(re.escape(label) + r"([a-f0-9]{40})\b", read(path)):
                need(annotated == revision, f"{path}: documented producer pin {annotated} differs from {revision}")
    print(f"Core pin: {revision} ({tree if pin else 'explicit expectation'})")
    if "path" in core:
        location = root / LINK
        expected = location / "crates/native-ui"
        need("git" not in core and (app / core["path"]).resolve() == expected,
             "core path must use the reproducible AllDoc gitlink")
        need(tree is None or pin, f"{tree}: no committed core gitlink")
        if location.exists() and any(location.iterdir()):
            need((location / ".git").exists() and git(location, "rev-parse", "HEAD") == revision
                 and not git(location, "status", "--porcelain", "--untracked-files=normal", "--ignore-submodules=all"),
                 f"core checkout does not match clean gitlink {revision}")
        else:
            print("Core checkout not materialized: declaration only.")
        key = f"submodule.{LINK}"
        for option, value in (("url", CORE_URL), ("path", str(LINK))):
            need((tree is None or git(root, "config", "--blob", f"{tree}:.gitmodules", "--get", f"{key}.{option}") == value)
                 and git(root, "config", "--file", ".gitmodules", "--get", f"{key}.{option}") == value,
                 f".gitmodules differs from expected {LINK} {option}")
        def same_patch(package, directory):
            p = patches.get(CORE_URL, {}).get(package, {})
            return isinstance(p, dict) and set(p) == {"path"} and (app / p["path"]).resolve() == directory
        need(same_patch("native-ui", expected), "components core patch must point to the same gitlink crate")
        macros = patches.get("crates-io", {}).get("jni-macros", {})
        need(isinstance(macros, dict) and set(macros) == {"path"} and
             (app / macros["path"]).resolve() == location / "third_party/jni-macros",
             "jni-macros patch must use the same core gitlink")
        if features & {"material-button", "inspection-action-surface", "skia-rs-core"}:
            need(same_patch("skia-rs-core", location / "crates/skia-rs-core"), "skia-rs-core needs same gitlink")
    else:
        need(core.get("git") == CORE_URL and core.get("rev") == revision and not patches.get(CORE_URL),
             "wrong direct core source/revision")
        independent = {"mail", "mail-inbox-row", "reverb", "mail-composer", "mail-notifications",
                       "mail-reader-actions", "mail-reader-header", "mail-server-form"}
        need(features <= independent, "components features may activate the older core; use the single-gitlink patch")

    for key, dep in edges:
        pkg = dep.get("package", key)
        need(not re.search(r"(^|[-_])jni($|[-_])", pkg, re.I), f"app-owned JNI dependency: {key} ({pkg})")
        if "path" in dep and pkg != "native-ui":
            allowed = {"alldoc": root / "native/documents", "alldoc_render": root / "native/render/core"}
            need((app / dep["path"]).resolve() == allowed.get(pkg), f"unreviewed local source root for {pkg}")
            need(dep.get("default-features") is False and not dep.get("features"), f"unexpected {pkg} features")
    return aliases


# Mask comments and literals before looking for executable Rust. Preserve cfg strings
# as tokens; a quoted example cannot supply an identifier, brace, or module declaration.
LEX = re.compile(r'''//[^\n]*|/\*|(?:br|cr|r)(?P<h>\#*)".*?"(?P=h)|(?:b|c)?"(?:\\.|[^"\\])*"|b?'(?:\\(?:u\{\w+\}|x\w\w|.)|[^'\\\n])'|\w+|::|[^\s]''', re.S)
BLOCK = re.compile(r"/\*|\*/")


def tokens(source):
    pos = 0
    while m := LEX.search(source, pos):
        word = m[0]
        pos = m.end()
        if word == "/*":
            depth = 1
            for mark in BLOCK.finditer(source, pos):
                depth += 1 if mark[0] == "/*" else -1
                if depth == 0:
                    pos = mark.end()
                    break
            need(depth == 0, "unclosed block comment")
        elif not word.startswith("//"):
            yield word


def group_end(ts, i):
    depth = 0
    for j in range(i, len(ts)):
        depth += int(ts[j] in ("{", "[", "(")) - int(ts[j] in ("}", "]", ")"))
        if not depth:
            return j + 1
    raise PolicyError("unterminated source group")


LIMITS = Path("native/render/core/src/reader_limits.rs")
LIMITS_DECL = '#[path = "../../render/core/src/reader_limits.rs"] mod reader_limits;'
LIMITS_ITEMS = """pub const OUTPUT_LIMIT: usize = 16 * 1024 * 1024;
pub const MAX_PAGES: usize = 1024;
pub const OUTPUT_PIXELS: u64 = 8_000_000;
pub const REGION_MAX_SIDE: u32 = 4096;"""


def strip_limits_attribute(ts):
    """Recognize only the unguarded private module item at crate scope."""
    decl = list(tokens(LIMITS_DECL))
    i = count = 0
    while i < len(ts):
        if ts[i:i+len(decl)] == decl and (i == 0 or ts[i-1] in (";", "}")):
            del ts[i:i+len(decl)-3]  # Keep the actual mod item for the module walk.
            count += 1
        i = group_end(ts, i) if ts[i] in ("[", "(", "{") else i + 1
    need(count == 1, "lib entry must declare exactly one unconditional canonical reader_limits module")


def production(path, *, wire_entry=False):
    ts = list(tokens(read(path)))
    if wire_entry:
        strip_limits_attribute(ts)
    result = []
    i = 0
    while i < len(ts):
        inner = ts[i:i+3] == ["#", "!", "["]
        if ts[i:i+2] == ["#", "["] or inner:
            start = i + 1 + inner
            end = group_end(ts, start)
            attr = "".join(ts[start+1:end-1])
            if attr.startswith("cfg("):
                # Only these predicates are used to exclude code in our contracts.
                if attr in {"cfg(test)", 'cfg(feature="legacy-jni")', 'cfg(any(feature="legacy-jni",test))',
                            'cfg(not(target_os="android"))'}:
                    if inner:
                        return ""
                    i = end
                    while i < len(ts) and ts[i] not in (";", "{"):
                        i = group_end(ts, i) if ts[i] in ("(", "[") else i + 1
                    need(i < len(ts), f"unsupported conditional item in {path}")
                    i = group_end(ts, i) if ts[i] == "{" else i + 1
                    continue
                need(attr in {'cfg(target_os="android")', "cfg(not(test))", 'cfg(not(feature="legacy-jni"))'},
                     f"review Rust predicate {attr}: {path}")
            need(not attr.startswith(("path=", "cfg_attr(")), f"review conditional/external source in {path}")
        if linkage_marker(ts[i]):
            result.append("JNIEnv")  # retain active export_name strings for the document check
        elif ts[i:i+2] == ["macro_rules", "!"] and i+3 < len(ts):
            i = group_end(ts, i+3)
            continue
        else:
            result.append(ts[i] if '"' not in ts[i] else '""')
        i += 1
    return " ".join(result)


def linkage_marker(token):
    return JNI.fullmatch(token) or re.fullmatch(r'(?:b?r#*)?"(?:Java_|JNI_On)\w+"#*', token)


def checked_modules(entry, limits=None):
    """Walk conventional external module declarations rooted at the selected library."""
    pending = [(entry, entry.parent)]
    result = {}
    while pending:
        path, base = pending.pop()
        need(path.is_file() and not path.is_symlink(), f"missing or redirected module: {path}")
        if path in result:
            continue
        if path == limits:
            items = list(tokens(read(path)))
            need(items == list(tokens(LIMITS_ITEMS)), "reader_limits leaf must contain only the four frozen constants")
            result[path] = " ".join(items)
            continue
        code = result[path] = production(path, wire_entry=limits is not None and path == entry)
        need(not re.search(r"\b(?:include !|mod \w+ \{)", code), f"review generated Rust in {path}")
        names = re.findall(r"\bmod (\w+) ;", code)
        if limits is not None:
            need(names.count("reader_limits") == int(path == entry), f"shadow reader_limits module: {path}")
        for name in names:
            if limits is not None and name == "reader_limits":
                need(limits.resolve() == limits, "redirected canonical reader_limits path")
                pending.append((limits, limits.parent))
                continue
            sub = base / name
            candidates = [p for p in (sub.with_suffix(".rs"), sub / "mod.rs") if p.is_file()]
            need(len(candidates) == 1, f"unresolved module {name} from {path}")
            pending.append((candidates[0], sub))
    return result


def check_lib_inputs(m, package):
    need(m["package"]["name"] == package and m["package"].get("build", "build.rs") == "build.rs"
         and m.get("lib", {}).get("path", "src/lib.rs") == "src/lib.rs",
         f"review changed {package} production roots")
    need(not ({"target", "build-dependencies"} & m.keys()), f"review changed {package} edges")


def check_renderer(root):
    # The renderer also has host binaries and #[path] sharing. Scan its complete
    # authored src roots conservatively rather than pretending to resolve them.
    render = root / "native/render"
    for folder, package in (("core", "alldoc_render"), ("merman-consumer", "alldoc-merman-consumer")):
        base = render / folder
        m = tomllib.loads(read(base / "Cargo.toml"))
        check_lib_inputs(m, package)
        need((base / "src/lib.rs").is_file(), f"missing {package} production lib")
        for k, v in package_edges(m):
            need("jni" not in v.get("package", k).lower(), f"{package} depends directly on JNI")
            if "path" in v:
                dest = (base / v["path"]).resolve()
                need(dest.is_relative_to(render / "vendor") or dest == render / "merman-consumer",
                     f"unreviewed render dependency: {dest}")
        for path in target_files(base / "src"):
            need(path.suffix.lower() not in FOREIGN, f"non-Rust renderer source: {path}")
            if path.suffix == ".rs":
                need(not any(linkage_marker(t) for t in tokens(read(path))), f"renderer JNI marker: {path}")
        build = base / "build.rs"
        if build.exists():
            need(not re.search(r"\b(?:Command|cc|bindgen|jni)\b", read(build)), f"review native build glue: {build}")


def bodies(code, signature):
    for match in re.finditer(signature, code):
        ts = code[match.end() - 1:].split()
        yield " ".join(ts[1:group_end(ts, 0) - 1])


def shared_reader(modules, entry, scene, comp, enabled):
    """Recognize the reviewed consumer and dispatch, not runtime execution."""
    layout = rf"{comp} :: alldoc :: ReaderLayout"
    imported = rf"\buse {comp} :: alldoc :: (?:ReaderLayout|\{{ (?:\w+ , )*ReaderLayout (?:, \w+ )*(?:, )?\}}) ;"
    mentions = any(re.search(imported, code) or re.search(rf"\b{layout}\b", code)
                   for code in modules.values())
    if not enabled:
        need(not mentions, "shared ReaderLayout used without alldoc-reader")
        return False
    code = modules.get(scene, "")
    ctor = rf"(?:ReaderLayout|{layout})" if re.search(imported, code) else layout
    wired = re.search(r"\bRoute :: OfficeGuide \( (\w+) \) = > \{ \1 \. with_node \( [^;{}()]* submit \) \}",
                      modules[entry])
    need(wired, "alldoc-reader needs the shell's OfficeGuide reader dispatch")
    for impl in bodies(code, r"\bimpl Reader \{"):
        for body in bodies(impl, r"\bfn with_node\b[^;{}]*\bsubmit : impl FnOnce\b[^;{}]*\{"):
            bind = re.match(rf"let (\w+) = {ctor} :: new \(", body)
            if not bind:
                continue
            name = bind[1]
            # Require the reviewed tail expression: the constructed layout sends
            # the node to the caller's submit, not a discarded preview closure.
            if (not re.search(rf"\blet (?:mut )?{name}\b", body[bind.end():])
                    and re.search(rf"\b{name} \. with_node \( ReaderText \{{ [^{{}}]* \}} , ReaderActions \{{ "
                                  r"[^;()]* \} , palette , submit (?:, )?\)$", body)):
                return True
    raise PolicyError("alldoc-reader needs a lib-rooted reading_scene.rs ReaderLayout constructor and returned with_node call")


def check_worksheet_wire(root):
    subprocess.run([sys.executable, "-B", root / "scripts/test_worksheet_wire_limits.py"], cwd=root, check=True)


def source(root, tree, expected_core=None, expected_components=None):
    app = root / APP
    m = tomllib.loads(read(app / "Cargo.toml"))
    aliases = pins(root, app, m, tree, expected_core, expected_components)
    lib = m.get("lib", {})
    need("cdylib" in lib.get("crate-type", []), "production lib must produce a cdylib")
    entry = (app / lib.get("path", "src/lib.rs")).resolve()
    need(entry.is_relative_to(app / "src") and entry.suffix == ".rs", "lib entry outside production src")
    renderer = any(v.get("package", k) == "alldoc_render" for k, v in package_edges(m))
    limits = None if renderer else root / LIMITS
    if limits is not None:
        need(entry == app / "src/lib.rs", "reader_limits path exception requires canonical app lib entry")
    for p in target_files(app):
        if limits is not None:
            need(p.name != "reader_limits.rs" and p.relative_to(app).parts[-2:] != ("reader_limits", "mod.rs"),
                 f"shadow reader_limits source: {p}")
        need(p.suffix.lower() not in FOREIGN, f"non-Rust app code or opaque package input: {p}")
        need(".cargo" not in p.relative_to(app).parts and (p.name != "Cargo.toml" or p.parent == app),
             f"review nested Cargo inputs: {p}")
        need(p.name not in ("build.rs", "CMakeLists.txt", "Android.mk"), f"unreviewed build input: {p}")
        if p.suffix == ".rs":
            ts = tokens(read(p))
            hit = next((t for t in ts if linkage_marker(t)), None)
            need(not hit, f"JNI marker {hit}: {p}")
    need(not m.get("package", {}).get("build"), "review app build script")
    modules = checked_modules(entry, limits)
    core = re.escape(aliases["native-ui"])
    comp = re.escape(aliases["smallthingz-native-ui"])
    boot = re.search(rf"\b{core} :: android_activity ! \( (\w+) \)", modules[entry])
    need(boot and re.search(rf"\bfn {boot[1]} \( \)[^{{]*\{{[^}}]*\b{core} :: run \(", modules[entry]),
         "Android library entry must select the production native_ui run callback")
    # Reviewed runtime component call sites (not a crate name in an import or fixture).
    def component(code):
        return ((re.search(rf"\buse {comp} :: common_action :: CommonAction ;", code)
                 and re.search(r"\bCommonAction :: \w+ \. label \(", code))
                or (re.search(rf"\buse {comp} :: (?:\{{ [^;}}]*\b)?window_palette\b", code)
                    and "window_palette :: resolve (" in code)
                or re.search(rf"\b{comp} :: window_palette :: resolve \(", code))
    dep = next(v for k, v in package_edges(m) if v.get("package", k) == "smallthingz-native-ui")
    scene = app / "src/reading_scene.rs"
    reader = shared_reader(modules, entry, scene, comp, "alldoc-reader" in dep.get("features", []))
    evidence = [p.relative_to(root) for p, code in modules.items() if component(code) or (reader and p == scene)]
    if reader:
        print("Shared reader: ReaderLayout source call in reading_scene.rs (mount not verified).")
    need(evidence, "no reviewed production Components call site in the library module tree")
    if any("window_palette :: resolve (" in code for code in modules.values()):
        need("window-palette" in dep.get("features", []), "window_palette use without window-palette feature")
    if renderer:
        check_renderer(root)
    else:
        wire = modules.get(app / "src/worksheet.rs", "")
        need("use crate :: reader_limits ::" in wire, "worksheet must consume the canonical reader_limits module")
        check_worksheet_wire(root)
    if any(v.get("package", k) == "alldoc" for k, v in package_edges(m)):
        docs = root / "native/documents"
        inputs = tomllib.loads(read(docs / "Cargo.toml"))
        check_lib_inputs(inputs, "alldoc")
        need(not any("path" in v or v.get("package", k).startswith("jni") for k, v in package_edges(inputs)),
             "review new document path/JNI dependency")
        active = checked_modules(docs / "src/lib.rs")
        need(not any(JNI.search(s) for s in active.values()), "active app-owned document JNI")
        need(re.fullmatch(r"(?:# \[ cfg \( not \( feature = \"\" \) \) \] )?fn main \( \) \{ \}(?: ;)*", production(docs / "build.rs")), "review document production build script")
    print(f"Source: {len(modules)} lib-rooted Rust modules; Components call site(s): " + ", ".join(map(str, evidence)))
    return lib.get("name", m["package"]["name"].replace("-", "_"))


def launcher(manifest):
    application = ET.parse(manifest).find("application")
    need(application is not None, f"missing application: {manifest}")
    activities = [a for a in application if a.tag in ("activity", "activity-alias")
                  and any(f.find(f'action[@{ANDROID}name="android.intent.action.MAIN"]') is not None
                          and f.find(f'category[@{ANDROID}name="android.intent.category.LAUNCHER"]') is not None
                          for f in a.findall("intent-filter"))]
    need(len(activities) == 1, f"expected one MAIN/LAUNCHER in {manifest}")
    return activities[0]


def packaging(root, lib):
    app = root / APP
    xml = app / MAIN
    a = launcher(xml)
    need(a.get(ANDROID + "name") == "android.app.NativeActivity" and a.get(ANDROID + "exported") == "true",
         "candidate launcher must be the exported stock NativeActivity")
    application = ET.parse(xml).find("application")
    need(a.tag == "activity" and all(child.tag == "activity" for child in application)
         and len(application.findall("activity")) == 1
         and not any(ANDROID + k in application.attrib for k in
                     ("name", "appComponentFactory", "backupAgent", "manageSpaceActivity", "zygotePreloadName")),
         "review additional Android application/component classes")
    data = a.findall(f'meta-data[@{ANDROID}name="android.app.lib_name"]')
    need(len(data) == 1 and data[0].get(ANDROID + "value") == lib, "launcher cdylib metadata mismatch")
    for p in (app / "android/src").rglob("AndroidManifest.xml"):
        need(p == xml, f"review variant manifest: {p}")
    gradle = re.sub(r"(?m)^\s*//[^\n]*|/\*.*?\*/", "", read(app / "android/build.gradle"), flags=re.S)
    settings = read(app / "android/settings.gradle")
    need("rootProject.name" in settings and not re.search(r"\b(?:include|includeBuild|projectDir|apply)\b", settings),
         "review Android settings/module inclusion")
    need(re.findall(r"(?m)^\s*implementation\s+([^\n]+)", gradle) == ["files(bridgeJar)"]
         and not re.search(r"\b(?:api|compileOnly|runtimeOnly|\w+Implementation)\s*[( ]", gradle),
         "review Android dependency declarations")
    need(gradle.count("addGeneratedSourceDirectory") == 1, "review additional generated source roots")
    for literal in ("applicationId 'app.smallthingz.alldoc.migration'", "library.fileValue(appLibrary)",
                    "from(source) { into 'arm64-v8a' }", "abiFilters 'arm64-v8a'", f"'lib{lib}.so'", "variant.sources.jniLibs.addGeneratedSourceDirectory(",
                    "native-ui-android-bridge.jar", "implementation files(bridgeJar)", "consumer-rules.pro"):
        need(literal in gradle, f"missing candidate packaging declaration: {literal}")
    need(not re.search(r"\b(?:srcDirs?|setSrcDirs|setRoot|addStaticSourceDirectory|apply from|fileTree|project)\b",
                       gradle.replace("jniLibs.setSrcDirs([])", "")), "review changed Gradle source roots/dependencies")
    print(f"Candidate package declarations: {MAIN}, stock NativeActivity -> lib{lib}.so + dependency bridge JAR.")


def inventory(root):
    for name in ("app/src/main", "app/src/debug", "api/src/main", "oacp-sdk/src/main"):
        p = root / name
        print(f"Original {name}: " + (f"{sum(1 for _ in p.rglob('*.kt'))} Kotlin source files" if p.is_dir() else "absent"))
    original = root / "app/src/main/AndroidManifest.xml"
    if original.exists():
        print("Original manifest launcher:", launcher(original).get(ANDROID + "name"))
    recipe = root / "scripts/build"
    if recipe.is_file() and ":app:assemble" in read(recipe):
        print("Original build recipe scripts/build still selects :app:assemble<variant> (not the staged launcher).")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--declared-core", metavar="OID", help="pre-check a coordinator pin before a gitlink commit (exit 2)")
    mode.add_argument("--pin-tree", default="HEAD", help="local AllDoc commit recording the gitlink (default HEAD)")
    parser.add_argument("--expect-core", help="also require this full coordinator-declared core revision")
    parser.add_argument("--expect-components", choices=sorted(APPROVED_COMPONENTS),
                        help="require a specific reviewed Components revision")
    args = parser.parse_args()
    if args.declared_core and args.expect_core:
        parser.error("use --declared-core alone for a pending gitlink")
    root = Path(__file__).resolve().parents[1]
    try:
        inventory(root)
        packaging(root, source(root, None if args.declared_core else args.pin_tree,
                               args.declared_core or args.expect_core, args.expect_components))
    except (ValueError, KeyError, TypeError, OSError, ET.ParseError, subprocess.CalledProcessError) as exc:
        print(f"BLOCKED: {exc}", file=sys.stderr)
        return 1
    finally:
        print("APK NOT QUALIFIED. No Cargo resolution/type-check, Gradle evaluation, signer, merged manifest, "
              "macro/call-graph proof, DEX/ELF/bridge provenance, device launch or parity check. No release cutover asserted.")
    if args.declared_core:
        print("PRECHECK ONLY: source and package declarations match; committed core gitlink not verified.")
        return 2
    print(f"PASS: working source/declaration policy only (gitlink from tree: {args.pin_tree}).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
