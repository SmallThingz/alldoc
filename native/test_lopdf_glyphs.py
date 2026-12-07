#!/usr/bin/env python3
"""Compile the real patched Glyph lookup; exhaustive original-archive semantics.

This is a focused upstream function contract, NOT an Android/PDF producer build
or a claim that the original producer fits a memory budget. Run under the
caller's normal resource guard. Never compiles the old large executable match.
"""
import argparse
import io
import json
import re
from pathlib import Path
import subprocess
import tarfile
import tempfile

from prepare_pdf_source import package_configs, package_archive, materialize_package

ROOT = Path(__file__).resolve().parents[1]
TEMPLATE = r'''#[path="glyphnames.rs"] mod glyphnames;
use glyphnames::Glyph;
fn expected() -> std::collections::BTreeMap<Vec<u8>, u16> {
    const ORIGINAL: &[(&[u8],u16,Glyph)] = &[
__ORIGINAL__
    ];
    ORIGINAL.iter().map(|&(n,v,g)| { assert_eq!(g.utf16_code_unit(),v); (n.to_vec(),v) }).collect()
}
#[test] fn all_upstream_names_aliases_and_code_units() {
    let expected=expected(); assert_eq!(expected.len(),4495);
    for (name,value) in expected { assert_eq!(Glyph::from_name(&name).map(|g|g.utf16_code_unit()),Some(value));
        assert_eq!(Glyph::from_utf16_code_unit(value).utf16_code_unit(),value); }
}
#[test] fn exact_bytes_not_prefix_casefold_or_unicode_normalization() {
    let expected=expected();
    let check=|name:&[u8]|assert_eq!(Glyph::from_name(name).map(|g|g.utf16_code_unit()),expected.get(name).copied());
    check(b""); check(&[0xff]); check(&[0xc3,0x80]); check(&[b'a';4096]);
    for name in expected.keys() {
        let mut changed=name.clone(); changed.push(0); check(&changed);
        changed=name.clone(); changed.insert(0,0xff); check(&changed);
        changed=name.clone(); changed[0]^=32; check(&changed);
        check(&name[..name.len()-1]);
    }
    let mut seed=0x3285a4u32;
    for len in 0..64 { for _ in 0..64 { let bytes:Vec<_>=(0..len).map(|_| {seed^=seed<<13;seed^=seed>>17;seed^=seed<<5;seed as u8}).collect();check(&bytes); } }
}
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", type=Path, required=True)
    parser.add_argument("--rustc", required=True)
    parser.add_argument("--sysroot")
    parser.add_argument("--linker")
    args = parser.parse_args()
    config = package_configs(ROOT)["lopdf"]
    with tempfile.TemporaryDirectory(prefix="lopdf-lookup-") as directory:
        base = Path(directory)
        data = package_archive(config, base, args.archive, True)
        with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as tar:
            original = tar.extractfile("lopdf-0.47.0/src/encodings/glyphnames.rs").read().decode()
        body = original.split("glyphs! {\n", 1)[1].rsplit("}", 1)[0]
        pattern = r"\s*(0x[0-9a-f]+) = \[([^\]]+)\];"
        rows = re.findall(pattern, body)
        if re.sub(pattern, "", body).strip():
            raise ValueError("unexpected upstream glyph declaration")
        pairs = sorted((name.strip(), int(value, 16)) for value, names in rows for name in names.split(","))
        if len(rows) != 3734 or len(pairs) != 4495 or len({name for name, _ in pairs}) != 4495:
            raise ValueError("unexpected upstream glyph inventory")
        if any(not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", name) for name, _ in pairs):
            raise ValueError("invalid upstream glyph identifier")
        package = base/"lopdf"
        materialize_package(ROOT, config, data, package)
        expected = "\n".join(f'        (b"{name}".as_slice(),0x{value:04x},Glyph::{name}),' for name, value in pairs)
        test = TEMPLATE.replace('__ORIGINAL__', expected).replace(
            '#[path="glyphnames.rs"]', '#[path=' + json.dumps(str(package/"src/encodings/glyphnames.rs")) + ']')
        source = base/"lookup_tests.rs"
        source.write_text(test)
        command = [args.rustc, "--edition=2024", "--test", str(source), "-Copt-level=2", "-Cdebuginfo=0",
                   "-o", str(base/"lookup-tests")]
        if args.sysroot:
            command += ["--sysroot", args.sysroot]
        if args.linker:
            command += ["-Clinker=" + args.linker]
        subprocess.run(command, check=True, timeout=120)
        subprocess.run([str(base/"lookup-tests"), "--test-threads=1", "--nocapture"], check=True, timeout=40)
        print("Qualified 4495 upstream names/aliases, 3734 code units and unknown byte inputs; not full PDF/Android acceptance.")


if __name__ == "__main__":
    main()
