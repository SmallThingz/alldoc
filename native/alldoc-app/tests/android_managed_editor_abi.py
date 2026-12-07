#!/usr/bin/env python3
"""Check actual compiled JNI names; this does not run an Android editor or lifecycle."""
import argparse
import re
import subprocess
from pathlib import Path

WINDOW = "app.smallthingz.alldoc.ui.DocumentEditWindow"
STORE = "app.smallthingz.alldoc.ui.DocumentEditorStore"
WATCH = WINDOW + "$DraftWatch"


def methods(text):
    previous = ""
    result = {}
    for raw in text.splitlines():
        line = raw.strip()
        if line.startswith("descriptor:"):
            name = re.search(r"([\w.$]+)\(", previous)
            if name:
                result[(name.group(1), line.split(":", 1)[1].strip())] = previous
        elif line:
            previous = line
    return result


def verify(source, window, store, watch):
    # Resolve only declarations actually requested by the production Rust binding.
    pairs = re.findall(r"env\.get_method_id\(&class, jni_str!\(\"([^\"]+)\"\),\s*"
                       r"jni_sig!\(\"([^\"]+)\"\)\)", source)
    factories = re.findall(r"env\.call_static_method\(&class, jni_str!\(\"([^\"]+)\"\),\s*"
                           r"jni_sig!\(\"([^\"]+)\"\)", source)
    watch_pairs = re.findall(r"env\.get_method_id\(&watch, jni_str!\(\"([^\"]+)\"\),\s*"
                             r"jni_sig!\(\"([^\"]+)\"\)\)", source)
    assert len(pairs) == 5 and len(watch_pairs) == 2 and len(factories) == 1, \
        "binding ABI inventory changed; review its calls"
    for pair in watch_pairs:
        declaration = watch.get(pair, "")
        assert declaration and "public " in declaration and "static " not in declaration, pair
    for pair in pairs:
        declaration = window.get(pair, "")
        assert declaration and "public " in declaration and "static " not in declaration, pair
    for pair in factories:
        declaration = window.get(pair, "")
        assert "public " in declaration and "static " in declaration, pair
    assert "public " in store.get((STORE, "()V"), ""), "framework restoration needs the public no-argument constructor"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--javap", required=True)
    parser.add_argument("--classpath", required=True)
    parser.add_argument("--window-source", type=Path, required=True)
    args = parser.parse_args()
    def compiled(name):
        return methods(subprocess.check_output([args.javap, "-p", "-s", "-classpath", args.classpath, name], text=True))
    window, store, watch = compiled(WINDOW), compiled(STORE), compiled(WATCH)
    source = args.window_source.read_text()
    verify(source, window, store, watch)
    changed = source.replace('jni_str!("retainedEditor")', 'jni_str!("retiredEditor")')
    assert changed != source
    try:
        verify(changed, window, store, watch)
    except AssertionError:
        pass
    else:
        raise AssertionError("mismatched actual JNI name was not rejected")
    changed_watch = source.replace('jni_str!("isOpen")', 'jni_str!("retiredWatch")')
    assert changed_watch != source
    try:
        verify(changed_watch, window, store, watch)
    except AssertionError:
        pass
    else:
        raise AssertionError("mismatched actual watch JNI name was not rejected")
    print("PASS compiled Window/observation/factory and framework constructor; mismatched Window and Watch names rejected")
    print("Scope: emitted descriptors only, not R8, a linked app, Android JNI invocation or editor execution")


if __name__ == "__main__":
    main()
