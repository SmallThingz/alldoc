#!/usr/bin/env python3
"""Link the prepared Android migration app and bind its source/features/output.

Run in a fresh prepared source root. This does not build an APK, activate an
unfinished feature, acquire a device or supply runtime acceptance.
"""
import argparse
from pathlib import Path
import os
from app_build_receipt import build


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--source', type=Path, required=True, help='maintained committed app Git repository')
    p.add_argument('--revision', required=True, help='exact prepared app commit')
    p.add_argument('--output', type=Path, required=True, help='new absolute output outside source inputs')
    p.add_argument('--linker', type=Path, required=True, help='NDK aarch64-linux-android28-clang')
    p.add_argument('--feature', action='append', default=[])
    a = p.parse_args()
    if not a.output.is_absolute() or not a.linker.is_absolute():
        p.error('output and linker must be absolute paths')
    result = build(a.source, Path.cwd(), a.revision, a.output, a.feature, os.environ, a.linker)
    print(f"Linked app: {result['binary']['bytes']} bytes; receipt {a.output / 'app-link.json'}")


if __name__ == '__main__':
    main()
