#!/usr/bin/env python3
"""Reuse APK compression with explicit DEX/Git/UI-notice/baseline-profile replacements.

Creates a fresh, unsigned/unaligned preparation file only. No build or signing.
Run ordinary zipalign WITHOUT -z, sign separately, and audit the resulting APK.
Old signatures are invalid. Completed input APKs are never modified.

Example:
  python3 scripts/reuse-apk-compression.py --precompressed OLD.apk \
      --final-unsigned COMPLETED.apk --output FRESH.apk \
      --replace-entry classes.dex \
      --replace-entry META-INF/version-control-info.textproto \
      --replace-entry assets/native-ui-notices.txt

Every declared entry must actually differ; every actual difference must be
declared. Name additions/removals and all other payload changes are rejected.

Optional --selective-zopfli tries installed pigz's Zopfli encoder only for declared
DEX/native-UI-notice changes. It retains the normal stream unless the exact-byte
round-tripped raw DEFLATE is smaller. Native streams and the allowlist are unchanged.

For builds with new resources/manifest, use --native-baseline OLD instead of
--precompressed OLD. NEW defines all entries; only the four verified ARM64 native
streams come from OLD. This mode takes no --replace-entry declarations.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import struct
import subprocess
import tempfile
import zipfile
import zlib

METADATA = 'META-INF/version-control-info.textproto'
UI_NOTICE = 'assets/native-ui-notices.txt'
APPLICATION_NOTICE = 'assets/application-notices.txt'
NATIVE_ENTRIES = frozenset('lib/arm64-v8a/' + name for name in
                           ('liballdoc.so', 'liballpdf.so', 'liballrender.so', 'liballrun.so'))
BASELINE_PROFILE = 'assets/dexopt/baseline.prof'
BASELINE_PROFILE_METADATA = 'assets/dexopt/baseline.profm'
CHUNK = 1024 * 1024
ZIP = '/usr/bin/zip'
PIGZ = '/usr/bin/pigz'
ZOPFLI_ARGUMENTS = ('-11', '-I', '5', '-b', '4096', '-c', '-n')


def require(condition, message):
    if not condition:
        raise ValueError(message)


def replacement_names(values):
    names = tuple(values)
    require(len(names) == len(set(names)), 'Duplicate replacement declaration')
    for name in names:
        dex = re.fullmatch(r'classes([1-9][0-9]*)\.dex', name)
        require(name in (METADATA, UI_NOTICE, BASELINE_PROFILE, BASELINE_PROFILE_METADATA, 'classes.dex')
                or dex is not None and int(dex[1]) >= 2,
                'Only explicit root DEX, Git metadata, native UI notice and the two baseline profile entries may be replaced')
    return frozenset(names)


def sha256(path):
    digest = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for block in iter(lambda: stream.read(CHUNK), b''):
            digest.update(block)
    return digest.hexdigest()


def stamp(path):
    value = Path(path).stat()
    return value.st_dev, value.st_ino, value.st_size, value.st_mtime_ns, value.st_ctime_ns


def entries(archive):
    rows = archive.infolist()
    names = [row.filename for row in rows]
    require(len(names) == len(set(names)), 'Duplicate ZIP entry names')
    for row in rows:
        require(row.orig_filename == row.filename and row.filename and
                not row.filename.startswith('/') and '\\' not in row.filename and
                all(part not in ('', '.', '..') for part in row.filename.split('/')),
                'Unsafe ZIP entry name')
        mode = stat.S_IFMT(row.external_attr >> 16)
        require(not row.is_dir() and mode in (0, stat.S_IFREG), 'Non-file ZIP entry')
        require(not row.flag_bits & 1, 'Encrypted ZIP entry')
        require(row.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED),
                'Unexpected APK compression method')
    result = {row.filename: row for row in rows}
    require(METADATA in result and result[METADATA].file_size <= CHUNK, 'Missing/oversized Git metadata')
    require('classes.dex' in result, 'Missing primary DEX')
    return result


def verify_payload(candidate, reference, *, replacements=()):
    """Strict by default; preflight accepts only the explicitly declared differences.

Reads every entry through zipfile, including CRC validation. A nonempty explicit
replacement set must equal the actual difference set; no unused allowances.
"""
    allowed = replacement_names(replacements)
    before = stamp(candidate), stamp(reference)
    differences = []
    with zipfile.ZipFile(candidate) as left, zipfile.ZipFile(reference) as right:
        a, b = entries(left), entries(right)
        require(a.keys() == b.keys(), 'ZIP entry names differ; reuse rejected')
        require(allowed <= a.keys(), 'Declared replacement is absent')
        for name in sorted(a):
            equal = a[name].file_size == b[name].file_size
            with left.open(a[name]) as x, right.open(b[name]) as y:
                while True:
                    xb, yb = x.read(CHUNK), y.read(CHUNK)
                    equal = equal and xb == yb
                    if not xb and not yb:
                        break
            if not equal:
                require(name in allowed, 'Undeclared payload difference: ' + name)
                differences.append(name)
    require(set(differences) == allowed, 'Declared replacements must exactly match actual differences')
    require(before == (stamp(candidate), stamp(reference)), 'Input changed during comparison')
    return {'entryCount': len(a), 'differentEntries': differences}


def compressed_payloads(path):
    """Fingerprint raw compressed streams, not ZIP headers/alignment/signatures."""
    before = stamp(path)
    result = {}
    with zipfile.ZipFile(path) as archive, Path(path).open('rb') as stream:
        for name, row in entries(archive).items():
            stream.seek(row.header_offset)
            header = stream.read(30)
            require(len(header) == 30 and header[:4] == b'PK\x03\x04', 'Invalid ZIP local header')
            name_size, extra_size = struct.unpack_from('<HH', header, 26)
            local_name = stream.read(name_size)
            encoding = 'utf-8' if row.flag_bits & 0x800 else 'cp437'
            require(local_name.decode(encoding) == name, 'Local/central ZIP names differ')
            require(struct.unpack_from('<H', header, 8)[0] == row.compress_type,
                    'Local/central compression methods differ')
            stream.seek(extra_size, os.SEEK_CUR)
            remaining = row.compress_size
            digest = hashlib.sha256()
            while remaining:
                block = stream.read(min(CHUNK, remaining))
                require(bool(block), 'Truncated compressed entry')
                digest.update(block)
                remaining -= len(block)
            result[name] = {'method': row.compress_type, 'compressedBytes': row.compress_size,
                            'sha256': digest.hexdigest()}
    require(stamp(path) == before, 'Input changed while fingerprinting compression')
    return result


def run_zip(arguments, cwd):
    # Exact argv, no shell, no ZIPOPT, no signing credentials or interactive input.
    result = subprocess.run([ZIP, *map(str, arguments)], cwd=cwd,
                            env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C'},
                            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True)
    require(result.returncode == 0, 'zip failed; no candidate published: ' + result.stdout)
    return result.stdout


def zopfli_deflate(payload):
    """Stdin/stdout-only encoding with ordinary worker defaults; no input filenames."""
    result = subprocess.run([PIGZ, *ZOPFLI_ARGUMENTS], input=payload,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C'})
    require(result.returncode == 0, 'Zopfli failed; no candidate published')
    wrapped = result.stdout
    require(len(wrapped) >= 18 and wrapped[:4] == b'\x1f\x8b\x08\x00',
            'Unexpected Zopfli gzip framing')
    require(struct.unpack('<II', wrapped[-8:]) ==
            (zlib.crc32(payload), len(payload) & 0xffffffff), 'Invalid Zopfli gzip trailer')
    raw = wrapped[10:-8]
    verify_deflate(raw, payload)
    return raw


def verify_deflate(raw, payload):
    decoder = zlib.decompressobj(-15)
    # Bound malformed encoder output to one byte beyond the expected payload.
    decoded = decoder.decompress(raw, len(payload) + 1)
    require(decoded == payload and decoder.eof and not decoder.unused_data and
            not decoder.unconsumed_tail, 'Zopfli raw DEFLATE does not round-trip exactly')


def rewrite_streams(source, destination, replacements):
    """Classic ZIP only: copy raw streams, rebuild headers, discard old signatures.

Never uses ZipFile's compressor. Canonical sizes replace optional data descriptors;
the central directory retains names, attributes, comments and non-ZIP64 extras.
Output is deliberately unsigned/unaligned, as with the default preparation path.
"""
    def check_extra(extra, *, local_padding=False):
        offset = 0
        while offset < len(extra):
            # zipalign can append 1–3 zero bytes outside a complete extra-field TLV.
            if local_padding and len(extra) - offset < 4 and not any(extra[offset:]):
                return
            require(len(extra) - offset >= 4, 'Truncated ZIP extra field')
            kind, size = struct.unpack_from('<HH', extra, offset)
            offset += 4 + size
            require(kind != 1 and offset <= len(extra), 'Unsupported ZIP64/malformed extra field')

    with zipfile.ZipFile(source) as archive, source.open('rb') as src, destination.open('xb') as dst:
        rows = entries(archive)
        require(replacements.keys() <= rows.keys(), 'Unknown stream replacement')
        require(len(rows) < 65535 and source.stat().st_size < 0xffffffff,
                'Selective compression requires a classic ZIP, not ZIP64')
        src.seek(archive.start_dir)
        central = []
        for row in rows.values():
            header = bytearray(src.read(46))
            require(len(header) == 46 and header[:4] == b'PK\x01\x02', 'Invalid central header')
            name_len, extra_len, comment_len = struct.unpack_from('<HHH', header, 28)
            tail = src.read(name_len + extra_len + comment_len)
            require(len(tail) == name_len + extra_len + comment_len, 'Truncated central header')
            check_extra(tail[name_len:name_len + extra_len])
            require(struct.unpack_from('<H', header, 34)[0] == 0 and
                    row.extract_version <= 20 and row.file_size < 0xffffffff and
                    row.compress_size < 0xffffffff, 'Unsupported selective ZIP entry')
            central.append((row, header, tail))
        end = src.read(22)
        require(len(end) == 22 and end[:4] == b'PK\x05\x06', 'Unsupported ZIP directory trailer')
        require(struct.unpack_from('<HHHH', end, 4) == (0, 0, len(rows), len(rows)),
                'Unsupported multidisk/ZIP64 directory')
        for row, header, tail in central:
            offset = dst.tell()
            src.seek(row.header_offset)
            local = bytearray(src.read(30))
            require(len(local) == 30 and local[:4] == b'PK\x03\x04', 'Invalid local header')
            name_len, extra_len = struct.unpack_from('<HH', local, 26)
            local_tail = src.read(name_len + extra_len)
            require(len(local_tail) == name_len + extra_len and
                    local_tail[:name_len] == tail[:struct.unpack_from('<H', header, 28)[0]],
                    'Local/central ZIP names differ')
            check_extra(local_tail[name_len:], local_padding=True)
            raw = replacements.get(row.filename)
            method = zipfile.ZIP_DEFLATED if raw is not None else row.compress_type
            size = len(raw) if raw is not None else row.compress_size
            flags = row.flag_bits & ~8  # Emit known sizes, without a data descriptor.
            if method == zipfile.ZIP_DEFLATED and row.compress_type != method:
                struct.pack_into('<H', local, 4, 20)
                struct.pack_into('<H', header, 6, 20)
            struct.pack_into('<HH', local, 6, flags, method)
            struct.pack_into('<III', local, 14, row.CRC, size, row.file_size)
            struct.pack_into('<HH', header, 8, flags, method)
            struct.pack_into('<III', header, 16, row.CRC, size, row.file_size)
            struct.pack_into('<I', header, 42, offset)
            dst.write(local)
            dst.write(local_tail)
            if raw is not None:
                dst.write(raw)
            else:
                remaining = size
                while remaining:
                    block = src.read(min(CHUNK, remaining))
                    require(bool(block), 'Truncated compressed stream')
                    dst.write(block)
                    remaining -= len(block)
        directory_offset = dst.tell()
        for _, header, tail in central:
            dst.write(header)
            dst.write(tail)
        directory_size = dst.tell() - directory_offset
        dst.write(struct.pack('<4s4H2IH', b'PK\x05\x06', 0, 0, len(rows), len(rows),
                              directory_size, directory_offset, len(archive.comment)))
        dst.write(archive.comment)
    destination.chmod(0o600)


def selectively_compress(staged, requested, *, include_application_notices=False,
                         baseline_encoder='Info-ZIP -9 (DEFLATE or STORE)'):
    notices = {UI_NOTICE, APPLICATION_NOTICE} if include_application_notices else {UI_NOTICE}
    eligible = sorted(name for name in requested if name in notices or
                      re.fullmatch(r'classes(?:[1-9][0-9]*)?\.dex', name))
    report = {'algorithm': 'zopfli/raw-deflate', 'arguments': list(ZOPFLI_ARGUMENTS),
              'settings': {'iterations': 5, 'threads': 'pigz default', 'blockSizeKiB': 4096},
              'defaultEncoder': baseline_encoder,
              'selection': 'strictly smaller than default stream; exact round-trip required',
              'entries': [], 'savedPayloadBytes': 0}
    if not eligible:
        return report
    require(Path(PIGZ).is_file(), 'Installed pigz/Zopfli is unavailable')
    tool_hash = sha256(PIGZ)
    report.update(executable=PIGZ, executableSha256=tool_hash)
    before = compressed_payloads(staged)
    replacements = {}
    with zipfile.ZipFile(staged) as archive:
        for name in eligible:
            row = archive.getinfo(name)
            payload = archive.read(row)
            raw = zopfli_deflate(payload)
            verify_deflate(raw, payload)
            selected = len(raw) < row.compress_size
            if selected:
                replacements[name] = raw
            report['entries'].append({'entry': name, 'payloadSha256': hashlib.sha256(payload).hexdigest(),
                                      'defaultMethod': row.compress_type,
                                      'defaultCompressedBytes': row.compress_size,
                                      'zopfliCompressedBytes': len(raw), 'selected': selected,
                                      'selectedMethod': 8 if selected else row.compress_type,
                                      'selectedCompressedBytes': len(raw) if selected else row.compress_size,
                                      'savedPayloadBytes': row.compress_size - len(raw) if selected else 0,
                                      'exactRoundTrip': True})
    require(sha256(PIGZ) == tool_hash, 'Compression tool changed during preparation')
    if replacements:
        rewritten = staged.with_name('selective.zip')
        rewrite_streams(staged, rewritten, replacements)
        verify_payload(rewritten, staged)
        after = compressed_payloads(rewritten)
        require(all(after[n] == info for n, info in before.items() if n not in replacements),
                'Selective compression changed an unselected stream')
        require(all(after[n]['method'] == 8 and after[n]['compressedBytes'] == len(raw) and
                    after[n]['sha256'] == hashlib.sha256(raw).hexdigest()
                    for n, raw in replacements.items()), 'Selected compressed stream mismatch')
        os.replace(rewritten, staged)
    report['savedPayloadBytes'] = sum(row['savedPayloadBytes'] for row in report['entries'])
    return report


def prepare_native_baseline(baseline, final_unsigned, output, *, selective_zopfli=False,
                            compress_application_notices=False):
    """NEW is authoritative; reuse only four byte-identical native DEFLATE streams."""
    require(not compress_application_notices or selective_zopfli,
            'Application notice compression requires selective Zopfli')
    incoming = (Path(baseline).absolute(), Path(final_unsigned).absolute())
    require(all(p.is_file() and not p.is_symlink() for p in incoming), 'Inputs must be regular nonsymlink files')
    old, final = (p.resolve(strict=True) for p in incoming)
    require(not os.path.samefile(old, final), 'Inputs must be distinct files')
    output = Path(output).absolute()
    require(output.parent.is_dir(), 'Output parent directory must already exist')
    output = output.parent.resolve(strict=True) / output.name
    require(not os.path.lexists(output) and output not in (old, final), 'Output already exists or aliases input')
    before = stamp(old), stamp(final)
    old_hash, final_hash = sha256(old), sha256(final)
    old_compressed, new_compressed = compressed_payloads(old), compressed_payloads(final)
    native_streams, native_receipts = {}, {}
    with zipfile.ZipFile(old) as a, zipfile.ZipFile(final) as b, old.open('rb') as stream:
        aa, bb = entries(a), entries(b)
        require({n for n in aa if n.startswith('lib/')} == NATIVE_ENTRIES and
                {n for n in bb if n.startswith('lib/')} == NATIVE_ENTRIES,
                'Both inputs must contain exactly the four retained ARM64 native entries')
        for name in sorted(NATIVE_ENTRIES):
            x, y = aa[name], bb[name]
            require(x.compress_type == zipfile.ZIP_DEFLATED, 'Baseline native stream must be DEFLATE')
            require(x.file_size == y.file_size, 'Native payload length mismatch: ' + name)
            original, current = a.read(x), b.read(y)
            digest = hashlib.sha256(original).hexdigest()
            require(digest == hashlib.sha256(current).hexdigest() and original == current,
                    'Native payload mismatch: ' + name)
            stream.seek(x.header_offset)
            header = stream.read(30)
            name_size, extra_size = struct.unpack_from('<HH', header, 26)
            stream.seek(name_size + extra_size, os.SEEK_CUR)
            raw = stream.read(x.compress_size)
            require(len(raw) == x.compress_size and hashlib.sha256(raw).hexdigest() ==
                    old_compressed[name]['sha256'], 'Baseline native stream changed')
            native_streams[name] = raw
            native_receipts[name] = {'uncompressedBytes': len(original), 'payloadSha256': digest,
                                     'compressedBytes': len(raw), 'compressedSha256': old_compressed[name]['sha256']}
    require(before == (stamp(old), stamp(final)), 'Input changed during native preflight')
    with tempfile.TemporaryDirectory(prefix='.reuse-apk-', dir=output.parent) as directory:
        staged = Path(directory) / 'candidate.apk'
        rewrite_streams(final, staged, native_streams)
        verify_payload(staged, final)
        initial = compressed_payloads(staged)
        require(all(initial[n] == info for n, info in new_compressed.items() if n not in NATIVE_ENTRIES),
                'Native reuse changed a NEW nonnative compressed stream')
        compression = selectively_compress(staged, set(new_compressed) - NATIVE_ENTRIES,
                                           include_application_notices=compress_application_notices,
                                           baseline_encoder='finalUnsigned stream; encoder inherited, not assumed') if selective_zopfli else None
        checked = verify_payload(staged, final)
        after = compressed_payloads(staged)
        selected = {r['entry'] for r in compression['entries'] if r['selected']} if compression else set()
        require(all(after[n] == old_compressed[n] for n in NATIVE_ENTRIES), 'Reused native stream mismatch')
        require(all(after[n] == info for n, info in new_compressed.items()
                    if n not in NATIVE_ENTRIES and n not in selected), 'NEW nonnative stream mismatch')
        require(before == (stamp(old), stamp(final)) and sha256(old) == old_hash and
                sha256(final) == final_hash and before == (stamp(old), stamp(final)),
                'Input changed before publication')
        report = {'schema': 'alldoc-native-baseline-compression/v1', 'nativeBaselineSha256': old_hash,
                  'finalUnsignedSha256': final_hash, 'verifiedEntryCount': checked['entryCount'],
                  'nativeEntries': native_receipts, 'nonNativeAuthority': 'finalUnsigned',
                  'compressedEntries': after, 'output': str(output), 'outputSha256': sha256(staged),
                  'outputBytes': staged.stat().st_size, 'requiresAlignmentWithoutRecompressionAndResigning': True}
        if compression is not None:
            report['selectiveCompression'] = compression
        with staged.open('rb') as stream:
            os.fsync(stream.fileno())
        os.link(staged, output)
        parent_fd = os.open(output.parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(parent_fd)
        finally:
            os.close(parent_fd)
    return report


def prepare(precompressed, final_unsigned, output, *, replacements, selective_zopfli=False):
    requested = replacement_names(replacements)
    require(bool(requested), 'Declare the exact DEX/metadata/UI-notice/baseline-profile replacements')
    incoming = (Path(precompressed).absolute(), Path(final_unsigned).absolute())
    require(all(p.is_file() and not p.is_symlink() for p in incoming), 'Inputs must be regular nonsymlink files')
    old, final = (p.resolve(strict=True) for p in incoming)
    require(not os.path.samefile(old, final), 'Inputs must be distinct files')
    output = Path(output).absolute()
    require(output.parent.is_dir(), 'Output parent directory must already exist')
    output = output.parent.resolve(strict=True) / output.name
    require(not os.path.lexists(output), 'Output already exists')
    require(output not in (old, final), 'Output must not replace an input')
    require(Path(ZIP).is_file(), 'System zip is unavailable')
    before = stamp(old), stamp(final)
    old_hash, final_hash = sha256(old), sha256(final)
    preflight = verify_payload(old, final, replacements=requested)
    original_compressed = compressed_payloads(old)
    unchanged = {name: value for name, value in original_compressed.items() if name not in requested}
    with tempfile.TemporaryDirectory(prefix='.reuse-apk-', dir=output.parent) as directory:
        work = Path(directory)
        staged = work / 'candidate.apk'
        shutil.copyfile(old, staged)
        staged.chmod(0o600)
        require(sha256(staged) == old_hash, 'Old APK changed while copying')
        replacement_hashes = {}
        with zipfile.ZipFile(final) as archive:
            for name in sorted(requested):
                replacement = work / name  # Only validated DEX and the exact metadata/asset paths.
                replacement.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(name) as source, replacement.open('xb') as destination:
                    shutil.copyfileobj(source, destination, CHUNK)
                replacement_hashes[name] = sha256(replacement)
        logs = [run_zip(['-d', staged, *sorted(requested)], work),
                run_zip(['-X', '-D', '-9', staged, *sorted(requested)], work)]
        checked = verify_payload(staged, final)
        compression = selectively_compress(staged, requested) if selective_zopfli else None
        if selective_zopfli:
            checked = verify_payload(staged, final)
        prepared_compressed = compressed_payloads(staged)
        require({name: value for name, value in prepared_compressed.items() if name not in requested} == unchanged,
                'An unchanged compressed stream changed; reuse rejected')
        require(before == (stamp(old), stamp(final)), 'Input changed during preparation')
        require(sha256(old) == old_hash and sha256(final) == final_hash, 'Input hash changed during preparation')
        require(before == (stamp(old), stamp(final)), 'Input changed during final hash check')
        report = {'schema': 'alldoc-reuse-apk-compression/v1', 'precompressedSourceSha256': old_hash,
                  'finalUnsignedSha256': final_hash, 'replacementSha256': replacement_hashes,
                  'preflightDifferences': preflight['differentEntries'], 'verifiedEntryCount': checked['entryCount'],
                  'unchangedCompressedEntries': unchanged, 'zipOutput': logs, 'output': str(output),
                  'outputSha256': sha256(staged), 'outputBytes': staged.stat().st_size,
                  'requiresAlignmentWithoutRecompressionAndResigning': True}
        if selective_zopfli:
            report['selectiveCompression'] = compression
        with staged.open('rb') as stream:
            os.fsync(stream.fileno())
        # Exclusive same-filesystem publication: even a late destination collision cannot overwrite.
        os.link(staged, output)
        parent_fd = os.open(output.parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(parent_fd)
        finally:
            os.close(parent_fd)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--precompressed', type=Path)
    mode.add_argument('--native-baseline', type=Path)
    parser.add_argument('--final-unsigned', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--replace-entry', action='append')
    parser.add_argument('--selective-zopfli', action='store_true',
                        help='Try lossless Zopfli for changed DEX/UI notices; keep only smaller streams')
    parser.add_argument('--compress-application-notices', action='store_true',
                        help='Native-baseline mode only: also try application notices with --selective-zopfli')
    args = parser.parse_args()
    if args.native_baseline:
        if args.replace_entry:
            parser.error('--native-baseline does not accept --replace-entry')
        if args.compress_application_notices and not args.selective_zopfli:
            parser.error('--compress-application-notices requires --selective-zopfli')
        report = prepare_native_baseline(args.native_baseline, args.final_unsigned, args.output,
                                         selective_zopfli=args.selective_zopfli,
                                         compress_application_notices=args.compress_application_notices)
    else:
        if not args.replace_entry or args.compress_application_notices:
            parser.error('--precompressed requires --replace-entry and cannot use --compress-application-notices')
        report = prepare(args.precompressed, args.final_unsigned, args.output,
                         replacements=args.replace_entry, selective_zopfli=args.selective_zopfli)
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    main()
