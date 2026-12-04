"""Finite exact common global-synthetic carrier qualification; no parser/tools/file I/O."""
import json

EVIDENCE_PIN = {'path': '/dev/shm/alldoc-control8a-build-c64cc5a/sdk02-shared-carrier-sourceprep-20261204-01/SHARED-CARRIER-EVIDENCE.json', 'bytes': 2051, 'sha256': '6056ee1101596abdc858be947674198c8d66879dad9fafdf5ea0900a8bf977a5'}


def qualify_common_carrier(evidence, record, app_types, test_types, dex_inventories, owners, read, require):
    def document(row):
        return json.loads(read(row))
    require(evidence == document(EVIDENCE_PIN), 'Shared-carrier evidence anchor differs')
    diagnostic = document(evidence['diagnostic'])
    comparison = document(evidence['carrierComparison'])
    producers = document(evidence['ordinaryProducers'])
    byte_proof = document(evidence['qualifiedByteProof'])
    expected_r = document(evidence['ownedRRoots'])
    require(diagnostic['artifactBookendsMatch'] is True and diagnostic['sdkToolsRun'] is False and
            diagnostic['signing'] is False and diagnostic['maintainedDEXRecipe']['sha256'] ==
            '73d342bc6679c079680fa6b8b02043895a738f406699d86adabbb2c943043982' and
            diagnostic['qualifiedAPPClassOverlap'] == diagnostic['qualifiedUIClassOverlap'] ==
            diagnostic['selectedOwnersInAPP'] == [], 'Original named overlap evidence differs')
    require(record['kind'] == 'EXACT_COMMON_GENERATED_CARRIER_RECORD_V1' and
            record['evidence'] == EVIDENCE_PIN and record['unsignedRoles'] == evidence['unsignedRoles'] and
            diagnostic['unsignedRoles'] == {row['path']: row for row in record['unsignedRoles'].values()},
            'Shared-carrier unsigned pair differs')
    require(record['ownedRRoots'] == expected_r and len(expected_r) == 2 and
            {row['role'] for row in expected_r} == {'actualAppOwnR', 'actualAppRuntimeR'} and
            all(row['artifact'] == byte_proof[row['role']] and row['kind'] == 'jar' and row['files'] for row in expected_r),
            'Qualified owned R roots differ')
    def classes(names):
        return {name[:-6].replace('/', '.') for name in names if name.endswith('.class')}
    owned_app = classes(byte_proof['appFiles']) | classes(byte_proof['appJavaFiles'])
    owned_ui = classes(byte_proof['uiFiles'])
    owned_r = set().union(*(classes(row['name'] for row in root['files']) for root in expected_r))
    app_types, test_types, owners = set(app_types), set(test_types), set(owners)
    require(not owners & app_types, 'APP contains a selected test owner')
    require(not owned_app & test_types, 'TEST shadows qualified APP or normal Java production')
    require(not owned_ui & test_types, 'TEST shadows qualified UI production')
    require(not owned_r & test_types, 'TEST shadows qualified owned R production')
    rows = diagnostic['overlap']
    names = [row['binaryName'] for row in rows]
    require(names == sorted(set(names)) and len(names) == diagnostic['overlapCount'] == 654,
            'Exact named carrier membership differs')
    require(app_types & test_types == set(names), 'Unqualified additional or missing APP/TEST overlap')
    require(record['sharedTypes'] == names and set(record['classDefinitions']) == {'target', 'tests'},
            'Shared-carrier recorded type set differs')
    require(len(comparison['carrierPairs']) == 1 and comparison['allOverlapsACC_SYNTHETIC'] is True and
            comparison['actualProductionOverlap'] == [] and comparison['diagnosticSha256'] == evidence['diagnostic']['sha256'],
            'Whole-carrier comparison context differs')
    pair = comparison['carrierPairs'][0]
    require(pair == {'appMember':'classes26.dex', 'testMember':'classes9.dex', 'overlapTypes':654,
                    'appBytes':104840, 'testBytes':104840,
                    'appSha256':'783102c9c2a13db908ad376ac228665fb444764dc7159bdf41ed137e9bab00d4',
                    'testSha256':'783102c9c2a13db908ad376ac228665fb444764dc7159bdf41ed137e9bab00d4',
                    'fullRawEqual':True}, 'Whole common carrier bytes or members differ')
    require(producers['status'] == 'ACTUAL_NORMAL_AGP_OUTPUT_TO_APK_CARRIER_JOIN_NOT_SDK_PASS' and
            len(producers['producers']) == 2, 'Ordinary global-synthetic producer evidence differs')
    for role, side, row_key, task in [('target','app','appDEX',':app:generateDebugGlobalSynthetics'),
                                    ('tests','test','testDEX',':app:generateDebugAndroidTestGlobalSynthetics')]:
        expected_defs = {row['binaryName']: row[row_key] for row in rows}
        actual_defs = record['classDefinitions'][role]
        require(actual_defs == expected_defs and set(actual_defs) == set(names) and
                sorted(row['class_def_index'] for row in actual_defs.values()) == list(range(654)) and
                all(row['access_flags'] & 0x1000 and row['dex'] == pair[side+'Member'] for row in actual_defs.values()),
                'Exact carrier ClassDefs, indices or synthetic flags differ: ' + role)
        carrier = record['carriers'][role]
        require(carrier['name'] == pair[side+'Member'] and carrier['bytes'] == pair[side+'Bytes'] and
                carrier['sha256'] == pair[side+'Sha256'] and carrier['class_count'] == 654,
                'Parsed whole-carrier identity differs: ' + role)
        actual_dex = [row for row in dex_inventories[role] if row['name'] == carrier['name']]
        require(len(actual_dex) == 1 and all(actual_dex[0][key] == carrier[key] for key in ('name','bytes','sha256')),
                'Whole carrier absent/duplicated in actual DEX inventory: ' + role)
        producer_rows = [row for row in producers['producers'] if row['role'] == role]
        require(len(producer_rows) == 1, 'Ordinary carrier producer multiplicity differs')
        producer = producer_rows[0]
        variant = 'debug' if role == 'target' else 'debugAndroidTest'
        app_output = byte_proof['actualAppCompileJar']['path'].split('/intermediates/compile_app_classes_jar/', 1)[0]
        expected_artifact = {'path': app_output + '/intermediates/global_synthetics_dex/' + variant + '/' + task.split(':')[-1] + '/classes.dex',
                             'bytes': carrier['bytes'], 'sha256': carrier['sha256']}
        require(producer['ordinaryAGPTask'] == task and producer['taskLines'] == ['> Task ' + task] and
                producer['APKMember'] == carrier['name'] and producer['fullRawComparisonToAPKMember'] is True and
                producer['artifact'] == expected_artifact and
                len(producer['logs']) == 1, 'Ordinary carrier output/task join differs: ' + role)
        log = read(producer['logs'][0]).decode('utf-8', 'strict').splitlines()
        task_lines = [line for line in log if line.split()[:3] == ['>', 'Task', task]]
        require(task_lines == ['> Task ' + task], 'Ordinary global-synthetic task was not executed bare exactly once: ' + role)
    return set(names)
