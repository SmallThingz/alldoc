"""Exact primary R7 source/custody/council guards. Runtime use only after admission."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat

HERE = Path(__file__).resolve().parent
ROOT = Path('/workspace/alldoc')
SCOPE = 'primary-r7-ui-one-app-source'


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def pin(path):
    path = Path(path)
    require(path.is_file() and path.resolve(strict=True) == path, 'Nonphysical file: ' + str(path))
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        first = os.fstat(fd)
        require(stat.S_ISREG(first.st_mode), 'Regular input required')
        digest = hashlib.sha256()
        count = 0
        while True:
            data = os.read(fd, 65536)
            if not data:
                break
            digest.update(data)
            count += len(data)
        last = os.fstat(fd)
    finally:
        os.close(fd)
    named = path.stat()
    fields = ('st_dev', 'st_ino', 'st_size', 'st_mode', 'st_mtime_ns', 'st_ctime_ns')
    require(count == first.st_size and all(getattr(first, k) == getattr(last, k) == getattr(named, k) for k in fields),
            'Input changed during read: ' + str(path))
    return dict(path=str(path), bytes=count, sha256=digest.hexdigest())


def verify(row):
    actual = pin(row['path'])
    require(all(actual[k] == row[k] for k in ('path', 'bytes', 'sha256')), 'Pin differs: ' + row['path'])
    return actual


def guarded(row):
    actual = verify(row)
    info = Path(row['path']).stat()
    return dict(actual, device=info.st_dev, inode=info.st_ino, mode=stat.S_IMODE(info.st_mode), mtimeNs=info.st_mtime_ns)


def read(row):
    verify(row)
    return json.loads(Path(row['path']).read_text())


def emit(directory, name, value):
    path = Path(directory) / name
    with path.open('x') as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write('\n')
        stream.flush()
        os.fsync(stream.fileno())
    fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
    return pin(path)


def approved(args):
    acceptance = pin(args.acceptance.resolve(strict=True))
    require(acceptance['sha256'] == args.acceptance_sha256, 'Council SHA differs')
    council = read(acceptance)
    source = json.loads((HERE / 'SOURCE-PINS.json').read_text())
    require(council['decision'] == 'ACCEPT' and council['scope'] == SCOPE, 'Exact source council required')
    for name, row in source['bundle'].items():
        require(verify(row)['sha256'] == council['sha256'].get(name), 'Council bundle differs: ' + name)
    require(council['sha256'].get('SOURCE-PINS.json') == pin(HERE / 'SOURCE-PINS.json')['sha256'],
            'Source manifest differs')
    b = json.loads((HERE / 'BINDINGS.json').read_text())
    require(b['state'] == 'SEALED_PRIMARY_R7_SOURCE' and b['requestedTasks'] ==
            [':app:compileDebugKotlin', ':app:compileDebugJavaWithJavac', ':app:bundleDebugClassesToCompileJar'], 'Wrong scope')
    return b, acceptance


def resource_admission(args, b, mode, phase):
    receipt = pin(args.resource_admission.resolve(strict=True))
    require(receipt['sha256'] == args.resource_admission_sha256, 'Resource receipt SHA differs')
    r = read(receipt)
    require(r['executionAdmission'] is True and r['scope'] == SCOPE and r['mode'] == mode and
            r['phase'] == str(phase) and r['bindingsSha256'] == pin(HERE / 'BINDINGS.json')['sha256'],
            'Fresh phase-specific Main/resource admission differs')
    require(set(r['additionalBytesRequired']) == {'/workspace/alldoc', '/dev/shm'}, 'Root and SHM ledgers required')
    for path, amount in r['additionalBytesRequired'].items():
        require(type(amount) is int and amount >= 0, 'Resource amount must be a nonnegative integer, not bool')
        require(shutil.disk_usage(path).free >= amount, 'Free space below accepted phase ledger: ' + path)
    return receipt


def ui_receipt(args, b):
    actual = pin(args.ui_receipt.resolve(strict=True))
    require(actual['sha256'] == args.ui_receipt_sha256, 'UI source receipt SHA differs')
    require(actual == b['actualUiSourceReceipt'], 'Different actual UI source receipt')
    r = read(actual)
    require(str(Path(actual['path']).parent) == b['uiSource'] and r['sourceDirectory'] == b['uiSource'] and
            r['state'] == 'VERIFIED_BUILD_INPUTS' and r['sourceProjectionTree'] == b['uiTree'] and
            r['sourcePinSha256'] == b['uiManifest']['sha256'] and r['codePatchSha256'] == b['ownedPatch']['sha256'] and
            r['buildInputs'] == 1387 and r['allSourceFiles'] == 1441 and r['buildOrRuntimeQualification'] is False,
            'Actual Newton R7 source reconstruction receipt differs')
    return actual


def custody(b):
    roles = read(b['custodyRoles'])
    base = read(roles['custodyMap'])
    current = read(roles['currentCanonicalClosure'])
    require(len(roles['rawRoles']) == 8 and roles['archivedRoles'] == base['archivedRoles'], 'Current keeper roles differ')
    require(roles['rawRoles'][:7] == base['preservedRawRoles'] + [base['newCanonicalTest']] and
            roles['rawRoles'][7] == current['test'], 'Current f109/raw8 association differs')
    result = dict(raw=[verify(r) for r in roles['rawRoles']], archived=[], proofs=[])
    for key in ('proofPins', 'canonicalBProofPins', 'currentCanonicalProofPins'):
        result['proofs'] += [verify(r) for r in roles[key]]
    manifest = read(base['manifest'])
    durable = read(roles['durableVerification'])
    require(read(roles['postcheck'])['lockReleased'] is True, 'Closed custody required')
    for role in roles['archivedRoles']:
        require(role['rawPathExpectedAbsent'] is True and not os.path.lexists(role['originalPath']), 'Retired raw reappeared')
        entries = [x for x in manifest['entries'] if x['original']['path'] == role['originalPath']]
        trips = [x for x in durable['roundTrips'] if x['independentDurableRestore'] is True and
                 x['restored']['sha256'] == role['originalSha256'] and
                 all(x['sourceFrame'][k] == role['patch'][k] for k in ('path', 'bytes', 'sha256'))]
        require(len(entries) == len(trips) == 1, 'Exact independent archive join required')
        entry, trip = entries[0], trips[0]
        require(entry['patch'] == role['patch'] and entry['expectedRecoveredBytes'] == role['originalBytes'] and
                entry['expectedRecoveredSha256'] == role['originalSha256'] and
                all(entry['requiredLooseBase'][k] == role['base'][k] for k in ('path', 'bytes', 'sha256')) and
                trip['rawBytesShaMatch'] is True and trip['byteComparisonMatch'] is True and
                trip['restored']['bytes'] == role['originalBytes'] and
                all(trip['base'][k] == role['base'][k] for k in ('path', 'bytes', 'sha256')), 'Archive recovery identity differs')
        result['archived'].append(dict(frame=verify(role['patch']), base=verify(role['base'])))
    return result


def retired_five(b):
    data = read(b['legacyFiveCustody'])
    require(len(data['roles']) == 5 and data['actualRemovedAllocatedBytes'] == 82866176 and
            data['currentEightRawTwoArchivesUnchanged'] is True, 'Retired-five custody identity differs')
    for row in data['roles']:
        require(row['originalPathExpectedAbsent'] is True and not os.path.lexists(row['originalPath']) and
                row['recordedAliasTargetExpectedAbsent'] is True and not Path(row['recordedAlias']).exists(),
                'Retired historical APK has reappeared')
        require(str(Path(row['recordedAlias']).resolve(strict=False)) == row['originalPath'],
                'Historical alias no longer names its recorded absent target')
    return dict(archive=verify(data['archive']), manifest=verify(data['entryManifest']),
                custody=verify(b['legacyFiveCustody']), proofs=[verify(r) for r in b['legacyFiveProofs']])


def snapshot(b):
    own_manifest = pin(HERE/'SOURCE-PINS.json')
    own_bundle = [guarded(r) for r in read(own_manifest)['bundle'].values()]
    ui_map = read(b['uiInventory'])['files']
    ui = []
    for name, expected in ui_map.items():
        actual = pin(Path(b['uiSource']) / name)
        require(actual['bytes'] == expected['bytes'] and actual['sha256'] == expected['sha256'], 'R7 source differs: ' + name)
        ui.append(guarded(actual))
    preserved = []
    for inventory in b['preservedInventories']:
        data = read(inventory['record'])
        rows = data[inventory['key']] if inventory.get('key') else data
        if inventory['kind'] == 'ui-files':
            rows = [dict(row, path=str(Path(inventory['root']) / row['relativePath'])) for row in rows['files']]
        preserved += [guarded(row) for row in rows]
    def summary(rows):
        return dict(files=len(rows), physicalMetadataAndContentSha256=hashlib.sha256(
            json.dumps(rows, sort_keys=True, separators=(',', ':')).encode()).hexdigest())
    return dict(protected=[guarded(r) for r in b['protected']], products=[guarded(r) for r in b['products']],
                heldNative=[guarded(r) for r in b['heldNative3']], native4=[guarded(r) for r in b['native4']],
                uiSource=summary(ui), uiManifest=guarded(b['uiManifest']), preserved=summary(preserved), custody=custody(b),
                legacyFive=retired_five(b),
                references=[verify(r) for r in b['immutableReferences']],
                packet=guarded(own_manifest), bundle=own_bundle)


def staged_inputs(b):
    inventory = read(pin(Path(b['stage']) / 'SCOPED-INPUTS.json'))
    require(inventory['projectCommit'] == b['projectCommit'] and inventory['projectTree'] == b['projectTree'], 'Stage authority differs')
    result = []
    for row in inventory['files']:
        result.append(verify(row))
    return result


def common_args(parser):
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--resource-admission', type=Path, required=True)
    parser.add_argument('--resource-admission-sha256', required=True)
    parser.add_argument('--ui-receipt', type=Path, required=True)
    parser.add_argument('--ui-receipt-sha256', required=True)
