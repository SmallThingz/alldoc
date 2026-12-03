#!/usr/bin/env python3
"""Independent pinned APP-data structural join; no APK execution or signing gate."""
import hashlib
import io
import json
from pathlib import Path
import sys
import types
import zipfile

ROOT = Path('/workspace/alldoc')
STAGES = Path('/dev/shm/alldoc-control8a-build-c64cc5a')
APKS = {
    'baselineR6': dict(path=str(STAGES/'app-only-r6-66438e2/.work/qualification/r6-app-only-consumer-20261203/frozen-app/app-unsigned.apk'),
        bytes=34331588, sha256='ff7a6a13671748e376806fe9f908140e037d37f72ef2b7d87a4eebe4d9dc7a23'),
    'selectionF8': dict(path=str(STAGES/'app-only-selection-f8e9246/.work/qualification/selection-f8-app-only-consumer-20261203/frozen-app/app-unsigned.apk'),
        bytes=34331844, sha256='0aaf5dd8f19798621829c1a9069f33daa71671cf00baeaaf7ed60c698bb27009'),
}
HELPERS = {
    'walker65': dict(path=str(ROOT/'.work/source-proposals/r6-horizontal-grain-runtime-preparation-20261203/static65/inspect.py'),
        bytes=11864, sha256='ac257eb289e470e815416c48c3515f581f6d956c910545adfe1b07d9c830690f'),
    'dex': dict(path=str(ROOT/'.work/storage/source104-dex-parser-recovery01/dex_checks.py'),
        bytes=16729, sha256='73d342bc6679c079680fa6b8b02043895a738f406699d86adabbb2c943043982'),
    'audit': dict(path=str(ROOT/'.tmp/repair-20261126/recovery-20261126/source49-junit-all-signatures-followup/audit_junit_signatures.py'),
        bytes=8857, sha256='ce6a47971726dd10cf6d9f3d6a2fd73939e809e58f3d57d69c1d99461f4d4abd'),
}
CONTROLLER = 'Lapp/smallthingz/alldoc/ui/NativePageSelectionController;'
PAGES = 'Lapp/smallthingz/alldoc/ui/NativeReaderPages;'
SELECTION = 'Lapp/smallthingz/alldoc/ui/NativeReaderPageSelection;'
WANTED = {CONTROLLER: ('fixedBoundary', 'beginHandle', 'moveTo'), PAGES: ('doubleTapPage',)}
# Source hypotheses only. Every actual descriptor/index is decoded from each APK.
FIXED_SHAPE = '(' + SELECTION + 'Z)Landroid/graphics/PointF;'
DOUBLE_SHAPE = '(FF)Z'
OUTPUT = ROOT/'.work/qualification/f8-selection-binary-join-20261203/RESULT.json'


def need(ok, message):
    if not ok:
        raise ValueError(message)


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def module(raw, path, name):
    value = types.ModuleType(name)
    value.__file__ = str(path)
    exec(compile(raw, str(path), 'exec'), value.__dict__)
    return value


def load_helpers(report):
    pin = HELPERS['walker65']
    # This bootstrap reads source only; the imported module's guarded main never runs.
    path = Path(pin['path'])
    with path.open('rb') as stream:
        raw = stream.read(pin['bytes'] + 1)
    need(len(raw) == pin['bytes'] and digest(raw) == pin['sha256'], 'Pinned walker source differs')
    walker = module(raw, path, 'reused_static65_helpers')
    dex_raw, dex_pin = walker.read_bound(Path(HELPERS['dex']['path']), HELPERS['dex']['bytes'], HELPERS['dex']['sha256'])
    audit_raw, audit_pin = walker.read_bound(Path(HELPERS['audit']['path']), HELPERS['audit']['bytes'], HELPERS['audit']['sha256'])
    dex = walker.load_module(dex_raw, Path(dex_pin['path']), 'selection_join_dex')
    prior, prior_path = sys.modules.get('dex_checks'), sys.path[:]
    sys.modules['dex_checks'] = dex
    try:
        audit = walker.load_module(audit_raw, Path(audit_pin['path']), 'selection_join_audit')
        need(audit.dex is dex, 'Audit reader did not bind the pinned DEX reader')
    finally:
        sys.path[:] = prior_path
        if prior is None:
            sys.modules.pop('dex_checks', None)
        else:
            sys.modules['dex_checks'] = prior
    report['helpers'] = dict(walker65=pin, dex=dex_pin, audit=audit_pin)
    return walker, dex, audit


def code_item(data, dex, offset, prototype_index, flags):
    # Same maintained code_item bounds, with incoming words from the actual prototype.
    _, _, parameters = data.unpack('<III', data.table_offset('protos', prototype_index))
    types_ = []
    if parameters:
        data.bounds(parameters, 4, data=True, alignment=4)
        count = data.u32(parameters)
        need(count <= 65535, 'Prototype parameter bound')
        data.bounds(parameters + 4, count * 2, data=True)
        types_ = [data.type(data.unpack('<H', parameters + 4 + i * 2)[0]) for i in range(count)]
    expected = (0 if flags & dex.STATIC else 1) + sum(2 if value in ('J', 'D') else 1 for value in types_)
    data.bounds(offset, 16, data=True, alignment=4)
    registers, incoming, _, tries, debug, size = data.unpack('<HHHHII', offset)
    need(size > 0 and registers >= incoming and incoming == expected, 'Invalid root code_item size/incoming words')
    data.bounds(offset + 16, size * 2, data=True)
    if tries:
        data.bounds(offset + 16 + size * 2, (size % 2) * 2 + tries * 8 + 1, data=True)
    if debug:
        data.bounds(debug, 1, data=True)
    return dict(code_offset=offset, instruction_units=size, incomingRegisterWords=incoming,
                parameterTypes=types_, isStatic=bool(flags & dex.STATIC))


def inspect_class(data, dex, audit, walker, dex_pin, index, row):
    owner, flags, _, _, _, _, class_data, _ = row
    descriptor = data.type(owner)
    result = dict(descriptor=descriptor, access_flags=flags, class_def_index=index,
        class_def_offset=data.table_offset('classes', index), class_data_offset=class_data,
        dex=dex_pin, methods={name: [] for name in WANTED[descriptor]})
    if not class_data:
        result['structureLimit'] = 'Target class has no encoded method data'
        return result
    for method_index, access, code, proto, name in audit.encoded_methods(data, owner, class_data):
        if name not in result['methods']:
            continue
        method = dict(method_index=method_index, access_flags=access, descriptor=data.prototype(proto),
            code_offset=code, rootDecodeStatus='INCONCLUSIVE_NO_CONCRETE_BODY')
        result['methods'][name].append(method)
        if not code or access & (dex.NATIVE | dex.ABSTRACT):
            continue
        method.update(code_item(data, dex, code, proto, access))
        try:
            method['body'] = walker.direct_invokes(data, method)
            method['rootDecodeStatus'] = 'OBSERVED'
        except ValueError as error:
            if not str(error).startswith(('Unsupported root opcode ', 'Unsupported root payload ', 'Unsupported array payload ')):
                raise
            method['rootDecodeStatus'] = 'INCONCLUSIVE_UNSUPPORTED_INSTRUCTION'
            method['structureLimit'] = str(error)
    return result


def inspect_apk(role, pin, walker, dex, audit):
    raw, actual = walker.read_bound(Path(pin['path']), pin['bytes'], pin['sha256'])
    result = dict(role=role, apk=actual, byteDataStatus='PASS', classes={name: [] for name in WANTED})
    with zipfile.ZipFile(io.BytesIO(raw), 'r') as archive:
        entries = archive.infolist()
        need(len(entries) <= dex.MAX_ZIP_ENTRIES, 'APK ZIP entry limit')
        roots = [entry for entry in entries if dex._DEX_NAME.fullmatch(entry.filename)]
        names = [entry.filename for entry in roots]
        need(0 < len(roots) <= dex.MAX_DEX_FILES and 'classes.dex' in names and len(names) == len(set(names)), 'Root DEX count/duplicates')
        need(sum(entry.file_size for entry in roots) <= dex.MAX_TOTAL_DEX_BYTES, 'Root DEX total size bound')
        for entry in sorted(roots, key=lambda item: (len(item.filename), item.filename)):
            need(112 <= entry.file_size <= dex.MAX_DEX_BYTES and not entry.flag_bits & 1, 'Unsupported root DEX size/encryption')
            with archive.open(entry, 'r') as stream:
                content = stream.read(dex.MAX_DEX_BYTES + 1)
            need(len(content) == entry.file_size, 'Incomplete root DEX read')
            data = dex._Dex(content)
            dex_pin = dict(name=entry.filename, bytes=len(content), sha256=digest(content))
            # Locate just these two ClassDefs. No global class/method inventory is emitted.
            for index in range(data.tables['classes'][0]):
                row = data.unpack('<8I', data.table_offset('classes', index))
                descriptor = data.type(row[0])
                if descriptor in WANTED:
                    result['classes'][descriptor].append(inspect_class(data, dex, audit, walker, dex_pin, index, row))
    return result


def root(role, owner, name):
    definitions = role['classes'][owner]
    if len(definitions) != 1:
        return None
    methods = definitions[0]['methods'][name]
    return methods[0] if len(methods) == 1 and methods[0]['rootDecodeStatus'] == 'OBSERVED' else None


def calls(method, owner, names):
    return [] if method is None else [row for row in method['body']['directInvocations']
        if row['owner'] == owner and row['name'] in names]


def compare(roles):
    before, after = roles['baselineR6'], roles['selectionF8']
    fixed = root(after, CONTROLLER, 'fixedBoundary')
    old_pages, new_pages = root(before, PAGES, 'doubleTapPage'), root(after, PAGES, 'doubleTapPage')
    old_callers = {name: root(before, CONTROLLER, name) for name in ('beginHandle', 'moveTo')}
    new_callers = {name: root(after, CONTROLLER, name) for name in ('beginHandle', 'moveTo')}
    new_calls = {name: calls(method, CONTROLLER, {'fixedBoundary'}) for name, method in new_callers.items()}
    old_calls = {name: calls(method, CONTROLLER, {'fixedBoundary'}) for name, method in old_callers.items()}
    new_clear = calls(new_pages, CONTROLLER, {'clear', 'clear$default'})
    old_clear = calls(old_pages, CONTROLLER, {'clear', 'clear$default'})
    old_definitions = before['classes'][CONTROLLER]
    expected = dict(
        allRequestedRootsAvailable=all(method is not None for method in [fixed, old_pages, new_pages, *old_callers.values(), *new_callers.values()]),
        newFixedBoundarySourceShape=fixed is not None and fixed['descriptor'] == FIXED_SHAPE and not fixed['isStatic'],
        newFixedBoundaryIsPrivate=fixed is not None and bool(fixed['access_flags'] & 2),
        newAnchorCallCounts=len(new_calls['beginHandle']) == 2 and len(new_calls['moveTo']) == 1,
        newAnchorDescriptors=fixed is not None and all(row['descriptor'] == fixed['descriptor'] for rows in new_calls.values() for row in rows),
        baselineHasNoFixedBoundaryDefinition=len(old_definitions) == 1 and not old_definitions[0]['methods']['fixedBoundary'],
        baselineHasNoFixedBoundaryCalls=not any(old_calls.values()),
        pagesDoubleTapShapes=old_pages is not None and new_pages is not None and old_pages['descriptor'] == new_pages['descriptor'] == DOUBLE_SHAPE,
        baselineDirectClearObserved=bool(old_clear), newNoDirectClearObserved=new_pages is not None and not new_clear)
    return dict(status='OBSERVED' if all(expected.values()) else 'INCONCLUSIVE', expectations=expected,
        newAnchorDirectInvocations=new_calls, baselineAnchorDirectInvocations=old_calls,
        baselineDoubleTapDirectClear=old_clear, newDoubleTapDirectClear=new_clear,
        newFixedBoundarySelectionGetterReferences=calls(fixed, SELECTION, {'getQueried', 'getStartQueryY', 'getEndQueryY'}),
        interpretation='Root encoded-reference structure only; missing/ambiguous/optimized structure is inconclusive, not an APP failure.')


def main():
    report = dict(status='INCONCLUSIVE', inspectionDataStatus='PENDING', sourceCompiledIdentityClaimed=False,
        appFailureClaimed=False, signingGate=False, physicalReplacement=False, apkOrNativeCodeExecuted=False,
        sdkToolsUsed=False, testsExecuted=False, installedStateClaimed=False,
        sourceReferences={'Controller': 'f0456d96303fbbe1c993019b70d05b8bfffece592ff7f6b6b8d1a6ebc81e6895',
                          'Pages': 'e87e1d1370d6a214abf658c0523254de9fd12a1914add90f48ca9c7aa5ab1d85'},
        limits=['Only four named method roots and their encoded direct invokes are inspected.',
                'Owner ClassDefs are located across root DEX entries; no global new class/JUnit inventory is emitted.',
                'No helper/lambda/callback/transitive reachability, dispatch, ART or exception/debug verification.',
                'Getters may be optimized or replaced by field access; their absence is not a failed expectation.',
                'Obfuscation/inlining/missing or ambiguous structure yields INCONCLUSIVE.',
                'No source-to-compiled identity, R6 ABI compatibility, physical gesture, Copy or runtime claim.'])
    try:
        walker, dex, audit = load_helpers(report)
        report['roles'] = {role: inspect_apk(role, pin, walker, dex, audit) for role, pin in APKS.items()}
        report['inspectionDataStatus'] = 'PASS'
        report['join'] = compare(report['roles'])
        report['status'] = report['join']['status']
    except Exception as error:
        report['status'] = 'FAIL_INSPECTION_DATA'
        report['inspectionDataStatus'] = 'FAIL'
        report['error'] = type(error).__name__ + ': ' + str(error)
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    payload = (json.dumps(report, indent=2, sort_keys=True) + '\n').encode()
    with OUTPUT.open('xb') as stream:
        stream.write(payload)
    print(json.dumps(dict(path=str(OUTPUT), bytes=len(payload), sha256=digest(payload), status=report['status'])))
    return 1 if report['inspectionDataStatus'] == 'FAIL' else 0


if __name__ == '__main__':
    raise SystemExit(main())
