#!/usr/bin/env python3
"""Inspect one retained R4 JUnit method and its direct DEX invokes as data only."""
import hashlib
import io
import json
import os
from pathlib import Path
import stat
import sys
import types
import zipfile

ROOT = Path('/workspace/alldoc')
APK = ROOT / '.work/qualification/markdown-caret-r4-stable-fullpair-20261203/signed-retained/tests-signed.apk'
APK_BYTES = 12180824
APK_SHA = '2a17ab1110ddf21542c7ff6941bb25605ec77edd8187941b790af16315a93c09'
META = ROOT / '.work/qualification/markdown-caret-r4-stable-fullpair-20261203/metadata-proposal/METADATA.json'
META_BYTES = 100973
META_SHA = '325ab4eb38c3de34f24a06279e21ca6761984c84ff8400674a48b29115c70725'
DEX_HELPER = ROOT / '.work/storage/source104-dex-parser-recovery01/dex_checks.py'
DEX_HELPER_BYTES = 16729
DEX_HELPER_SHA = '73d342bc6679c079680fa6b8b02043895a738f406699d86adabbb2c943043982'
AUDIT_HELPER = ROOT / '.tmp/repair-20261126/recovery-20261126/source49-junit-all-signatures-followup/audit_junit_signatures.py'
AUDIT_HELPER_BYTES = 8857
AUDIT_HELPER_SHA = 'ce6a47971726dd10cf6d9f3d6a2fd73939e809e58f3d57d69c1d99461f4d4abd'
OWNER = 'app.smallthingz.alldoc.ui.NativeReaderTextViewTest'
METHOD = 'horizontalChromeUsesAppPaletteAboveDocumentPaperWithoutMovingSource'
SELECTOR = OWNER + '#' + METHOD
DEX_NAME = 'classes16.dex'
DEX_BYTES = 17786768
DEX_SHA = 'e4ad348c971fa13fac2419e30977d3ea199e7250fbf972537390f4faadc42167'
OUTPUT = ROOT / '.work/qualification/r4-horizontal65-static-inspection-20261203/RESULT.json'
# Widths in 16-bit code units, for this one body only. Unsupported opcodes fail.
# https://source.android.com/docs/core/runtime/dalvik-bytecode
ONE = {0x00, 0x01, 0x04, 0x07, 0x1d, 0x1e, 0x21, 0x27, 0x28} | set(range(0x0a, 0x13)) | set(range(0x7b, 0x90)) | set(range(0xb0, 0xd0))
TWO = {0x02, 0x05, 0x08, 0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c, 0x1f, 0x20, 0x22, 0x23, 0x29} | set(range(0x2d, 0x3e)) | set(range(0x44, 0x6e)) | set(range(0x90, 0xb0)) | set(range(0xd0, 0xe3))
THREE = {0x03, 0x06, 0x09, 0x14, 0x17, 0x1b, 0x24, 0x25, 0x26, 0x2a, 0x2b, 0x2c} | set(range(0x6e, 0x73)) | set(range(0x74, 0x79))
INVOKES = dict(zip(range(0x6e, 0x73), ('virtual', 'super', 'direct', 'static', 'interface')))
INVOKES.update({op + 6: name + '/range' for op, name in list(INVOKES.items())})


def need(ok, message):
    if not ok:
        raise ValueError(message)


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def read_bound(path, size, expected):
    resolved = path.resolve(strict=True)
    with resolved.open('rb') as stream:
        before = os.fstat(stream.fileno())
        need(stat.S_ISREG(before.st_mode) and before.st_size == size, 'Input type/size differs: ' + str(path))
        raw = stream.read(size + 1)
        after = os.fstat(stream.fileno())
    fields = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    named = resolved.stat()
    need(all(getattr(before, k) == getattr(after, k) == getattr(named, k) for k in fields), 'Input changed during read: ' + str(path))
    need(len(raw) == size and digest(raw) == expected, 'Input SHA/size differs: ' + str(path))
    return raw, dict(path=str(path), resolvedPath=str(resolved), bytes=len(raw), sha256=digest(raw))


def load_module(raw, path, name):
    module = types.ModuleType(name)
    module.__file__ = str(path)
    exec(compile(raw, str(path), 'exec'), module.__dict__)
    return module


def direct_invokes(dex, method):
    code, units = method['code_offset'], method['instruction_units']
    registers = dex.unpack('<H', code)[0]
    start = code + 16
    dex.bounds(start, units * 2, data=True)
    body = dex.data[start:start + units * 2]
    def word(pc):
        need(0 <= pc < units, 'Truncated root instruction/payload at unit ' + str(pc))
        return dex.unpack('<H', start + pc * 2)[0]
    pc = 0
    calls, payloads, count = [], [], 0
    while pc < units:
        first = word(pc)
        op = first & 255
        if op == 0 and first:
            need(pc % 2 == 0, 'Unaligned root payload at unit ' + str(pc))
            size = word(pc + 1)
            if first == 0x0100:
                width = 4 + size * 2
            elif first == 0x0200:
                width = 2 + size * 4
            elif first == 0x0300:
                need(size in (1, 2, 4, 8), 'Unsupported array payload element width')
                elements = word(pc + 2) | (word(pc + 3) << 16)
                width = 4 + (size * elements + 1) // 2
            else:
                raise ValueError('Unsupported root payload 0x%04x at unit %d' % (first, pc))
            payloads.append(dict(codeUnitOffset=pc, tag=hex(first), instructionUnits=width))
        else:
            width = 1 if op in ONE else 2 if op in TWO else 3 if op in THREE else 5 if op == 0x18 else 0
            need(width > 0, 'Unsupported root opcode 0x%02x at unit %d' % (op, pc))
        need(pc + width <= units, 'Root instruction/payload overruns its code_item at unit ' + str(pc))
        if op in INVOKES:
            index = word(pc + 1)
            owner, proto, name = dex.unpack('<HHI', dex.table_offset('methods', index))
            if op <= 0x72:
                argc = first >> 12
                need(argc <= 5, 'Invalid 35c argument word count')
                packed = word(pc + 2)
                args = [(packed >> shift) & 15 for shift in (0, 4, 8, 12)] + [(first >> 8) & 15]
                args = args[:argc]
            else:
                argc, first_register = first >> 8, word(pc + 2)
                args = list(range(first_register, first_register + argc))
            need(all(reg < registers for reg in args), 'Root invoke register exceeds code_item registers')
            calls.append(dict(codeUnitOffset=pc, byteOffset=start + pc * 2, opcode='invoke-' + INVOKES[op],
                instructionHex=body[pc * 2:(pc + width) * 2].hex(), method_index=index,
                owner=dex.type(owner), name=dex.string(name), descriptor=dex.prototype(proto), argumentRegisters=args))
        pc += width
        count += 1
    return dict(instructionUnits=units, instructionSha256=digest(body), decodedItems=count,
                payloads=payloads, directInvocations=calls)


def inspect_one(report):
    apk_raw, report['apk'] = read_bound(APK, APK_BYTES, APK_SHA)
    meta_raw, report['retainedMetadata'] = read_bound(META, META_BYTES, META_SHA)
    meta = json.loads(meta_raw)
    report['existingSelectedInventoryContainsTarget'] = SELECTOR in meta['selectedMethods']
    owner_row = meta['ownerDefinitions'][OWNER]
    need(owner_row['dex'] == DEX_NAME, 'Retained owner DEX differs')
    dex_raw, report['dexHelper'] = read_bound(DEX_HELPER, DEX_HELPER_BYTES, DEX_HELPER_SHA)
    audit_raw, report['auditHelper'] = read_bound(AUDIT_HELPER, AUDIT_HELPER_BYTES, AUDIT_HELPER_SHA)
    dex = load_module(dex_raw, DEX_HELPER, 'retained_r4_dex65')
    prior = sys.modules.get('dex_checks')
    prior_path = sys.path[:]
    sys.modules['dex_checks'] = dex
    try:
        audit = load_module(audit_raw, AUDIT_HELPER, 'retained_r4_junit65')
        need(audit.dex is dex, 'Audit did not bind the exact pinned DEX helper')
    finally:
        sys.path[:] = prior_path
        if prior is None:
            sys.modules.pop('dex_checks', None)
        else:
            sys.modules['dex_checks'] = prior
    with zipfile.ZipFile(io.BytesIO(apk_raw), 'r') as archive:
        entries = archive.infolist()
        need(len(entries) <= dex.MAX_ZIP_ENTRIES, 'APK entry limit')
        roots = [e for e in entries if dex._DEX_NAME.fullmatch(e.filename)]
        need(0 < len(roots) <= dex.MAX_DEX_FILES and len({e.filename for e in roots}) == len(roots), 'Root DEX count/duplicates')
        need(any(e.filename == 'classes.dex' for e in roots), 'Primary DEX absent')
        need(sum(e.file_size for e in roots) <= dex.MAX_TOTAL_DEX_BYTES, 'Root DEX size limit')
        matches = [e for e in roots if e.filename == DEX_NAME]
        need(len(matches) == 1 and matches[0].file_size == DEX_BYTES and not matches[0].flag_bits & 1, 'Owner DEX ZIP role differs')
        with archive.open(matches[0], 'r') as stream:
            content = stream.read(DEX_BYTES + 1)
    need(len(content) == DEX_BYTES and digest(content) == DEX_SHA, 'Owner DEX size/SHA differs')
    report['ownerDex'] = dict(name=DEX_NAME, bytes=len(content), sha256=digest(content))
    data = dex._Dex(content)
    offset = data.table_offset('classes', owner_row['class_def_index'])
    owner, flags, _, _, _, annotations, class_data, _ = data.unpack('<8I', offset)
    actual_owner = dict(dex=DEX_NAME, descriptor=data.type(owner), access_flags=flags,
        class_def_index=owner_row['class_def_index'], class_def_offset=offset, class_data_offset=class_data)
    need(actual_owner == owner_row and actual_owner['descriptor'] == dex._class_name(OWNER), 'Actual ClassDef differs from pinned owner')
    need(flags & dex.PUBLIC and not flags & (dex.PRIVATE | dex.PROTECTED | dex.ABSTRACT | dex.INTERFACE), 'Owner is not public/concrete')
    report['ownerDefinition'] = actual_owner
    found = data.selected_methods(owner, class_data, {METHOD})
    need(set(found) == {METHOD}, 'Exact defined public virtual ()V target is absent')
    method = found[METHOD]
    kinds = audit.junit_methods(data, annotations).get(method['method_index'], [])
    need(kinds == ['Test'] and not audit.method_errors(method['descriptor'], method['access_flags'], method['code_offset'], 'Test'), 'Target is not a valid runtime JUnit Test')
    report['method'] = dict(method, dex=DEX_NAME, owner=OWNER, runtimeJUnitAnnotations=kinds)
    report['rootBody'] = direct_invokes(data, method)
    report['fixtureEntryInvocations'] = [row for row in report['rootBody']['directInvocations'] if
        row['name'] in ('launchReaderTestActivity', 'launchReaderTestActivity$default') or
        (row['owner'] == 'Landroidx/test/core/app/ActivityScenario;' and row['name'] == 'launch')]
    report['namedDirectFixtureEntryFound'] = bool(report['fixtureEntryInvocations'])
    report['status'] = 'PASS_EXACT_R4_METHOD_DATA'


def main():
    report = dict(status='FAIL_EXACT_R4_METHOD_DATA', selector=SELECTOR,
        scope='One exact retained R4 TEST method; direct body/annotation/invoke data only.',
        sourceReference=dict(checkpoint='66438e2724f48ddf77d440dd99dc2e6670538667',
            path='app/src/androidTest/java/app/smallthingz/alldoc/ui/NativeReaderTextViewTest.kt',
            sha256='76369988d8af35f232026677835bfe7b8942fcf3f32403ee0b3b3c28084d1899', referenceOnly=True),
        sourceCompiledIdentityClaimed=False, r6AbiClaimed=False, installedStateClaimed=False,
        testsExecuted=False, apkOrNativeCodeExecuted=False, sdkToolsUsed=False,
        limits=['Other DEX bodies/classes and the global JUnit inventory are not re-audited.',
                'Root calls are encoded method references, not reached-call or dispatch proof.',
                'Helper/lambda/callback bodies and transitive fixture launch/teardown are not inspected.',
                'No ART, control-flow, exception-handler or debug-program verification is claimed.',
                'Unsupported root instruction formats fail; no low-byte opcode search or signature guess.',
                'No R6 binary ABI, source-to-compiled identity, installation or runtime result is established.'])
    try:
        inspect_one(report)
    except Exception as error:
        report['error'] = type(error).__name__ + ': ' + str(error)
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    raw = (json.dumps(report, indent=2, sort_keys=True) + '\n').encode()
    with OUTPUT.open('xb') as stream:
        stream.write(raw)
    print(json.dumps(dict(path=str(OUTPUT), bytes=len(raw), sha256=digest(raw), status=report['status'])))
    return 0 if report['status'] == 'PASS_EXACT_R4_METHOD_DATA' else 1


if __name__ == '__main__':
    raise SystemExit(main())
