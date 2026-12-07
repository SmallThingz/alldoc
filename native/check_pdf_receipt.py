#!/usr/bin/env python3
"""Check the staged PDF worker against this checkout; never rebuild or run it."""
import argparse
import sys
sys.dont_write_bytecode = True
from pathlib import Path
from pdf_build_receipt import verify_package


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--root", type=Path, required=True)
    p.add_argument("--worker", type=Path, required=True)
    p.add_argument("--receipt", type=Path, required=True)
    p.add_argument("--abi", choices=("arm64-v8a", "x86_64"), required=True)
    p.add_argument("--allow-diagnostics", action="store_true")
    a = p.parse_args()
    try:
        result = verify_package(a.root, a.worker, a.receipt, a.abi, allow_diagnostics=a.allow_diagnostics)
    except (OSError, RuntimeError, ValueError) as error:
        p.exit(1, f"PDF package input refused: {error}\n")
    print(f"PDF source/receipt/ELF binding matches ({result['abi']}, diagnostic={result['diagnostic']}); not Android runtime acceptance.")


if __name__ == "__main__":
    main()
