"""Render, but do not execute, the maintained one-row focused11 TEST signer."""
import hashlib
import json
import os
from pathlib import Path

HERE = Path(__file__).resolve().parent
DONOR = Path('/workspace/alldoc/.work/qualification/native-ui-ddab-fullpair-build-20261203/signer-bound.py')
HELPER = Path('/workspace/alldoc/.tmp/repair-20261126/recovery-20261126/packaging-current/package_candidate.py')
REPORT = HERE / 'UNSIGNED-TEST-METADATA.json'
OUT = HERE / 'onepass-actual/signed'


if __name__ == '__main__':
    os.umask(0o077)
    report_raw = REPORT.read_bytes()
    metadata = json.loads(report_raw)
    assert metadata['status'] == 'PASS_FOCUSED11_UNSIGNED_TEST_METADATA'
    assert metadata['sourceCheckpoint'] == 'ed8e56dad9487e65b08fb040fa7b51fd7ea72eca'
    assert metadata['appSourceCheckpoint'] == 'f8e924662a50a14834f31ce77b688e803d82f128'
    assert metadata['actualNamespaceJUnitTests'] == metadata['expectedNamespaceJUnitTests'] == len(metadata['selectors']) == 11
    assert metadata['nativeAbsent'] and metadata['appMetadataReusedViaSignedPayloadEquality']
    assert not metadata['appRescanned'] and not metadata['appResigned']
    assert metadata['nativeUiOutcome'] == 'SKIPPED_VERIFIED_CURRENT_R6_REUSE'
    assert metadata['retainedSignedApp']['sha256'] == '4a7629a5933cdb771de644b17197673c0dc023f526af48f4c20dc143397d1599'
    assert metadata['retainedAppMetadata']['sha256'] == '139cb731baeb20b88d1772a777a8753885455af08af29b3856a96b431cee99d1'
    test = metadata['unsignedTest']
    assert test['bytes'] == 2445564 and test['sha256'] == 'dca7e1b9e2b7b2bc29ce54be643aa86e67964a7aed85c9bd8a0187ab3b6cda68'
    assert test['path'] == '/dev/shm/alldoc-control8a-build-c64cc5a/app-only-selection-f8e9246/.work/qualification/focused11-doubletap-test-02-20261203/frozen-test/test-unsigned.apk'
    raw = DONOR.read_bytes()
    assert hashlib.sha256(raw).hexdigest() == '3b93bce383e9ec6b38f2092832432b0c4fbfbf9e51adc5e900d0b04c25dcbd07'
    helper_sha = 'fc4510d43f9b1cb0edde1d67ff8690134829def0005cb6907cb3b96e80babedb'
    assert hashlib.sha256(HELPER.read_bytes()).hexdigest() == helper_sha
    script = raw.decode()
    base = 'app/build/qualification-retained/ddab-r3-app-test-01'
    original_pair = (f'    (root / "{base}/app-unsigned.apk", "target"),\n'
                     f'    (root / "{base}/test-unsigned.apk", "tests"),')
    replacements = {
        'helpers = runpy.run_path(str(root / ".tmp/repair-20261126/recovery-20261126/packaging-current/package_candidate.py"))':
            f'assert hashlib.sha256(Path({str(HELPER)!r}).read_bytes()).hexdigest() == {helper_sha!r}, "Retained helper changed"\n'
            'helpers = runpy.run_path(str(root / ".tmp/repair-20261126/recovery-20261126/packaging-current/package_candidate.py"))',
        f'out.parent == root / "{base}" and out.name == "signed"': f'out == Path({str(OUT)!r})',
        original_pair: f'    (Path({test["path"]!r}), "tests"),',
        "    assert sys.argv[2:] == ['--tests-only']\n    pairs = [pairs[1]]":
            '    raise RuntimeError("Require the one focused11 TEST-only signing invocation")',
        'signature_entry = re.compile(r"META-INF/(?:MANIFEST\\.MF|[^/]+\\.(?:SF|RSA|DSA|EC))", re.I)\n': '',
        ' if not signature_entry.fullmatch(n)': '',
        'receipts = []': (
            f'assert hashlib.sha256(Path({str(REPORT)!r}).read_bytes()).hexdigest() == '
            f'{hashlib.sha256(report_raw).hexdigest()!r}, "focused11 unsigned metadata changed"\n'
            f'expected_inputs = {{{test["path"]!r}: {test["sha256"]!r}}}\n'
            'assert len(pairs) == 1 and pairs[0][1] == "tests"\n'
            'for source, role in pairs:\n'
            '    assert helpers["sha"](source) == expected_inputs[str(source)], "Frozen TEST changed"\n'
            'receipts = []'),
        '        original_hash = helpers["sha"](source)': (
            '        original_hash = helpers["sha"](source)\n'
            '        assert original_hash == expected_inputs[str(source)], "Frozen TEST changed"'),
    }
    for original, replacement in replacements.items():
        assert script.count(original) == 1, 'Maintained signer source anchor differs'
        script = script.replace(original, replacement)
    first = script.index('credentials = ')
    end = script.index('pairs = ', first)
    setup = script[first:end]
    script = script[:first] + script[end:]
    rendered = script.replace('receipts = []', setup + 'receipts = []', 1).encode()
    destination = HERE / 'effective-focused11-test-signer.py'
    with destination.open('xb') as stream:
        stream.write(rendered)
    print(json.dumps(dict(path=str(destination), bytes=len(rendered), sha256=hashlib.sha256(rendered).hexdigest(),
                          unsignedTest=test, retainedSignedApp=metadata['retainedSignedApp'])))
