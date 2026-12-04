"""Pinned Timer compiler custody/acceptance checks; no recovery or producer execution."""
import hashlib
import json
import os
from pathlib import Path
import runpy
import zipfile

HERE = Path(__file__).resolve().parent


def require(value, message):
    if not value:
        raise RuntimeError(message)


def pin(path):
    path = Path(path)
    require(path.is_file() and path.resolve(strict=True) == path, 'Nonphysical input: ' + str(path))
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        after = os.fstat(stream.fileno())
    require((before.st_size, before.st_mtime_ns, before.st_ctime_ns) ==
            (after.st_size, after.st_mtime_ns, after.st_ctime_ns), 'Input changed during read')
    return dict(path=str(path), bytes=after.st_size, sha256=digest)


def verify(row):
    actual = pin(row['path'])
    require(all(actual[k] == row[k] for k in ('path', 'bytes', 'sha256')), 'Pin differs: ' + row['path'])
    return actual


def read(row):
    verify(row)
    return json.loads(Path(row['path']).read_text())


def emit(directory, name, value):
    path = Path(directory) / name
    with path.open('x') as stream:
        json.dump(value, stream, indent=2)
        stream.write('\n')
    return pin(path)


def approved(acceptance, digest):
    require(pin(acceptance)['sha256'] == digest, 'Acceptance pin differs')
    receipt = json.loads(Path(acceptance).read_text())
    source = json.loads((HERE / 'SOURCE-PINS.json').read_text())
    require(receipt['decision'] == 'ACCEPT' and receipt['scope'] == 'timer10-runtime-packaging-fresh-qualification',
            'Require exact Maxwell compiler-code/source acceptance')
    for name, row in source['bundle'].items():
        require(verify(row)['sha256'] == receipt['sha256'].get(name), 'Council bundle differs: ' + name)
    require(receipt['sha256'].get('SOURCE-PINS.json') == pin(HERE / 'SOURCE-PINS.json')['sha256'],
            'Council source manifest differs')
    bindings = json.loads((HERE / 'BINDINGS.json').read_text())
    require(bindings['state'] == 'SEALED_FRESH_SOURCE', 'Unsealed binding')
    custody_snapshot(bindings)
    return bindings


def custody_snapshot(bindings):
    roles = read(bindings['guardRoleMap'])
    custody = read(roles['custodyMap'])
    require(custody['status'] == 'VERIFIED_EXACT_OLD_APK_BYTES_REFERENCE_RETAINED_LOOSE_PATHS_ABSENT',
            'Stage3 custody state differs')
    post = read(roles['postcheck'])
    require(post['status'] == 'INDEPENDENT_POST_RETIREMENT_READBACK_MATCH' and post['lockReleased'] is True,
            'Stage3 terminal/release is not bound')
    for row in roles['proofPins']:
        verify(row)
    cloud = read(bindings['canonicalBClosure'])
    require(cloud['test'] == custody['newCanonicalTest'] and cloud['app'] == custody['preservedRawRoles'][-1],
            'Canonical B current APP/TEST association differs')
    canonical = [v for v in cloud.values() if isinstance(v, dict) and {'path','bytes','sha256'} <= v.keys()]
    retained = read(cloud['retention'])
    canonical += [r['durable'] for r in retained['proofCopies']]
    require(roles['canonicalBProofPins'] == canonical, 'Canonical B proof set omitted or relabeled')
    canonical_proofs = [verify(row) for row in canonical]
    current = read(roles['currentCanonicalClosure'])
    current_retained = read(current['retention'])
    current_proofs = [v for v in current.values() if isinstance(v, dict) and {'path','bytes','sha256'} <= v.keys()]
    current_proofs += [r['durable'] for r in current_retained['proofCopies']]
    require(roles['currentCanonicalProofPins'] == current_proofs, 'Current f109 proof set differs')
    current_proofs = [verify(row) for row in current_proofs]
    manifest = read(custody['manifest'])
    durable = read(roles['durableVerification'])
    require(durable['status'] == 'ALL_TWO_DURABLE_REFERENCE_FRAMES_RAW_ROUNDTRIP_VERIFIED',
            'Durable roundtrip verification differs')
    require(len(roles['rawRoles']) == 8 and len(roles['archivedRoles']) == 2,
            'Require current eight live signed roles and two archived roles')
    require(roles['rawRoles'][:7] == custody['preservedRawRoles'] + [custody['newCanonicalTest']] and
            roles['rawRoles'][7] == read(roles['currentCanonicalClosure'])['test'],
            'Current canonical TEST or preserved role omitted')
    require(roles['archivedRoles'] == custody['archivedRoles'], 'Archive role associations differ')
    result = dict(raw=[verify(row) for row in roles['rawRoles']], archived=[], proofs=roles['proofPins'],
                  canonicalBProofs=canonical_proofs, currentCanonicalProofs=current_proofs)
    for role in roles['archivedRoles']:
        require(role['rawPathExpectedAbsent'] is True and not os.path.lexists(role['originalPath']),
                'Retired raw role reappeared or was relabeled')
        require(role['storage'] == 'standard-zstd-reference' and role['originalBytes'] > 0 and
                len(role['originalSha256']) == 64, 'Original raw identity missing')
        entries = [r for r in manifest['entries'] if r['original']['path'] == role['originalPath']]
        trips = [r for r in durable['roundTrips']
                 if r['independentDurableRestore'] is True and
                 r['restored']['sha256'] == role['originalSha256'] and
                 all(r['sourceFrame'][k] == role['patch'][k] for k in ('path','bytes','sha256'))]
        require(len(entries) == len(trips) == 1, 'Archive/raw proof association differs')
        entry, trip = entries[0], trips[0]
        require(entry['expectedRecoveredBytes'] == role['originalBytes'] and
                entry['expectedRecoveredSha256'] == role['originalSha256'] and entry['patch'] == role['patch'] and
                all(entry['requiredLooseBase'][k] == role['base'][k] for k in ('path','bytes','sha256')) and
                trip['rawBytesShaMatch'] is True and trip['byteComparisonMatch'] is True and
                trip['restored']['bytes'] == role['originalBytes'] and
                all(trip['sourceFrame'][k] == role['patch'][k] for k in ('path','bytes','sha256')) and
                all(trip['base'][k] == role['base'][k] for k in ('path','bytes','sha256')),
                'Durable proof does not bind this exact base/frame/raw role')
        result['archived'].append(dict(originalPath=role['originalPath'], originalBytes=role['originalBytes'],
            originalSha256=role['originalSha256'], patch=verify(role['patch']), base=verify(role['base'])))
    return result


def verify_ui(bindings):
    """Maintained c13 producer proof plus its retained compile jar, data only."""
    producer = bindings['uiProducer']
    for key in ('raw','outputs','result','abi'): verify(producer[key])
    verify(bindings['proofHelper'])
    logical = Path(producer['logicalDestination'])
    physical = Path(producer['physicalDestination'])
    def proof_pin(path):
        path = Path(path)
        resolved = path.resolve(strict=True)
        if path != resolved:
            matches = [pair for pair in bindings['uiProducerAliases']
                       if path.is_relative_to(pair['logicalRoot']) and
                       resolved == Path(pair['physicalRoot']) / path.relative_to(pair['logicalRoot'])]
            require(len(matches) == 1, 'Unexpected producer alias or relative suffix differs')
        actual = pin(resolved)
        return dict(actual, path=str(path))
    helper = runpy.run_path(bindings['proofHelper']['path'])
    helper['verify_producer'].__globals__['DEST'] = logical
    digest = helper['verify_producer'](Path(producer['phase']), producer, physical, proof_pin)
    jar = verify(bindings['uiCompileJar'])
    output = read(producer['outputs'])
    expected = {r['relativePath']:r for r in output['destination']['files'] if r['relativePath'].endswith('.class')}
    own_r = verify(bindings['uiOwnRJar'])
    own_r_logical = Path(bindings['uiOwnRJarProducerPath'])
    own_r_rows = [r for r in output['libraries'] if r['path'] == str(own_r_logical)]
    require(len(own_r_rows) == 1 and proof_pin(own_r_logical) == own_r_rows[0] and
            str(own_r_logical.resolve(strict=True)) == own_r['path'],
            'Own UI R.jar is not the exact retained producer library')
    producer_classes = len(expected)
    with zipfile.ZipFile(own_r['path']) as resources:
        resource_names = resources.namelist()
        require(len(resource_names) == len(set(resource_names)), 'Duplicate own UI R.jar entries')
        generated = {}
        for name in resource_names:
            if name.endswith('.class'):
                data = resources.read(name)
                generated[name] = dict(bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
    require(not set(expected).intersection(generated), 'Producer and own UI R.jar classes overlap')
    expected.update(generated)
    with zipfile.ZipFile(jar['path']) as archive:
        names = archive.namelist()
        classes = [name for name in names if name.endswith('.class')]
        require(len(names) == len(set(names)) and set(classes) == set(expected), 'Retained UI jar class set differs')
        for name in classes:
            data = archive.read(name)
            require(len(data) == expected[name]['bytes'] and hashlib.sha256(data).hexdigest() == expected[name]['sha256'],
                    'Retained UI jar class bytes differ from producer or own R.jar')
    return dict(destinationSha256=digest, compileJar=jar, ownRJar=own_r,
                producerClassEntries=producer_classes, generatedRClassEntries=len(generated), classEntries=len(expected),
                producer=producer, outcome='VERIFIED_REUSE_NOT_RECOMPILED')
