#!/usr/bin/env python3
"""Check the staged PDF worker against this checkout; never rebuild or run it."""
import argparse
import sys
sys.dont_write_bytecode = True
from pathlib import Path
import os
import re
import subprocess
from pdf_build_receipt import app_inputs, verify_package


def verify_revision(root, revision):
    """The APK may be assembled in a dirty checkout. Bind only the PDF producer inputs."""
    if not re.fullmatch('[a-f0-9]{40}', revision):
        raise ValueError('expected a full app revision for the PDF worker')
    names = sorted([*app_inputs(root), 'app/src/main/assets/pdf-notices.txt'])
    env = dict(os.environ, GIT_NO_LAZY_FETCH='1', GIT_ALLOW_PROTOCOL='')
    def git(*args):
        return subprocess.check_output(['git', '--no-optional-locks', '-C', root, '--literal-pathspecs', *args], env=env)
    entries = git('ls-tree', '-rz', revision, '--', *names, 'native/pdf/src', '.cargo/config', '.cargo/config.toml')
    selected = {}
    for item in entries.split(b'\0')[:-1]:
        meta, raw = item.split(b'\t', 1)
        mode, kind, oid = meta.split()
        if mode not in (b'100644', b'100755') or kind != b'blob':
            raise ValueError('unexpected PDF producer input type')
        selected[os.fsdecode(raw)] = oid
    if selected.keys() != set(names) or git('hash-object', '--no-filters', '--', *names).splitlines() != [selected[n] for n in names]:
        raise ValueError('PDF producer sources differ from selected app revision')


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--root", type=Path, required=True)
    p.add_argument("--revision", help="require PDF producer inputs from this exact app commit")
    p.add_argument("--worker", type=Path, required=True)
    p.add_argument("--receipt", type=Path, required=True)
    p.add_argument("--expected-sha256", help="also require these exact previously qualified worker bytes")
    p.add_argument("--abi", choices=("arm64-v8a", "x86_64"), required=True)
    p.add_argument("--allow-diagnostics", action="store_true")
    a = p.parse_args()
    try:
        if a.revision is not None:
            verify_revision(a.root, a.revision)
        result = verify_package(a.root, a.worker, a.receipt, a.abi, allow_diagnostics=a.allow_diagnostics)
        if a.expected_sha256 is not None and result["binary"]["sha256"] != a.expected_sha256:
            raise ValueError("PDF worker differs from the qualified paper-grain worker")
    except (OSError, RuntimeError, ValueError, subprocess.CalledProcessError) as error:
        p.exit(1, f"PDF package input refused: {error}\n")
    print(f"PDF source/receipt/ELF binding matches ({result['abi']}, diagnostic={result['diagnostic']}); not Android runtime acceptance.")


if __name__ == "__main__":
    main()
