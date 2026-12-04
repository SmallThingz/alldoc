"""Receipt-only current signed current-cohort carry; no APK/tool/crypto/device execution."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent



def require(ok, message):
    if not ok:
        raise ValueError(message)


def read_pin(row):
    path = Path(row['path'])
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read()
        after = os.fstat(stream.fileno())
    identity = lambda st: (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns)
    require(identity(before) == identity(after) == identity(path.stat()), 'Receipt changed during read')
    require(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256'], 'Receipt pin differs')
    return raw


def produce(d):
    # Parse precisely the bytes that matched each retained receipt pin.
    record = lambda key: json.loads(read_pin(d[key]))
    read_pin(d['schema'])
    m, result, terminal, release, pair = (record(k) for k in
        ('unsignedMetadata', 'signResult', 'signTerminal', 'signRelease', 'signPair'))
    binding = record('signerBindings')
    require(d['cohortProfile']==binding['cohortProfile'] and d['cohortProfileHelper']==binding['cohortProfileHelper'], 'Carry/signer cohort profile differs')
    namespace={'__name__':'carry_current_source_profile','__file__':d['cohortProfileHelper']['path']}
    exec(compile(read_pin(d['cohortProfileHelper']),d['cohortProfileHelper']['path'],'exec'),namespace)
    cohort=namespace['source_view'](d['cohortProfile'],read_pin,require)
    namespace['metadata_view'](m,cohort,require)
    require(m['sdk']['helperSources']['cohortProfile']==d['cohortProfileHelper'], 'Carry SDK/source helper differs')
    before, after = record('signGuardsBefore'), record('signGuardsAfter')
    sdk, sdk_release = record('sdkResult'), record('sdkRelease')
    read_pin(d['signerSource']); read_pin(d['signerWrapper']); read_pin(d['signerCouncil'])
    require(m['status'] == sdk['status'] == 'PASS_UNSIGNED_CURRENT_COHORT_METADATA'
            and m['errors'] == sdk['errors'] == [] and sdk['exitCode'] == 0
            and sdk['metadata'] == d['unsignedMetadata'] and sdk_release['released'] is True
            and sdk_release['result'] == d['sdkResult'], 'Actual unsigned SDK closure differs')
    require(m['artifacts']['unsignedRoles'] == d['unsignedRoles'] == binding['unsignedRoles']
            and m['artifacts']['signedRoles'] is None and m['signing']['state'] == 'PENDING_ACTUAL_SIGNING'
            and m['signing']['verifiedCertificateSha256'] is None, 'Immutable unsigned metadata/roles differ')
    require(result['status'] == 'SIGN_CLOSED' and result['exitCode'] == terminal['exitCode'] == 0
            and result['signerLaunched'] is True and result['terminal'] == d['signTerminal']
            and result['signPair'] == d['signPair'] and result['bindings'] == d['signerBindings']
            and result['signer'] == d['signerSource'] and result['unsignedMetadata'] == d['unsignedMetadata']
            and result['unsignedRoles'] == d['unsignedRoles']
            and result['guardsAfter'] == d['signGuardsAfter'], 'Actual sign result/terminal/pair joins differ')
    require(release['released'] is True and release['freshNonblockingLockAcquired'] is True
            and release['guardsMatch'] is True and release['result'] == d['signResult']
            and after['matches'] is True and after['files'] == before, 'Actual sign guard/release closure differs')
    require([row['role'] for row in pair] == ['target', 'tests']
            and set(d['unsignedRoles']) == set(d['signedRoles']) == {'target', 'tests'}, 'Exact two roles required')
    certificate = '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
    require(d['certificateSha256'] == binding['expectedCertificateSha256'] ==
            m['signing']['expectedCertificateSha256'] == certificate, 'Actual certificate policy differs')
    roles = {}
    for row in pair:
        role = row['role']
        require(row['unsigned'] == d['unsignedRoles'][role] and row['apk'] == d['signedRoles'][role]
                and row['sourceSha256'] == row['unsigned']['sha256']
                and row['certificateSha256'] == certificate and row['payloadEquality'] is True
                and row['fullZipPayloadEquality'] is True and row['unsignedMetadata'] == d['unsignedMetadata']
                and row['alignmentResult'] == binding['alignmentResult'], 'Signed role/certificate/full payload carry differs')
        roles[role] = dict(unsigned=row['unsigned'], signed=row['apk'], certificateSha256=certificate,
            fullZipPayloadEquality=True, signResult=d['signResult'],
            signTerminal=d['signTerminal'], signRelease=d['signRelease'])
    return dict(schemaVersion=1, status='PASS_ACTUAL_SIGNED_ROLE_PAYLOAD_CARRY',
                unsignedMetadata=d['unsignedMetadata'], roles=roles, runtime='PENDING')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--descriptor-sha256', required=True)
    args = parser.parse_args()
    path = HERE / 'SIGNED-CARRY-DESCRIPTOR.json'
    d = json.loads(read_pin(dict(path=str(path), bytes=path.stat().st_size, sha256=args.descriptor_sha256)))
    require(d['scope'] == 'CURRENT_COHORT_SIGNED_CARRY_SOURCE' and all(isinstance(d.get(k),dict) for k in ('unsignedMetadata','signResult','signTerminal','signRelease','signPair','signerBindings','sdkResult','sdkRelease')), 'UNBOUND current-cohort SDK signed carry inputs')
    out = Path(d['expectedCarryOutput']['path']).parent
    require(out == HERE / 'carry-actual01', 'Use fixed fresh output')
    os.umask(0o077)
    out.mkdir(mode=0o700)  # Exclusive once, including failure evidence.
    record = dict(status='FAIL', deviceExecution=False, testsExecuted=False, toolsRun=False, errors=[])
    try:
        value = produce(d)
        raw = (json.dumps(value, indent=2) + '\n').encode()
        expected = d['expectedCarryOutput']
        require(len(raw) == expected['bytes'] and hashlib.sha256(raw).hexdigest() == expected['sha256'],
                'Deterministic current-cohort SDK signedCarry output differs')
        with Path(expected['path']).open('xb') as stream:
            stream.write(raw)
        record.update(status=value['status'], receipt=expected, runtime='PENDING', installationClaimed=False)
    except Exception as error:
        record['errors'].append(type(error).__name__ + ': ' + str(error))
    (out / 'CARRY-PRODUCTION.json').write_text(json.dumps(record, indent=2) + '\n')
    print(json.dumps(record))
    return 0 if not record['errors'] else 1


if __name__ == '__main__':
    sys.exit(main())
