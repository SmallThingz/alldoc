"""One retained SDK/JUnit inspection of the closed focused11 TEST, never the APP."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
OPS = Path('/workspace/alldoc/.work/source-proposals/focused11-doubletap-test-consumer-20261203').resolve(strict=True)
ROOT = Path('/workspace/alldoc/.work/qualification/selection-f8-app-signed-retained-01')
PHASE = Path('/dev/shm/alldoc-control8a-build-c64cc5a/app-only-selection-f8e9246/.work/qualification/focused11-doubletap-test-02-20261203')
OUT = HERE / 'UNSIGNED-TEST-METADATA.json'
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
CERT = '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
OWNERS = {'app.smallthingz.alldoc.ui.NativePageSelectionControllerTest': 6,
          'app.smallthingz.alldoc.ui.PageTextSelectionTest': 2,
          'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest': 2,
          'app.smallthingz.alldoc.ui.PdfCrossPageScanPinchTest': 1}


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def shape(row):
    return {key: row[key] for key in ('path', 'bytes', 'sha256')}


def inspect(report, frozen_sha):
    evidence = report['inputs'] = {}

    def read(path, sha=None, expected=None):
        path = Path(path)
        require(path.resolve(strict=True) == path and path.is_file() and path.stat().st_size <= 2097152,
                f'Require physical bounded receipt/source: {path}')
        raw = path.read_bytes()
        row = dict(path=str(path), bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())
        require((sha is None or row['sha256'] == sha) and (expected is None or row == shape(expected)),
                f'Receipt/source changed: {path}')
        evidence[str(path)] = row
        return raw

    def receipt(row):
        return json.loads(read(row['path'], expected=row))

    bindings = json.loads(read(OPS / 'BINDINGS.json', '821d1b076128d1195d1326b4d04e20e915c05d9fab6954d30045cf68ff38e051'))
    require(bindings['phase'] == str(PHASE), 'Wrong focused11 phase')
    frozen_path = PHASE / 'FROZEN-PAIR.json'
    frozen = json.loads(read(frozen_path, frozen_sha))
    result, complete = receipt(frozen['assemblyResult']), receipt(frozen['assemblyComplete'])
    released = json.loads(read(PHASE / 'LOCK-RELEASED.json'))
    require(result == complete and result['status'] == 'FOCUSED_TEST_ASSEMBLED' and result['exitCode'] == 0
            and released['released'] is True and released['result'] == frozen['assemblyResult']
            and released['frozenPair'] == evidence[str(frozen_path)], 'Require closed successful assembly/release')
    for key in ('appSourceCheckpoint', 'appSourceTree', 'testSourceCheckpoint', 'testSourceTree'):
        require(result[key] == frozen[key] == bindings[key], f'Assembly source identity differs: {key}')
    source, manifest = receipt(bindings['sourcePins']), receipt(bindings['selectors'])
    receipt(bindings['sourceCouncil'])
    # Preserve named history and current archive custody without restoring retired outputs.
    history_pins = {key: bindings[key] for key in
                    ('priorOperationalHistory', 'priorFailedSourceSnapshot', 'priorFailureCouncil',
                     'sourceHistory', 'previousTestCloudClosure')}
    history = {key: receipt(row) for key, row in history_pins.items()}
    require(history['priorOperationalHistory']['actualSession'] == 55573
            and history['priorOperationalHistory']['exitCode'] == 1
            and history['priorOperationalHistory']['lockReleased'] is True,
            'Preserve closed predecessor failure as failure')
    custody = receipt(bindings['custodyReceipts'][0])
    require(bindings['custodyReceipts'][0]['sha256'] ==
            'ce930e7be96ce4232ac0805f33117d403d89064c255bc3fa340773744f994f02'
            and custody['archivedRoles'] == bindings['archivedSignedKeepers']
            and len(bindings['archivedSignedKeepers']) == 2
            and custody['preservedRawRoles'] + [custody['newCanonicalTest']] == bindings['signedKeepers']
            and custody['newCanonicalTest'] == bindings['previousSignedTest']
            and bindings['previousSignedTest']['sha256'] ==
            '79ec4885703221142dc9d0bc134a091e005dee8a2093c404b99c48285227635c',
            'Current seven raw/two archive custody mapping differs')
    for row in bindings['custodyGuards']:
        read(row['path'], expected=row)
    require(not any(os.path.lexists(path) for path in bindings['expectedAbsent']),
            'Archive-backed historical loose paths must stay absent')
    reserve_path = Path('/workspace/alldoc/.work/qualification/r6-needed-capacity-proposal-20261203/R4-RESERVE-RELEASE.json')
    reserve = json.loads(read(reserve_path,
        '21339fdcbf5f48f6ac9fd482660aab763caed9b18708ee58602eb48f3d7e015a'))
    require(reserve['lockReleased'] is True and reserve['exitCode'] == 0,
            'Retained reserve release differs')
    selectors = manifest['selectors']
    require(source['scope'] == manifest['scope'] == 'SELECTION8_RETURN2_PDF1_REDUCED_TEST'
            and source['testSourceCheckpoint'] == bindings['testSourceCheckpoint']
            and source['testSourceTree'] == bindings['testSourceTree']
            and source['selectors'] == dict(bindings['selectors'], mode=384)
            and source['expectedOwnedTestAnnotations'] == manifest['expectedSourceTestCount'] == 11
            and source['expectedOwnedTestAnnotationsByClass'] == manifest['sourceAnnotationCounts'] == OWNERS
            and len(selectors) == len(set(selectors)) == 11
            and {r['className'] + '#' + r['method'] for r in source['testMethods']} == set(selectors)
            and all(sum(s.split('#')[0] == owner for s in selectors) == count for owner, count in OWNERS.items())
            and (source['sourceFileCount'], source['kotlinFileCount'], source['javaFileCount'], source['sourceBytes'])
                == (18, 15, 3, 234308), 'Require exact accepted focused11 source/selector closure')
    app, test = frozen['app'], frozen['test']
    require(app == result['app'] == bindings['retainedApp']
            and test == result['test'] and test['path'] == str(PHASE / 'frozen-test/test-unsigned.apk')
            and test['bytes'] == 2445564 and test['sha256'] == 'dca7e1b9e2b7b2bc29ce54be643aa86e67964a7aed85c9bd8a0187ab3b6cda68'
            and frozen['focusedSourceClosure'] == result['focusedSourceClosure'] == bindings['sourcePins']
            and frozen['appMetadata'] == bindings['retainedAppMetadata']
            and frozen['archiveNativePins'] == bindings['archiveNativePins'], 'Frozen APP/TEST/native identity differs')
    output_meta = receipt(frozen['testMetadata'])
    require(frozen['testMetadata'] == result['testMetadata']
            and output_meta['applicationId'] == 'app.smallthingz.alldoc.test'
            and output_meta['variantName'] == 'debugAndroidTest' and len(output_meta['elements']) == 1
            and output_meta['elements'][0]['filters'] == [], 'TEST output metadata differs')
    before, after = receipt(frozen['guardsBefore']), receipt(frozen['guardsAfter'])
    require(after['matches'] is True and before['inputs'] == after['inputs']
            and all(row in before['inputs'] for row in bindings['signedKeepers']), 'Assembly keeper bookends differ')
    for key in ('guardsBefore', 'guardsAfter', 'sourceAudits', 'nativeUiProof', 'rotation', 'freshness'):
        require(frozen[key] == result[key], f'Assembly proof join differs: {key}')
    expected_kotlin = sorted(row['path'] for row in source['kotlinSources'])
    expected_java = sorted([row['path'] for row in source['javaSources']] + [bindings['generatedTestBuildConfig']['path']])
    methods = [{key: row[key] for key in ('className', 'method', 'sha256')} for row in source['testMethods']]
    audits = {}
    for name, pin in frozen['sourceAudits'].items():
        audit = audits[name] = receipt(pin)
        require(audit['allowed'] is True and audit['sourcePinsSha256'] == bindings['sourcePins']['sha256']
                and audit['expectedOwnedTestAnnotations'] == 11 and audit['expectedOwnedTestAnnotationsByClass'] == OWNERS
                and audit['selectedMethods'] == methods and audit['expectedKotlinSources'] == expected_kotlin
                and audit['expectedJavaSources'] == expected_java and audit['kotlinSources'] == expected_kotlin
                and audit['generatedTestBuildConfig'] == bindings['generatedTestBuildConfig'], 'Source audit differs')
        if name != 'FOCUSED-SOURCES.json':
            require(audit['atCompile'] is True and audit['kotlinJavaSources'] == audit['javacSources'] == expected_java
                    and audit['appCompileJar']['path'] == bindings['appCompileJar']
                    and any(Path(p).resolve() == Path(bindings['appCompileJar']).resolve()
                            for p in audit['orderedTestLibraries']), 'Compiler closure/APP jar differs')
    require(set(audits) == {'FOCUSED-SOURCES.json', 'FOCUSED-KOTLIN-SOURCES.json', 'FOCUSED-JAVA-SOURCES.json'}
            and audits['FOCUSED-KOTLIN-SOURCES.json']['appCompileJar'] == audits['FOCUSED-JAVA-SOURCES.json']['appCompileJar'],
            'Require graph and both compiler audits')
    producer = bindings['uiProducer']
    rows = {key: producer[key] for key in ('raw', 'outputs', 'result')}
    ui = receipt(frozen['nativeUiProof'])
    reuse = receipt(ui['reuseAudit'])
    require(ui['outcome'] == 'SKIPPED_VERIFIED_CURRENT_R6_REUSE' and ui['producer'] == result['producer'] == rows
            and ui['compileStore'] == producer['phase'] and ui['assemblyStore'] == str(PHASE)
            and ui['focusedSourceClosure'] == bindings['sourcePins'] and ui['terminal'] == result['terminal']
            and reuse['allowed'] is True and reuse['producer'] == producer
            and reuse['sourcePinsSha256'] == bindings['sourcePins']['sha256'], 'Current R6 UI reuse proof differs')
    require(receipt(result['terminal'])['exitCode'] == 0 and receipt(result['graph'])['allowed'] is True, 'Terminal/graph differs')
    receipt(frozen['rotation'])
    receipt(frozen['freshness'])
    # Carry the closed APP SDK result through its already verified full ZIP payload equality.
    baseline = json.loads(read(ROOT / 'ARTIFACT-MANIFEST.json', '12e3a0d23b9e5b93dcff743352576f37624283764e181075482ec90cd2a44f8e'))
    app_sdk = receipt(baseline['unsignedMetadata'])
    pair = json.loads(read(ROOT / 'proofs/pair.json'))
    require(len(pair) == 1 and pair[0]['role'] == 'target' and pair[0]['sourceSha256'] == app['sha256']
            and pair[0]['apk']['sha256'] == bindings['signedApp']['sha256']
            and pair[0]['apk']['bytes'] == bindings['signedApp']['bytes']
            and pair[0]['certificateSha256'] == baseline['certificateSha256'] == CERT and pair[0]['payloadEquality'] is True
            and baseline['app'] == bindings['signedApp'] and baseline['unsignedApp'] == app_sdk['unsignedApp'] == app
            and baseline['signedPayloadEquality'] is True and app_sdk['status'] == 'PASS_F8_UNSIGNED_APP_METADATA'
            and app_sdk['native4Verified'] and app_sdk['nativeElf16KiBVerified']
            and app_sdk['appConstructorAbi']['status'] == 'PASS_CURRENT_R6_APP_CONSTRUCTOR_ABI'
            and app_sdk['native'] == frozen['archiveNativePins']
            and app_sdk['nativeUiAbi'] == producer['abi']
            and app_sdk['sourceCheckpoint'] == bindings['appSourceCheckpoint']
            and app_sdk['sourceTree'] == bindings['appSourceTree']
            and app_sdk['publicUiCommit'] == '88484a3e5e65c53e693f870ac7452d5ff2d2831c'
            and app_sdk['projectionTree'] == '0ec232da4a34e6a359d91ee00463ce04a1cef7db'
            and (app_sdk['minSdkVersion'], app_sdk['targetSdkVersion']) == (28, 37), 'Retained APP SDK/parity proof differs')
    adapter_path = Path('/dev/shm/alldoc-control8a-build-c64cc5a/app-only-07a92b7/.work/qualification/app-only-consumer-07a92b7-test-recovery-20261203/focused-metadata-proposal/focused_metadata.py')
    raw = read(adapter_path, 'ede65cdbacd80739167ad078f89d3a5ddd60ff1f9a03b9cd1746a5784b11beea')
    adapter = dict(__name__='focused11_retained_adapter', __file__=str(adapter_path))
    exec(compile(raw, str(adapter_path), 'exec'), adapter)
    donor = adapter['load_donor'](evidence)
    dex = donor['load_helper']('dex_checks', evidence)
    junit, junit_sha = adapter['load_junit_inventory'](donor, dex, evidence)
    legacy = donor['load_helper']('retained_native', evidence)

    def keeper_guards():
        actual = []
        for row in bindings['signedKeepers']:
            with donor['regular'](Path(row['path'])).open('rb') as stream:
                actual.append(adapter['artifact_pin'](stream, Path(row['path'])))
        require(len(actual) == 7 and actual == bindings['signedKeepers'], 'Seven live ROOT keeper hashes differ')
        return actual

    report['keepersBefore'] = keeper_guards()
    legacy.check_unsigned(test['path'])
    with donor['regular'](Path(test['path'])).open('rb') as stream:
        require(adapter['artifact_pin'](stream, Path(test['path'])) == test, 'Frozen TEST hash differs')
        stream.seek(0)
        annotations = junit(stream, set(selectors))
        stream.seek(0)
        selected = dex.inspect_apk(stream, sorted(OWNERS), selectors)
        stream.seek(0)
        with zipfile.ZipFile(stream) as archive:
            require(not any(not i.is_dir() and (i.filename.startswith('lib/') or i.filename.endswith('.so'))
                            for i in archive.infolist()), 'TEST must contain no native payload')
        require(adapter['artifact_pin'](stream, Path(test['path'])) == test, 'TEST changed during inspection')
    require(annotations['status'] == 'PASS' and annotations['runtimeAnnotationCounts'].get('Test') == 11
            and annotations['requiredSelectorCount'] == 11 and set(annotations['annotatedTests']) == set(selectors)
            and not any(annotations[key] for key in ('methodFailures', 'classFailures', 'missingRequiredTests'))
            and set(selected['selectors']) == set(selectors), 'Exact11 namespace JUnit inventory/signatures/constructors differ')
    aapt = '/workspace/android-sdk/build-tools/37.0.0/aapt'
    env = dict(os.environ, JAVA_HOME='/workspace/tools/jdk21')
    badging = subprocess.check_output([aapt, 'dump', 'badging', test['path']], env=env, text=True)
    xml = subprocess.check_output([aapt, 'dump', 'xmltree', test['path'], 'AndroidManifest.xml'], env=env, text=True)
    registrations = []
    for block in re.findall(r'(?ms)^    E: instrumentation .*?(?=^    E: |\Z)', xml):
        name = re.findall(r'android:name\(0x01010003\)="([^"]+)"', block)
        target = re.findall(r'android:targetPackage\(0x01010021\)="([^"]+)"', block)
        require(len(name) == len(target) == 1, 'Instrumentation attributes differ')
        registrations.append([name[0], target[0]])
    expected = [['androidx.test.runner.AndroidJUnitRunner', 'app.smallthingz.alldoc'],
                ['app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$Reader', 'app.smallthingz.alldoc'],
                ['app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$AndroidX', 'app.smallthingz.alldoc.test']]
    require("package: name='app.smallthingz.alldoc.test'" in badging and "sdkVersion:'28'" in badging
            and "targetSdkVersion:'37'" in badging and registrations == expected, 'TEST package/SDK/runner differs')
    with donor['regular'](Path(test['path'])).open('rb') as stream:
        require(adapter['artifact_pin'](stream, Path(test['path'])) == test, 'TEST changed during SDK read')
    report['keepersAfter'] = keeper_guards()
    require(not any(os.path.lexists(path) for path in bindings['expectedAbsent']),
            'Archived historical loose paths reappeared during inspection')
    for path, row in list(evidence.items()):
        read(path, expected=row)
    report.update(unsignedTest=test, retainedSignedApp=bindings['signedApp'], retainedUnsignedApp=app,
                  retainedAppManifest=evidence[str(ROOT / 'ARTIFACT-MANIFEST.json')], retainedAppMetadata=baseline['unsignedMetadata'],
                  appMetadataReusedViaSignedPayloadEquality=True, appRescanned=False, appResigned=False,
                  sourceCheckpoint=bindings['testSourceCheckpoint'], sourceTree=bindings['testSourceTree'],
                  appSourceCheckpoint=bindings['appSourceCheckpoint'], appSourceTree=bindings['appSourceTree'],
                  frozenPair=evidence[str(frozen_path)], focusedSourceClosure=bindings['sourcePins'],
                  selectorManifest=bindings['selectors'], selectors=selectors, ownerCounts=OWNERS,
                  expectedNamespaceJUnitTests=11, actualNamespaceJUnitTests=annotations['runtimeAnnotationCounts']['Test'],
                  junit=annotations, effectiveJUnitHelperSha256=junit_sha, selectedMethods=selected['selectors'],
                  ownerDefinitions={owner: selected['defined_classes'][owner] for owner in OWNERS}, dexFiles=selected['dex_files'],
                  nativeAbsent=True, nativeUiProof=frozen['nativeUiProof'], nativeUiOutcome=ui['outcome'],
                  nativeUiAbi=producer['abi'], minSdkVersion=28, targetSdkVersion=37,
                  instrumentation=registrations, badging=badging, manifestXml=xml, certificateSha256=CERT,
                  priorFailureHistory=history_pins, archivedSignedKeepers=bindings['archivedSignedKeepers'],
                  custodyReceipts=bindings['custodyReceipts'], custodyGuardPins=bindings['custodyGuards'],
                  historicalRawPathsExpectedAbsent=bindings['expectedAbsent'],
                  reserveRelease=evidence[str(reserve_path)], capacityGuaranteed=False,
                  canonicalDurableRoot='/workspace/alldoc/.work/qualification/focused11-published-diagnostics-test-signed-retained-01',
                  publicUiCommit=app_sdk['publicUiCommit'], projectionTree=app_sdk['projectionTree'],
                  nativeSource3Rebuilt=False, runtime='PENDING', compatibility='PENDING')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--frozen-pair-sha256', required=True)
    args = parser.parse_args()
    os.umask(0o077)
    with LOCK.open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        with OUT.open('x', encoding='utf-8') as output:
            report = dict(status='FAIL_FOCUSED11_UNSIGNED_TEST_METADATA', testsExecuted=False, installedStateClaimed=False)
            try:
                inspect(report, args.frozen_pair_sha256)
                report['status'] = 'PASS_FOCUSED11_UNSIGNED_TEST_METADATA'
            except (Exception, KeyboardInterrupt) as error:
                report['error'] = f'{type(error).__name__}: {error}'
            json.dump(report, output, indent=2)
            output.write('\n')
    print(json.dumps(dict(status=report['status'], metadata=str(OUT))))
    sys.exit(0 if report['status'] == 'PASS_FOCUSED11_UNSIGNED_TEST_METADATA' else 1)
