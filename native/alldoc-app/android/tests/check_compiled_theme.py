"""Optional SDK check: python3 check_compiled_theme.py <linked-package> [--aapt2 PATH]."""

import argparse
import re
import subprocess
from xml.etree.ElementTree import Element

ANDROID = "http://schemas.android.com/apk/res/android:"
PACKAGE = "app.smallthingz.alldoc.migration"
THEME = "style/Theme.AllDoc"
WINDOW = THEME + ".Window"
PLATFORM = THEME + ".Platform"
ACCENT = "color/window_accent"
BACKDROP = "color/launch_backdrop"
ICON = "mipmap/ic_launcher"
BG = "drawable/ic_alldoc_background"
FG = "drawable/ic_alldoc_foreground"
BACKUP_RULES = "xml/data_extraction_rules"
TRACKED = {BACKUP_RULES, THEME, WINDOW, PLATFORM, ACCENT, BACKDROP, ICON, BG, FG}

# Stable android:color IDs in the binary, not device-resolved RGB values.
ACCENTS = {
    28: ("#ff6750a4", "#ffd0bcff"),
    31: ("@0x0106003f", "@0x0106003b"),  # system_accent1_600 / system_accent1_200
    34: ("@0x01060060", "@0x0106008b"),  # system_primary_light / system_primary_dark
}


def expect(actual, expected, context):
    if actual != expected:
        raise ValueError(f"{context}: expected {expected!r}, got {actual!r}")


def decode_resources(dump, tracked=TRACKED, *, nodpi=()):
    ids, values = {}, {}
    name = config = None
    in_app = False
    for line in dump.splitlines():
        if line.startswith("Package name="):
            in_app = line.split()[1] == f"name={PACKAGE}"
            name = None
        elif in_app and (entry := re.match(r"    resource (0x\w+) (\S+)", line)):
            name = entry[2] if entry[2] in tracked else None
            if name:
                ids[name] = entry[1]
                values[name] = {}
        elif name and (variant := re.fullmatch(r"      \(([^)]*)\) (.+)", line)):
            config = variant[1]
            allowed = r"anydpi(?:-v\d+)?" if name == ICON else r"(?:(?:notnight|night)(?:-v\d+)?|v\d+)?"
            if name in nodpi:
                allowed = r"nodpi(?:-v4)?"
            if not re.fullmatch(allowed, config):
                raise ValueError(f"{name}: unsupported qualifier {config!r}")
            expect(config in values[name], False, f"{name}: duplicate ({config})")
            value = variant[2]
            if name.startswith("style/"):
                style = re.fullmatch(r"\(style\) size=\d+(?: parent=(\S+)(?: \(0x\w+\))?)?", value)
                if not style:
                    raise ValueError(f"{name} ({config}): unsupported style {value!r}")
                value = (style[1], {})
            values[name][config] = value
        elif name and name.startswith("style/") and (item := re.fullmatch(r"        (0x\w+)=(.+)", line)):
            values[name][config][1][item[1]] = item[2]
    expect(set(values), tracked, "compiled migration resources")
    return ids, values


def effective(variants, api, night):
    # For these configs, matching uiMode takes precedence over SDK version.
    matches = []
    for qualifier, value in variants.items():
        mode, _, version = qualifier.rpartition("v") if "v" in qualifier else (qualifier, "", "0")
        mode = mode.removesuffix("-")
        sdk = int(version)
        if sdk <= api and mode in ("", "night" if night else "notnight"):
            matches.append((bool(mode), sdk, value))
    if not matches:
        raise ValueError(f"API {api} {'night' if night else 'day'}: missing resource variant")
    return max(matches, key=lambda match: match[:2])[2]


def check_theme(ids, values):
    for api in range(28, 38):
        for night in (False, True):
            context = f"API {api} {'night' if night else 'day'}"
            attrs = {}
            for name, parent in (
                (THEME, WINDOW),
                (WINDOW, PLATFORM),
                (PLATFORM, "0x0103022e" if night else "0x01030241"),
            ):
                actual_parent, items = effective(values[name], api, night)
                expect(actual_parent, parent, f"{context} {name} parent")
                attrs = items | attrs  # Child style attributes win.

            for attr, label in (("0x010104e0", "windowLightStatusBar"),
                                ("0x0101056c", "windowLightNavigationBar")):
                expect(attrs.get(attr), "false" if night else "true", f"{context} {label}")

            if api >= 29:
                expect(attrs.get("0x0101058c"), "false", f"{context} forceDarkAllowed")

            def check_attribute(attr, name):
                target = attrs.get(attr)
                if target == "@" + ids[name]:
                    target = "@" + name
                expect(target, "@" + name, f"{context} {attr}")

            check_attribute("0x01010435", ACCENT)  # colorAccent
            # colorBackground, windowBackground, statusBarColor, navigationBarColor
            for attr in ("0x01010031", "0x01010054", "0x01010451", "0x01010452"):
                check_attribute(attr, BACKDROP)
            if api >= 31:
                check_attribute("0x0101062c", BACKDROP)  # windowSplashScreenBackground

            expect(effective(values[ACCENT], api, night),
                   ACCENTS[34 if api >= 34 else 31 if api >= 31 else 28][night],
                   f"{context} {ACCENT}")
            expect(effective(values[BACKDROP], api, night),
                   "#ff000000" if night else "#fff6f6f6", f"{context} {BACKDROP}")


def xml_tree(dump):
    root = Element("dump")
    stack = [(-1, root)]
    for raw in dump.splitlines():
        line = raw.lstrip()
        if line.startswith("E: "):
            indent = len(raw) - len(line)
            while stack[-1][0] >= indent:
                stack.pop()
            child = Element(line.split()[1])
            stack[-1][1].append(child)
            stack.append((indent, child))
        elif attr := re.match(r"A: ([^=(]+)(?:\(0x\w+\))?=(.*)", line):
            stack[-1][1].set(attr[1], attr[2].partition(" (Raw: ")[0])

    expect(len(root), 1, "binary XML root")
    return root[0]


def one(nodes, context):
    expect(len(nodes), 1, context)
    return nodes[0]


def check_launcher(ids, values, dump):
    # aapt can elide v26 on the fallback when minSdk >= 26.
    layers = [("background", BG), ("foreground", FG)]
    variants = values[ICON]
    fallback = one([q for q in variants if q in ("anydpi", "anydpi-v26")], "adaptive fallback")
    expect(set(variants), {fallback, "anydpi-v33"}, "adaptive icon versions")
    for q, expected in ((fallback, layers), ("anydpi-v33", layers + [("monochrome", FG)])):
        member = re.fullmatch(r"\(file\) (\S+) type=XML", variants[q])
        if not member:
            raise ValueError(f"{ICON} ({q}): expected packaged XML")
        root = xml_tree(dump("xmltree", "--file", member[1]))
        expect(root.tag, "adaptive-icon", f"{ICON} ({q})")
        expect([(child.tag, child.get(ANDROID + "drawable")) for child in root],
               [(tag, "@" + ids[name]) for tag, name in expected], f"{ICON} ({q}) layers")


def check_manifest(dump, theme_id, icon_id, managed=False, *, managed_workers=False, backup_rules_id):
    manifest = xml_tree(dump)
    expect(manifest.tag, "manifest", "manifest root")
    expect(manifest.get("package"), f'"{PACKAGE}"', "manifest package")
    app = one(manifest.findall("application"), "manifest application")
    expect(app.get(ANDROID + "theme"), "@" + theme_id, "application theme")
    expect(app.get(ANDROID + "allowBackup"), "false", "application backup policy")
    expect(app.get(ANDROID + "dataExtractionRules"), "@" + backup_rules_id, "application extraction rules")
    expect(app.get(ANDROID + "supportsRtl"), "true", "application layout direction support")
    if managed_workers:
        expect(app.get(ANDROID + "extractNativeLibs"), "true", "managed renderer extraction")
    for attr in ("icon", "roundIcon"):
        expect(app.get(ANDROID + attr), "@" + icon_id, "application " + attr)
    native = one(app.findall("activity"), "single migration Activity")
    expect(len(app.findall("activity-alias")), 0, "migration Activity aliases")
    name = "io.smallthingz.nativeui.DocumentActivity" if managed else "android.app.NativeActivity"
    expect(native.get(ANDROID + "name"), f'"{name}"', "migration launcher class")
    back = ANDROID + "enableOnBackInvokedCallback"
    expect(native.get(back, app.get(back)), "true", "platform Back dispatch")
    expect(native.get(ANDROID + "launchMode"), "1" if managed else None, "migration launch mode")
    expect(native.get(ANDROID + "theme", "@" + theme_id), "@" + theme_id, "NativeActivity theme")
    expect(native.get(ANDROID + "exported"), "true", "NativeActivity exported")
    lib = one([node for node in native.findall("meta-data")
               if node.get(ANDROID + "name") == '"android.app.lib_name"'], "NativeActivity lib_name")
    expect(lib.get(ANDROID + "value"), '"alldoc_app"', "NativeActivity library")
    expect(any(node.get(ANDROID + "name") == '"android.app.func_name"' for node in native.findall("meta-data")),
           False, "unexpected NativeActivity entry-point override")
    intent = one(native.findall("intent-filter"), "migration launcher filter")
    expect(sorted((child.tag, child.get(ANDROID + "name", "")) for child in intent),
           [("action", '"android.intent.action.MAIN"'), ("category", '"android.intent.category.LAUNCHER"')],
           "migration launcher intents")


def check_extraction_rules(variants, dump):
    expect(set(variants), {""}, "extraction rule configurations")
    member = re.fullmatch(r"\(file\) (\S+) type=XML", variants[""])
    if not member:
        raise ValueError("expected packaged extraction rules XML")
    root = xml_tree(dump("xmltree", "--file", member[1]))
    expect((root.tag, root.attrib), ("data-extraction-rules", {}), "extraction rule root")
    expect(sorted(policy.tag for policy in root), ["cloud-backup", "device-transfer"], "extraction policies")
    domains = {"root", "file", "database", "sharedpref", "external",
               "device_root", "device_file", "device_database", "device_sharedpref"}
    for policy in root:
        expect(policy.attrib, {}, policy.tag)
        expect(len(policy), len(domains), policy.tag + " exclusions")
        expect({node.get("domain") for node in policy}, {f'"{domain}"' for domain in domains}, policy.tag + " domains")
        for node in policy:
            expect((node.tag, len(node), set(node.attrib), node.get("path")),
                   ("exclude", 0, {"domain", "path"}, '"."'), policy.tag + " exclusion")


def check_negative(ids, values):
    # Swap one decoded night reference for the already-present day reference.
    # No marker counts change, and the input package is never written.
    variants = values[ACCENT]
    changed = values | {ACCENT: variants | {"night-v34": variants["v34"]}}
    try:
        check_theme(ids, changed)
    except ValueError as error:
        if str(error).startswith(f"API 34 night {ACCENT}:"):
            return
        raise
    raise ValueError("night-v34 accent mutation went undetected")


def verify(package, aapt2, managed=False, *, managed_workers=False):
    def dump(kind, *extra):
        return subprocess.check_output([aapt2, "dump", kind, package, *extra], text=True)

    ids, values = decode_resources(dump("resources"))
    check_theme(ids, values)
    check_manifest(dump("xmltree", "--file", "AndroidManifest.xml"), ids[THEME], ids[ICON], managed,
                   managed_workers=managed_workers, backup_rules_id=ids[BACKUP_RULES])
    check_launcher(ids, values, dump)
    check_extraction_rules(values[BACKUP_RULES], dump)
    check_negative(ids, values)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", help="already linked Android resource package or APK")
    parser.add_argument("--aapt2", default="aapt2", help="Android SDK build-tools aapt2")
    parser.add_argument("--managed-editor", action="store_true", help="require the singleTop document receiver, not the stock launcher")
    parser.add_argument("--managed-workers", action="store_true",
                        help="check the merged managed launcher and nativeLibraryDir extraction")
    args = parser.parse_args()

    try:
        verify(args.package, args.aapt2, args.managed_editor or args.managed_workers, managed_workers=args.managed_workers)
    except (OSError, subprocess.CalledProcessError, ValueError) as error:
        parser.exit(1, f"compiled theme check failed: {error}\n")
    print("Compiled theme, adaptive icon, launch backdrop and selected launcher checks passed; accent mutation rejected.")


if __name__ == "__main__":
    main()
