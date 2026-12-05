"""Pinned data recipes for an independent direct-SDK QA producer. No import-time work."""
from contextlib import contextmanager
from pathlib import Path, PurePosixPath
import hashlib
import io
import json
import os
import re
import stat
import zipfile
import zlib

KIND = 'INDEPENDENT_STAGED_SDK_QA_DEBUG'
ROLES = ('APP', 'TEST', 'UI')
STREAM_BLOCK_BYTES = 256 * 1024
ZIP_DIRECTORY_READ_CAP = 8 * 1024 * 1024
NESTED_ARCHIVE_CAP = 64 * 1024 * 1024
ZIP_MEMBER_COUNT_CAP = 65535
ZIP_READ_METHODS = (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED)
NATIVE = {'lib/arm64-v8a/liballdoc.so': False,
          'lib/arm64-v8a/liballpdf.so': True,
          'lib/arm64-v8a/liballrender.so': True,
          'lib/arm64-v8a/liballrun.so': True}


def need(ok, message):
    if not ok:
        raise ValueError(message)


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def identity(value):
    return {k: value[k] for k in ('path', 'bytes', 'sha256')}


def read_bytes(row, cap=64 * 1024 * 1024):
    """Hash the same generation/buffer consumed; never hash then reopen to parse."""
    path = Path(row['path'])
    need(path.is_absolute() and path.resolve(strict=True) == path,
         'Physical absolute pinned input required')
    need(type(row['bytes']) is int and 0 <= row['bytes'] <= cap, 'Pinned read cap')
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd, 'rb') as stream:
        before = os.fstat(stream.fileno())
        need(stat.S_ISREG(before.st_mode) and before.st_size == row['bytes'],
             'Regular input with exact pinned size required')
        raw = stream.read(row['bytes'] + 1)
        after = os.fstat(stream.fileno())
    named = path.stat()
    keys = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    need(all(getattr(before, k) == getattr(after, k) == getattr(named, k) for k in keys),
         'Pinned input generation changed')
    need(len(raw) == row['bytes'] and digest(raw) == row['sha256'], 'Input bytes/SHA mismatch')
    return raw


def verify(row):
    path = Path(row['path'])
    need(path.is_absolute() and path.resolve(strict=True) == path, 'Physical pinned file')
    h = hashlib.sha256()
    with path.open('rb') as f:
        before = os.fstat(f.fileno())
        need(stat.S_ISREG(before.st_mode), 'Regular pinned file')
        total = 0
        for block in iter(lambda: f.read(1024 * 1024), b''):
            total += len(block)
            h.update(block)
        after = os.fstat(f.fileno())
    named = path.stat()
    keys = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    need(all(getattr(before, k) == getattr(after, k) == getattr(named, k) for k in keys)
         and total == row['bytes'] and h.hexdigest() == row['sha256'], 'Pinned file changed')
    return identity(row)


def read(row):
    value = json.loads(read_bytes(row, 32 * 1024 * 1024))
    need(isinstance(value, dict), 'Receipt must be an object')
    return value


def pin(path):
    path = Path(path).resolve(strict=True)
    h = hashlib.sha256()
    with path.open('rb') as f:
        for block in iter(lambda: f.read(1024 * 1024), b''):
            h.update(block)
    return dict(path=str(path), bytes=path.stat().st_size, sha256=h.hexdigest())


def allocated_identity(row):
    verify(row)
    node = Path(row['path']).stat()
    return dict(file=row,allocatedBytes=node.st_blocks*512,device=node.st_dev,inode=node.st_ino,
                nlink=node.st_nlink,logicalBytes=node.st_size,
                observation='closed own output snapshot, not freed-space credit')


def emit(path, value):
    raw = (json.dumps(value, indent=2, sort_keys=True) + '\n').encode()
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'wb') as f:
        f.write(raw)
        f.flush()
        os.fsync(f.fileno())
    return pin(path)


def pointer(value, pointer):
    need(isinstance(pointer, str) and pointer.startswith('/'), 'Explicit JSON pointer required')
    for part in pointer[1:].split('/'):
        part = part.replace('~1', '/').replace('~0', '~')
        value = value[int(part)] if isinstance(value, list) else value[part]
    return value


def collection(row, mapping, expected):
    """No platform schema guess: actual caller supplies exact reviewed field mapping."""
    value = read(row)
    need(set(mapping) == set(expected), 'Exact collection mapping keys')
    for key, actual in expected.items():
        need(pointer(value, mapping[key]) == actual, 'Collected identity differs: ' + key)
    return value


def source_rows(rows):
    need(isinstance(rows, list) and rows, 'Nonempty complete source rows')
    paths = [r['path'] for r in rows]
    need(len(paths) == len(set(paths)), 'Duplicate source rows')
    return [verify(r) for r in rows]


def _qualify_bound_app(c, item, actual_sources):
    """Use the original closed Kotlin directory operation and its actual output map."""
    producer = item['producer']
    binding_pin = producer['appBinding']
    need((binding_pin['bytes'], binding_pin['sha256']) ==
         (4478, '936193d1df572699365a41a8dfd125a7d7a41805ee3d39f4dd955095c5185bbc'),
         'Reviewed original new APP binding required')
    binding = read(binding_pin)
    closure_pin = binding['closure']
    need((closure_pin['bytes'], closure_pin['sha256']) ==
         (12262, '390a36ae00bcca5037220367aefaf6e2386179ebb3320958a5eb111992524d3e'),
         'Reviewed original APP tool closure required')
    closure = read(closure_pin)
    actual = binding['actual']
    need(binding['scope'] == 'NEW_FULL_APP_OUTPUT_BINDING_FOR_TEST137' and
         actual['status'] == 'ORIGINAL_NEW_FULL_APP_CLOSED0_AND_OUTPUTS_REOPENED' and
         closure['status'] == 'ORIGINAL_POST_ADOPTION_FULL_APP_COMPILE_CLOSED0' and
         closure['normalAppProducer'] is False and
         closure['allOutputMemberPinsIndependentlyReopened'] is True and
         closure['canonical246PinsAfterMatch'] is True and closure['allSourceSealPinsAfterMatch'] is True
         and closure['guardsMatch'] is True, 'Original APP directory closure differs')
    for key in ('result', 'terminal', 'release', 'acceptance', 'finance', 'sourcePins',
                'outputFiles', 'module', 'classesRoot'):
        need(binding[key] == closure[key], 'APP binding/closure differs: ' + key)
    need(binding['inputs'] == closure['sourceInputs'] and
         actual['newUiJar'] == closure['qualifiedUiJar'] == c['outputRoles']['actualUiCompileJar'] and
         actual['libraryAdoption'] == closure['libraryAdoption'], 'APP actual inputs differ')
    execution = closure['originalExecution']
    need(actual['actualToolExitCode'] == closure['actualToolExitCode'] ==
         execution['observedExitCode'] == 0 and
         actual['compilerExitCode'] == closure['compilerExitCode'] == closure['actualCompiler']['exitCode'] == 0
         and actual['driverPid'] == execution['driverPid'] == closure['actualCompiler']['parentPid']
         and actual['compilerPid'] == execution['compilerPid'] == closure['actualCompiler']['pid']
         and all(execution[k] == v for k, v in actual['originalTool'].items())
         and set(closure['allOwnedPidsAbsent']) ==
             {execution['outerPid'], actual['driverPid'], actual['compilerPid']},
         'Original APP tool/compiler closure differs')
    for key in ('terminal', 'release', 'acceptance', 'finance', 'sourcePins', 'libraryAdoption',
                'sourceCode', 'command'):
        verify(closure[key])
    need(len(actual_sources) == closure['sourceCount'] and
         sum(row['bytes'] for row in actual_sources) == closure['sourceLogicalBytes'],
         'Current APP source count/bytes differ')
    manifest = read(closure['sourceInputs'])
    need(pointer(manifest, producer['sourceRowsPointer']) == item['sourceRows'],
         'Original APP producer source manifest differs')
    del manifest
    result = read(closure['result'])
    count = closure['outputFiles']
    need(actual['completeOutputInventory'] == closure['completeOutputInventory'] ==
         dict(record=closure['result'], jsonPointer='/output/files', files=count),
         'Original APP complete output inventory differs')
    need(pointer(result, '/output/files') == item['files'] and len(item['files']) == count
         and sum(name.endswith('.class') for name in item['files']) == closure['classFiles']
         and closure['jvmClassMajorVersions'] == [61] and
         sum(row['bytes'] for row in item['files'].values()) == closure['logicalOutputBytes'],
         'Original APP Kotlin output map differs')
    need(item['module']['name'] == 'META-INF/app.kotlin_module' and
         identity(item['module']['file']) == identity(closure['module']) and
         item['destination'] == binding['classesRoot'], 'Original APP module/directory differs')
    root = Path(item['destination'])
    need(root.is_absolute() and all(str(root / safe_name(name)) == row['path']
         for name, row in item['files'].items()), 'Original APP physical directory map differs')


def _qualify_mapped_compile(item, role, producer, actual_sources):
    result = read(producer['result'])
    terminal = read(producer['terminal'])
    released = read(producer['release'])
    manifest = read(producer['inputManifest'])
    need(pointer(manifest, producer['sourceRowsPointer']) == item['sourceRows'],
         role + ' producer source manifest differs')
    need(pointer(result, producer['sourceManifestPointer']) == producer['inputManifest'],
         role + ' producer input identity differs')
    need(terminal['exitCode'] == 0 and terminal['pid'] == producer['driverPid']
         and terminal['result'] == producer['result'] and not terminal['errors']
         and released['released'] is True and released['result'] == producer['result'],
         role + ' producer not closed0/released')
    collection(producer['collection'], producer['collectionMapping'], dict(driverPid=producer['driverPid'],
               driverExitCode=0, command=producer['command'], bindings=producer['bindings']))
    need(pointer(result, producer['outputFilesPointer']) == item['files'], role + ' result/output map differs')
    need(actual_sources and producer['source'] and producer['council'], 'Producer Source/council absent')
    verify(producer['source'])
    need(read(producer['council'])['decision'] in ('ACCEPT', 'ACCEPT_SOURCE_ONLY'),
         'Producer source council differs')


def _bound_test_selection(producer, manifest, seal, kotlin, result):
    authority = manifest
    if 'selectionAuthority' in producer:
        authority_pin = producer['selectionAuthority']
        need(authority_pin in seal['files'], 'TEST selection authority absent from accepted Source seal')
        authority = read(authority_pin)
    selected = pointer(authority, producer.get('selectorsPointer', '/selection/selectedMethods'))
    declared = pointer(authority, producer.get('declarationsPointer', '/selection/declarations'))
    need(isinstance(selected, list) and isinstance(declared, list) and selected and declared,
         'Nonempty TEST selection and physical declarations required')
    by_path = {row['path']: identity(row) for row in kotlin}
    chosen = set(selected)
    physical = set()
    owners = set()
    for row in declared:
        selector = row['selector']
        owner, separator, method = selector.partition('#')
        need(owner and separator and method and '#' not in method and selector not in physical and
             by_path.get(row['source']['path']) == identity(row['source']) and
             type(row['line']) is int and row['line'] > 0 and row['selected'] is (selector in chosen),
             'TEST declaration identity, Kotlin source owner or selection differs')
        physical.add(selector)
        owners.add(owner.replace('.', '/') + '.class')
    need(chosen <= physical and len(selected) == len(chosen) == result['selectedCount'] and
         len(physical) == result['physicalTestDeclarations'] and
         len(physical - chosen) == result['unselectedDeclarations'], 'Actual TEST selection totals differ')
    return selected, declared, owners


def require_test_source_flags(closure):
    need(closure.get('allCurrentSealPinsAfterMatch') is True and
         closure.get('all66SourcePinsAfterMatch') is True, 'Actual TEST Source bookends did not match')


def _qualify_bound_test(c, item, producer, closure, actual_sources):
    """Follow the original direct K2 directory producer's pinned Source and actual receipts."""
    execution = closure['originalExecution']
    driver_pid, compiler_pid = execution['driverPid'], execution['compilerPid']
    need(type(driver_pid) is int and type(compiler_pid) is int and
         isinstance(execution['execChunkId'], str) and execution['execChunkId'] and
         isinstance(execution['collectionChunkId'], str) and execution['collectionChunkId'] and
         type(execution['sessionId']) is int and execution['sessionId'] > 0 and
         set(closure['allOwnedPidsAbsent']) == {execution['outerPid'], driver_pid, compiler_pid} and
         closure['releaseAndFdCloseVerified'] is True and closure['guardsMatch'] is True,
         'Original TEST collection/closure evidence differs')
    require_test_source_flags(closure)
    app_binding = producer['appBinding']
    need(closure['fullAppBinding'] == app_binding and closure['sourceInputs'] == producer['inputManifest'],
         'Original TEST closure APP/Source binding differs')
    start_pin, collection_pin = producer['start'], producer['collection']
    need(start_pin in closure['retainedOutsideRecords'] and
         collection_pin in closure['retainedOutsideRecords'], 'Missing original TEST dispatch/tool collection pins')
    start, collected = read(start_pin), read(collection_pin)
    need(start['outerPid'] == collected['outerPid'] == execution['outerPid'] and
         collected['driverPid'] == driver_pid and collected['actualToolExitCode'] == 0 and
         start['noOldPhaseReplay'] is True and collected['automaticRetry'] is False,
         'Original TEST dispatch and tool collection differ')
    for key in ('sourcePins', 'acceptance', 'finance', 'fullAppBinding'):
        need(start[key] == collected[key] == closure[key], 'Original TEST Source/admission join differs: ' + key)

    acceptance, finance = read(closure['acceptance']), read(closure['finance'])
    config, command = read(start['config']), read(start['command'])
    seal = read(closure['sourcePins'])
    scope = 'FULL_TEST_MODULE_COMPILE_ONLY_PROVENANCE'
    need(acceptance['decision'] == 'ACCEPT' and acceptance['scope'] == finance['scope'] == scope and
         acceptance['sourcePins'] == finance['sourcePins'] == closure['sourcePins'] and
         acceptance['fullAppBinding'] == finance['fullAppBinding'] == app_binding and
         finance['acceptance'] == closure['acceptance'] and
         acceptance['config'] == command['config'] == start['config'] and
         acceptance['command'] == finance['command'] == start['command'] and
         acceptance['driver'] == command['driver'] == start['driver'] and
         acceptance['inputs'] == config['inputs'] == closure['sourceInputs'] and
         acceptance['budget'] == config['budget'] == finance['budget'] and
         config['fullAppBinding'] == command['existingSuccessfulAppBinding'] ==
             seal['existingSuccessfulAppBinding'] == app_binding and
         all(pin_row in seal['files'] for pin_row in
             (start['config'], start['command'], start['driver'], closure['sourceInputs'])),
         'Accepted TEST Source seal, actual command or finance association differs')
    verify(start['driver'])

    for leaf, key in (('RESULT.json', 'result'), ('TERMINAL.json', 'terminal'), ('LOCK-RELEASED.json', 'release')):
        need(collected['receipts'][leaf] == closure['retainedPhaseRecords'][leaf] == closure[key],
             'Original TEST collected receipt differs: ' + leaf)
    result, terminal, released = (read(closure[key]) for key in ('result', 'terminal', 'release'))
    compiler = result['actualCompiler']
    need(result['status'] == 'FULL_TEST_MODULE_COMPILED' and result['scope'] == scope and
         result['executionKind'] == 'DIRECT_K2JVMCOMPILER_FULL_TEST_MODULE' and result['errors'] == [] and
         compiler == closure['actualCompiler'] and compiler['exitCode'] == 0 and
         compiler['pid'] == compiler_pid and compiler['parentPid'] == driver_pid and
         result['sourceManifest'] == closure['sourceInputs'] and result['fullAppBinding'] == app_binding and
         result['qualifiedUiJar'] == c['outputRoles']['actualUiCompileJar'] and result['guardsMatch'] is True and
         result['actualJavaProducer'] is False and result['normalGradleTestProducer'] is False and
         result['testsExecuted'] is False and result['apkProduced'] is False and result['runtimeQualified'] is False,
         'Original TEST successful direct Kotlin result or input association differs')
    need(terminal['status'] == 'CLOSED0' and terminal['exitCode'] == terminal['compilerExitCode'] == 0 and
         terminal['pid'] == released['pid'] == driver_pid and terminal['compilerPid'] == compiler_pid and
         terminal['result'] == released['result'] == closure['result'] and terminal['release'] == closure['release'] and
         terminal['lockReleased'] is True and terminal['lockFdClosed'] is True and terminal['errors'] == [] and
         terminal['releaseEmissionSucceeded'] is True and terminal['releaseEmitError'] is None and
         terminal['terminalEmitError'] is None and released['released'] is True and released['fdClosed'] is True,
         'Original TEST terminal/result/lock release differs')

    manifest = read(closure['sourceInputs'])
    need(manifest['appProducer']['actualOutputBinding'] == app_binding,
         'Actual TEST compiler INPUTS does not bind the original APP output')
    kotlin, java = manifest['kotlinSources'], manifest['reusedTestJavaSources']
    contributors = java + kotlin
    members = {row['path']: identity(row) for row in contributors}
    need(kotlin and len(members) == len(contributors) == result['k2ContributorCount'] and
         members == {row['path']: row for row in actual_sources} and len(kotlin) == result['kotlinSourceCount'] and
         result['sourceFileCount'] + result['generatedJavaContributors'] == len(contributors),
         'Actual TEST compiler whole-file membership differs')
    java_classes = manifest['reusedTestJavaOnlyClasses']
    java_root = Path(manifest['reusedTestJavaOnlyClassesRoot'])
    need(java_classes == result['reusedJavaOnlyClasses'] and
         java_root.is_absolute() and len(java_classes) == len(item['javaFiles']) and
         {Path(row['path']).relative_to(java_root).as_posix(): identity(row) for row in java_classes} ==
         {safe_name(name): identity(row) for name, row in item['javaFiles'].items()},
         'Actual TEST reused Java-only class inventory differs')
    argv = command['compilerArgv']
    friends = [c['roles']['APP']['destination'], c['outputRoles']['actualUiCompileJar']['path']]
    root = Path(item['destination'])
    need(root.is_absolute() and root == Path(command['cwd']) / 'classes' and
         argv[argv.index('-d') + 1] == str(root) and argv[argv.index('-jvm-target') + 1] == '17' and
         argv[-len(contributors):] == [row['path'] for row in contributors] and
         [manifest['appProducer']['classesRoot'], manifest['newUiJar']['path']] == friends and
         manifest['newUiJar'] == result['qualifiedUiJar'] and
         result['friends'] == manifest['orderedFriends'] == friends and
         '-Xfriend-paths=' + ','.join(friends) in argv and
         result['classpath'] == manifest['orderedCompileClasspath'] and
         argv[argv.index('-classpath') + 1] == os.pathsep.join(result['classpath']) and
         manifest['compilerVersion'] == c['compilerVersion'] == '2.4.21',
         'Actual TEST command, compiler, directory or APP/UI friend association differs')

    selected, declared, owners = _bound_test_selection(producer, manifest, seal, kotlin, result)
    output = result['output']
    files = item['files']
    module = item['module']
    expected = set(manifest['expectedOwners'])
    need(output['files'] == files and len(files) == output['count'] and
         sum(row['bytes'] for row in files.values()) == output['logicalBytes'] and
         module['name'] == manifest['expectedModule'] == 'META-INF/app.kotlin_module' and
         module['file'] == output['module'] == files[module['name']] and
         (owners | expected) <= files.keys() and output['physicalOwnerCount'] == len(owners) and
         output['selectedOwners'] == {name: files[name] for name in expected} and
         not (files.keys() & item['javaFiles'].keys()) and
         all((name.endswith('.class') or name == module['name']) and row['bytes'] > 0 and
             str(root / safe_name(name)) == row['path'] for name, row in files.items()),
         'Actual TEST complete Kotlin directory inventory or declaration owner differs')
    return manifest, selected, declared


def qualify_cohort(row):
    need(isinstance(row, dict), 'Current complete APP/TEST/UI cohort pin required')
    c = read(row)
    need(c['kind'] == 'CURRENT_CANONICAL_FULL_APP_TEST_UI_COMPILE_COHORT'
         and c['appOriginMode'] == 'FRESH_FULL_CANONICAL_COMMANDS', 'Current full cohort only')
    need(c['diagnosticOverlay'] is False and c['historicalBaselineReuse'] is False,
         'Historical b584/0b377 or diagnostic overlay cannot qualify')
    need(all(isinstance(c['roles'].get(role), dict) for role in ROLES),
         'Current APP, matching TEST and qualified UI roles required')
    app_producer = c['roles']['APP']['producer']
    bound_app = app_producer.get('kind') == 'ORIGINAL_POST_ADOPTION_FULL_APP_KOTLIN_DIRECTORY'
    need(bound_app, 'This staged provider requires the original current full APP binding; no historical mapped fallback')
    if bound_app:
        test_producer = c['roles']['TEST']['producer']
        need(test_producer.get('kind') == 'ORIGINAL_POST_ADOPTION_FULL_TEST_KOTLIN_DIRECTORY' and
             test_producer.get('appBinding') == app_producer['appBinding'],
             'Matching TEST must bind this original full APP operation')
        test_closure = read(test_producer['closure'])
        need(test_closure['actualToolExitCode'] == test_closure['originalExecution']['observedExitCode'] == 0 and
             test_closure['compilerExitCode'] == 0, 'Original full TEST tool/compiler did not close 0')
    snapshot = read(c['sourceSnapshot'])
    need(snapshot['kind'] == 'CURRENT_APP_TEST_UI_SOURCE_SNAPSHOT', 'Current source snapshot required')
    for role in ('APP', 'TEST'):
        item = c['roles'][role]
        need(snapshot['roles'][role] == item['sourceRows'], 'Snapshot/producer source role differs')
        actual_sources = source_rows(item['sourceRows'])
        producer = item['producer']
        if role == 'APP' and bound_app:
            _qualify_bound_app(c, item, actual_sources)
        elif role == 'TEST' and bound_app:
            test_manifest, selected, declared = _qualify_bound_test(c, item, producer, test_closure, actual_sources)
        else:
            _qualify_mapped_compile(item, role, producer, actual_sources)
        need(item['files'] and item['module']['name'] in item['files'], role + ' module absent')
        for name, file_row in item['files'].items():
            safe_name(name)
            verify(file_row)
        need(identity(item['files'][item['module']['name']]) == identity(item['module']['file']),
             role + ' actual module differs')
        java = read(item['javaAssociation'])
        need(java['kind'] == 'CURRENT_JAVA_SOURCE_CLASS_ASSOCIATION' and java['role'] == role
             and java['sourceSnapshot'] == c['sourceSnapshot'] and java['classFiles'] == item['javaFiles'],
             'Actual generated/normal Java class/source association required')
        java_sources = source_rows(java['sourceRows'])
        if role == 'TEST' and bound_app:
            need({row['path']: row for row in java_sources} ==
                 {row['path']: identity(row) for row in test_manifest['reusedTestJavaSources']},
                 'TEST Java association does not cover the original compiler interfaces')
        for name, java_row in item['javaFiles'].items():
            safe_name(name); verify(java_row)
    # UI has its own reviewed incremental producer, not a fictitious full-APP-style command.
    ui = c['roles']['UI']; producer = ui['producer']
    need(ui['kind'] == 'CURRENT_QUALIFIED_UI_JAR' and snapshot['roles']['UI'] == ui['sourceRows'],
         'Qualified current UI source role required')
    source_rows(ui['sourceRows'])
    ui_manifest = read(producer['inputManifest'])
    need(pointer(ui_manifest, producer['sourceRowsPointer']) == ui['sourceRows'], 'UI actual input rows differ')
    ui_result = read(producer['result']); ui_terminal = read(producer['terminal'])
    ui_release = read(producer['release']); fields = producer['fieldMapping']
    need(pointer(ui_terminal, fields['terminalExitCode']) == 0
         and pointer(ui_terminal, fields['terminalDriverPid']) == producer['driverPid']
         and pointer(ui_terminal, fields['terminalResult']) == producer['result']
         and pointer(ui_release, fields['released']) is True
         and pointer(ui_release, fields['releaseResult']) == producer['result'], 'UI actual closed producer differs')
    need(identity(pointer(ui_result, fields['qualifiedJar'])) ==
         identity(c['outputRoles']['actualUiCompileJar']), 'UI actual qualified jar differs')
    _locator_identity(dict(container=c['outputRoles']['actualUiCompileJar'], member=ui['moduleMemberName'],
                           memberIdentity=c['outputRoles']['actualUiModuleMetadata']), 64 * 1024 * 1024)
    collection(producer['collection'], producer['collectionMapping'], dict(driverPid=producer['driverPid'],
               driverExitCode=0, command=producer['command'], bindings=producer['bindings']))
    verify(producer['source'])
    need(read(producer['council'])['decision'] in ('ACCEPT', 'ACCEPT_SOURCE_ONLY'), 'UI Source council absent')
    test_producer = c['roles']['TEST']['producer']
    if not bound_app:
        test_manifest = read(test_producer['inputManifest'])
        selected = pointer(test_manifest, test_producer['selectorsPointer'])
        declared = pointer(test_manifest, test_producer['declarationsPointer'])
    need(c['selectors'] == selected and len(selected) == len(set(selected)), 'Actual ordered selector source differs')
    declarations = [x['selector'] for x in declared]
    need(len(declarations) == len(set(declarations)), 'Duplicate physical declaration identity')
    need(set(declarations) == {s for group in c['namespaceDeclarations'].values() for s in group},
         'Complete APP/UI namespace source declarations differ')
    need(c['compilerVersion'] == '2.4.21' and c['jvmTarget'] == 17,
         'Compiler identity contract differs')
    app_friend = (c['testFriends']['actualAppDirectory'] == c['roles']['APP']['destination']
                  if bound_app else c['testFriends']['normalAPP'])
    need(c['testFriends']['mode'] == 'RECORDED_REAL_COMPILER_CLASSPATH_FRIEND_ROLES'
         and app_friend and c['testFriends']['rawUIFile']
         and pointer(test_manifest, test_producer.get('friendsPointer', '/orderedFriends')) ==
             c['testFriends']['orderedExact'], 'Actual APP plus RAW UI compiler friend roles differ')
    need(Path(c['testFriends']['rawUIFile']).resolve(strict=True) ==
         Path(c['outputRoles']['actualUiCompileJar']['path']).resolve(strict=True),
         'Literal raw UI friend must identify qualified current UI jar')
    need(c['qa']['DEBUG'] is True and c['qa']['READER_TIMING'] is True,
         'Actual QA compile profile absent')
    app_role = c['outputRoles']['actualAppCompileRole']
    need(app_role['kind'] == 'DIRECTORY_FILE_MAP'
         and app_role['destination'] == c['roles']['APP']['destination']
         and app_role['files'] == c['roles']['APP']['files']
         and app_role['module'] == c['roles']['APP']['module'],
         'APP compile role is the actual directory/file map, never a fabricated jar')
    if not bound_app:
        app_result = read(app_producer['result'])
        need(pointer(app_result, app_producer['destinationPointer']) == app_role['destination'],
             'APP producer destination differs')
    for role in ('actualUiCompileJar', 'actualUiModuleMetadata',
                 'actualUiOwnR', 'actualAppOwnR', 'actualAppRuntimeR'):
        verify(c['outputRoles'][role])
    need(set(c['outputRoles']) == {'actualUiCompileJar', 'actualUiModuleMetadata',
         'actualAppCompileRole', 'actualUiOwnR', 'actualAppOwnR', 'actualAppRuntimeR',
         'uiDestination', 'appDestination'}, 'Eight distinct output roles required')
    need(isinstance(c['outputRoles']['uiDestination'], str)
         and isinstance(c['outputRoles']['appDestination'], str), 'Destination role strings')
    return c


def safe_name(name):
    need(isinstance(name, str) and name, 'Nonempty ZIP name required')
    p = PurePosixPath(name)
    need(p.parts and not p.is_absolute()
         and '\\' not in name and '\x00' not in name and '..' not in p.parts
         and '.' not in p.parts and p.as_posix() == name, 'Unsafe ZIP name: ' + name)
    return name


def _size_cap(size, cap):
    need(type(size) is int and type(cap) is int and 0 <= size <= cap,
         'Input byte cap exceeded')


def _same_content(actual, expected):
    return actual['bytes'] == expected['bytes'] and actual['sha256'] == expected['sha256']


def _stream_identity(stream, expected_size, sink=None):
    h = hashlib.sha256()
    total = 0
    crc = 0
    while True:
        block = stream.read(min(STREAM_BLOCK_BYTES, expected_size - total + 1))
        if not block:
            break
        total += len(block)
        need(total <= expected_size, 'Source exceeded exact byte count')
        h.update(block)
        crc = zlib.crc32(block, crc)
        if sink is not None:
            need(sink.write(block) == len(block), 'Short ZIP or archive write')
        del block
    need(total == expected_size, 'Source fell short of exact byte count')
    return dict(bytes=total, sha256=h.hexdigest(), crc32=crc)


def _generation(node):
    return (node.st_dev, node.st_ino, node.st_size, node.st_mtime_ns, node.st_ctime_ns)


@contextmanager
def _physical_stream(path, cap):
    path = Path(path)
    need(path.is_absolute() and path.resolve(strict=True) == path,
         'Physical absolute pinned input required')
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, 'rb') as stream:
        before = os.fstat(stream.fileno())
        need(stat.S_ISREG(before.st_mode), 'Regular input required')
        _size_cap(before.st_size, cap)
        yield stream, before.st_size
        need(_generation(before) == _generation(os.fstat(stream.fileno())) ==
             _generation(path.stat(follow_symlinks=False)), 'Pinned input generation changed')


@contextmanager
def _pinned_stream(row, cap):
    _size_cap(row['bytes'], cap)
    with _physical_stream(row['path'], cap) as (stream, size):
        need(size == row['bytes'] and _same_content(_stream_identity(stream, size), row),
             'Whole pinned input bytes/SHA mismatch')
        stream.seek(0)
        yield stream


class _BoundedZipReader:
    """Constrain stdlib's eager central-directory read without a second ZIP parser."""

    def __init__(self, stream):
        self.stream = stream

    def seek(self, offset, whence=os.SEEK_SET):
        return self.stream.seek(offset, whence)

    def tell(self):
        return self.stream.tell()

    def seekable(self):
        return True

    def read(self, size=-1):
        if size < 0:
            offset = self.tell()
            size = self.seek(0, os.SEEK_END) - offset
            self.seek(offset)
        _size_cap(size, ZIP_DIRECTORY_READ_CAP)
        return self.stream.read(size)


class _ArchiveBuffer:
    """A seekable intermediate ZIP with exactly one fixed payload allocation."""

    def __init__(self, size):
        self.data = memoryview(bytearray(size))
        self.offset = 0

    def tell(self):
        return self.offset

    def seek(self, offset, whence=os.SEEK_SET):
        base = {os.SEEK_SET: 0, os.SEEK_CUR: self.offset, os.SEEK_END: len(self.data)}[whence]
        position = base + offset
        if not 0 <= position <= len(self.data):
            raise OSError('Intermediate ZIP seek outside its exact byte identity')
        self.offset = position
        return position

    def read(self, size):
        end = min(self.offset + size, len(self.data))
        block = bytes(self.data[self.offset:end])
        self.offset = end
        return block

    def write(self, block):
        end = self.offset + len(block)
        need(end <= len(self.data), 'Intermediate ZIP exceeds exact byte identity')
        self.data[self.offset:end] = block
        self.offset = end
        return len(block)


@contextmanager
def _source_zip(stream):
    with zipfile.ZipFile(_BoundedZipReader(stream)) as archive:
        # stdlib indexes names as it reads the central directory.
        need(len(archive.infolist()) <= ZIP_MEMBER_COUNT_CAP and
             len(archive.NameToInfo) == len(archive.infolist()),
             'Duplicate or excessive source ZIP members')
        yield archive


def _file_member(info, cap):
    need(info.orig_filename == info.filename and not info.is_dir() and
         not stat.S_ISLNK(info.external_attr >> 16), 'Unsafe source ZIP member')
    safe_name(info.filename)
    _size_cap(info.file_size, cap)
    return info


def _locator_steps(locator):
    if 'chain' in locator:
        steps = locator['chain']
        need('member' not in locator and 'memberIdentity' not in locator and
             isinstance(steps, list) and len(steps) == 2 and
             all(isinstance(step, dict) and set(step) == {'member', 'memberIdentity'}
                 for step in steps), 'Explicit two-member ZIP locator required')
        return steps
    if locator.get('member') is None:
        return []
    return [dict(member=locator['member'], memberIdentity=locator['memberIdentity'])]


def _open_member(archive, info):
    need(info.compress_type in ZIP_READ_METHODS, 'Only STORED/DEFLATED source members')
    return archive.open(info)


@contextmanager
def _zip_member_stream(archive, step, cap):
    info = _file_member(archive.getinfo(safe_name(step['member'])), cap)
    need(info.file_size == step['memberIdentity']['bytes'], 'Pinned ZIP member size differs')
    with _open_member(archive, info) as stream:
        yield stream, info


def _consume_member(stream, info, expected=None, sink=None):
    actual = _stream_identity(stream, info.file_size, sink)
    need(actual['crc32'] == info.CRC and
         (expected is None or _same_content(actual, expected)), 'ZIP member CRC or SHA differs')
    return actual


@contextmanager
def _inner_zip(container, step, cap):
    # Own exactly one intermediate archive buffer and release the outer ZIP index first.
    inner_cap = min(cap, NESTED_ARCHIVE_CAP)
    with _pinned_stream(container, cap) as source, _source_zip(source) as outer:
        with _zip_member_stream(outer, step, inner_cap) as (member, info):
            inner = _ArchiveBuffer(info.file_size)
            _consume_member(member, info, step['memberIdentity'], inner)
    del member, info, outer, source
    inner.seek(0)
    with _source_zip(inner) as archive:
        yield archive


def _locator_identity(locator, cap, sink=None):
    steps = _locator_steps(locator)
    if not steps:
        expected = locator['memberIdentity']
        container = locator['container']
        need(_same_content(container, expected), 'Whole-container origin identity differs')
        return _file_content(container, cap, sink)
    if len(steps) == 1:
        with _pinned_stream(locator['container'], cap) as source, _source_zip(source) as archive:
            with _zip_member_stream(archive, steps[0], cap) as (member, info):
                return _consume_member(member, info, steps[0]['memberIdentity'], sink)
    with _inner_zip(locator['container'], steps[0], cap) as archive:
        with _zip_member_stream(archive, steps[1], cap) as (member, info):
            return _consume_member(member, info, steps[1]['memberIdentity'], sink)


def member_bytes(locator, cap):
    with io.BytesIO() as output:
        _locator_identity(locator, cap, output)
        return output.getvalue()


def jar_entries(raw, expanded_cap=64 * 1024 * 1024):
    out = {}
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
        infos = z.infolist()
        need(len({x.filename for x in infos}) == len(infos), 'Duplicate JAR names')
        need(sum(i.file_size for i in infos) <= expanded_cap, 'JAR expanded-byte cap')
        for i in infos:
            if i.is_dir():
                continue
            safe_name(i.filename)
            need(not stat.S_ISLNK(i.external_attr >> 16), 'JAR symlink')
            data = z.read(i)
            need(len(data) == i.file_size, 'JAR member size')
            out[i.filename] = data
    need(out, 'Empty JAR')
    return out


def runtime_origins(binding, role):
    app = read(binding['APP']['externalJoin'])
    need(app['actualGraph'] == binding['APP']['graph']
         and app['actualGraphOriginalClosure'] == binding['APP']['graphClosure']
         and not app['missingExternalCacheOrVariantJoins'], 'APP graph/raw join differs')
    app_origins = app['runtimeProgramJarOrigins']
    if role == 'APP':
        return app_origins, []
    test = binding['TEST']
    graph = read(test['graph'])
    need(graph['graph']['configuration'] == 'debugAndroidTestRuntimeClasspath'
         and not graph['graph']['unresolved'], 'Actual TEST graph missing/different')
    delta = read(test['externalDelta'])
    need(delta['status'] == 'COMPLETE_TEST_EXTERNAL_METADATA_BYTE_ORIGIN_JOIN_NOT_SDK'
         and delta['actualTestGraph'] == test['graph']
         and delta['actualTestGraphOriginalClosure'] == test['graphClosure']
         and delta['baseExternalManifest'] == binding['APP']['externalJoin']
         and delta['baseExternalPins'] == binding['APP']['externalPins']
         and delta['missingExternalCacheVariantOrByteOriginJoins'] == [],
         'Actual Graph05 TEST delta contract differs')
    containers = delta['artifactContainers']
    partitions = delta['rolePartitions']
    new_indices = partitions['testOnlyNewExternalContainerIndices']
    shared_indices = partitions['sharedAppTestExternalContainerIndices']
    need(not(set(new_indices) & set(shared_indices)) and
         sorted(new_indices + shared_indices) == list(range(len(containers))), 'Incomplete TEST role partition')
    def container_key(row):
        return (row['path'], row['bytes'], row['sha256'])
    new_keys = {container_key(containers[i]['file']) for i in new_indices}
    shared_keys = {container_key(containers[i]['file']) for i in shared_indices}
    new = []; shared = []
    for origin in delta['testRuntimeJarOrigins']:
        key = container_key(origin['container'])
        if key in new_keys:
            new.append(origin)
        else:
            need(key in shared_keys, 'Unclassified TEST runtime origin')
            matches = [a for a in app_origins if a['gav'] == origin['gav']
                       and container_key(a['container']) == key and a.get('member') == origin.get('member')
                       and a['memberIdentity']['bytes'] == origin['memberIdentity']['bytes']
                       and a['memberIdentity']['sha256'] == origin['memberIdentity']['sha256']]
            need(len(matches) == 1, 'Shared TEST origin differs from exact APP proof')
            shared.append(origin)
    need({container_key(x['container']) for x in new} == new_keys
         and {container_key(x['container']) for x in shared} == shared_keys,
         'TEST origins do not cover actual selected containers')
    app_ga = {x['gav'].rsplit(':', 1)[0] for x in app_origins}
    need(not any(x['gav'].rsplit(':', 1)[0] in app_ga for x in new),
         'Changed APP/shared runtime GA/version must be reconciled')
    need(len(delta['modules']) == delta['summary']['testGraphExternalModules']
         and len(graph['graph']['components']) == delta['summary']['testGraphComponents']
         and len(delta['testRuntimeJarOrigins']) == delta['summary']['testSelectedRuntimeJarOrigins'],
         'Actual TEST selected graph/origin membership differs')
    return new, shared


@contextmanager
def _program_archive(locator, cap):
    steps = _locator_steps(locator)
    need(len(steps) <= 1, 'Raw runtime JAR requires a whole or one-member origin')
    container = locator['container']
    if steps:
        with _inner_zip(container, steps[0], cap) as archive:
            yield archive
    else:
        need(_same_content(container, locator['memberIdentity']), 'Whole JAR origin identity differs')
        with _pinned_stream(container, cap) as stream, _source_zip(stream) as archive:
            yield archive


def _whole_file(row):
    return dict(container=row, memberIdentity=row)


def _program_archive_manifest(locator, cap):
    with _program_archive(locator, cap) as archive:
        need(sum(i.file_size for i in archive.infolist()) <= 64 * 1024 * 1024,
             'JAR expanded-byte cap')
        entries = {}
        for info in archive.infolist():
            if info.is_dir():
                continue
            _file_member(info, 64 * 1024 * 1024)
            with _open_member(archive, info) as stream:
                actual = _consume_member(stream, info)
            entries[info.filename] = {k: actual[k] for k in ('bytes', 'sha256')}
    need(entries, 'Empty JAR')
    return entries


def _metadata_cost(name):
    safe_name(name)
    size = len(name.encode('utf-8'))
    need(size <= 65535, 'ZIP member name exceeds header limit')
    return 256 + 2 * size


def _hash_json(h, value):
    # Length-delimit successive values with newlines outside the JSON representation.
    encoder = json.JSONEncoder(sort_keys=True, ensure_ascii=True, separators=(',', ':'),
                               allow_nan=False)
    for piece in encoder.iterencode(value):
        h.update(piece.encode('ascii'))
    h.update(b'\n')


def program_entry_kind(name):
    """Exact JPMS descriptors are metadata; ordinary/MR implementation classes stay classes."""
    safe_name(name)
    versioned = re.fullmatch(r'META-INF/versions/([1-9][0-9]*)/module-info\.class',name)
    if name == 'module-info.class' or (versioned is not None and int(versioned.group(1)) >= 9):
        return 'JAVA_MODULE_DESCRIPTOR'
    return 'PROGRAM_CLASS' if name.endswith('.class') else 'NON_CLASS'


def _collect_program(c, role, origins, config):
    need(role in ('APP', 'TEST'), 'Program role must be APP or TEST')
    classes = {}
    groups = []
    excluded = []
    module_descriptors = []
    logical = 0
    metadata = 0
    source_pins = hashlib.sha256()
    cap = config['maxContainerBytes']
    role_row = c['roles'][role]
    program_config = dict(config)
    program_config.pop('maxProgramFileBytes', None)
    _hash_json(source_pins, (role, c['sourceSnapshot'], role_row['producer'],
                            role_row['javaAssociation'], program_config))
    runtime_r = config['runtimeR']
    need(identity(runtime_r) == identity(c['outputRoles']['actualAppRuntimeR']),
         'Authoritative runtime R differs from current cohort')
    r_locator = _whole_file(runtime_r)
    r_entries = _program_archive_manifest(r_locator, cap)
    policy = config['projectRExclusions']

    def add_class(name, item, label):
        nonlocal logical, metadata
        need(program_entry_kind(name) == 'PROGRAM_CLASS', 'Metadata cannot enter the program class union')
        need(name not in classes, 'Duplicate program class: ' + name)
        logical += item['bytes']
        need(logical <= config['maxProgramBytes'][role], 'Complete program-byte cap exceeded')
        metadata += _metadata_cost(name)
        need(len(classes) < ZIP_MEMBER_COUNT_CAP and metadata <= config['zipMetadataReserveBytes'],
             'Program ZIP metadata exceeds priced bound')
        classes[name] = dict(bytes=item['bytes'], sha256=item['sha256'], origin=label)

    def add_archive(label, locator, entries, exclusions=None):
        exclusions = exclusions or {}
        names = []
        matched_exclusions = set()
        for name, item in sorted(entries.items()):
            kind = program_entry_kind(name)
            if kind == 'JAVA_MODULE_DESCRIPTOR':
                module_descriptors.append(dict(origin=label,name=name,bytes=item['bytes'],sha256=item['sha256']))
                continue
            if kind != 'PROGRAM_CLASS':
                continue
            if name in exclusions:
                expected = exclusions[name]
                need(re.search(r'/(?:R|R\$[^/]+)\.class$', name), 'Only literal R-class exclusion')
                need(name in r_entries and item['sha256'] == expected['sourceSha256']
                     and r_entries[name]['sha256'] == expected['runtimeRSha256'],
                     'Exact R exclusion mismatch')
                excluded.append(dict(origin=label, name=name, **expected))
                matched_exclusions.add(name)
                continue
            add_class(name, item, label)
            names.append(name)
        need(set(exclusions) == matched_exclusions, 'Missing expected excluded R entry')
        if names:
            groups.append((locator, names))

    kotlin, java = role_row['files'], role_row['javaFiles']
    need(not (kotlin.keys() & java.keys()), 'Kotlin/Java class roles must not overlap')
    direct = {}
    for files in (kotlin, java):
        for name in sorted(files):
            row = files[name]
            safe_name(name)
            with _pinned_stream(row, cap):
                pass
            _hash_json(source_pins, (name, identity(row)))
            kind = program_entry_kind(name)
            if kind == 'JAVA_MODULE_DESCRIPTOR':
                module_descriptors.append(dict(origin='CURRENT_'+role,name=name,bytes=row['bytes'],sha256=row['sha256']))
            elif kind == 'PROGRAM_CLASS':
                add_class(name, row, 'CURRENT_' + role)
                direct[name] = row
    if role == 'APP':
        projects = config['projects']
        need(len(projects) == 4 and {p['project'] for p in projects} ==
             {':native-ui', ':api', ':oacp-sdk', ':androidsvg'}, 'Exact project role set')
        add_archive('AUTHORITATIVE_APP_RUNTIME_R', r_locator, r_entries)
        for project in projects:
            label = project['project']
            association = read(project['currentSourceAssociation'])
            need(association['kind'] == 'CURRENT_PROJECT_RUNTIME_ROLE'
                 and association['project'] == label and association['jar'] == project['jar']
                 and association['currentSourceSnapshot'] == c['sourceSnapshot'],
                 'Current project source/body association required')
            source_rows(association['sourceRows'])
            tree = association['compiledTreeMembers']
            for file_row in tree.values():
                verify(file_row)
            if label == ':native-ui':
                need(project['jar'] == c['outputRoles']['actualUiCompileJar'],
                     'Current UI jar must be actual current cohort role')
            locator = _whole_file(project['jar'])
            entries = _program_archive_manifest(locator, cap)
            for name, file_row in tree.items():
                need(name in entries and _same_content(entries[name], file_row), 'Project body/tree mismatch')
            need(label in policy, 'Exact project R policy row required')
            need(all(program_entry_kind(n) != 'PROGRAM_CLASS' or n in tree or n in policy[label] for n in entries),
                 'Unqualified project class')
            add_archive(label, locator, entries, policy[label])
            del entries, tree, association
    else:
        locator = _whole_file(config['testOwnR'])
        add_archive('TEST_OWN_R', locator, _program_archive_manifest(locator, cap))
    r_entries.clear()
    seen = set()
    for origin in origins:
        _hash_json(source_pins, origin)
        key = (origin['container']['sha256'], origin.get('member'))
        need(key not in seen, 'Duplicate runtime origin')
        seen.add(key)
        add_archive(origin['gav'] + ':' + str(origin.get('member')), origin,
                    _program_archive_manifest(origin, cap))
    entries = dict(sorted(classes.items()))
    file_bound = measured_zip_bound(entries, default_compression=zipfile.ZIP_DEFLATED)
    plan = dict(role=role, logicalBytes=logical, fileWorstBoundBytes=file_bound,
                prospectiveFileBoundBytes=file_bound, zipMetadataBytes=metadata,
                containerPolicy='ZIP_DEFLATED_LEVEL_1_NO_RATIO_CREDIT',
                classNames=sorted(n[:-6].replace('/', '.') for n in entries),
                entries=entries, exactRExclusions=excluded, moduleDescriptorExclusions=module_descriptors,
                sourcePinsSha256=source_pins.hexdigest())
    h = hashlib.sha256()
    _hash_json(h, plan)
    plan['planSha256'] = h.hexdigest()
    return plan, direct, groups


def program_plan(c, role, origins, config):
    """Verify current class and whole source identities before any program output."""
    plan, _, _ = _collect_program(c, role, origins, config)
    return plan


def program_jar(path, c, role, origins, config, expected_plan=None):
    """Recompute the complete plan before writing and stream the exact class union."""
    plan, direct, groups = _collect_program(c, role, origins, config)
    if expected_plan is not None:
        need(plan == expected_plan, 'Recomputed program plan differs')
        expected_body = dict(expected_plan)
        del expected_body['planSha256']
        h = hashlib.sha256()
        _hash_json(h, expected_body)
        need(h.hexdigest() == plan['planSha256'], 'Recomputed program plan digest differs')
        del expected_body
    cap = config['maxContainerBytes']
    with zipfile.ZipFile(path, 'x', compression=zipfile.ZIP_DEFLATED,
                         compresslevel=1, allowZip64=True) as archive:
        for name, row in sorted(direct.items()):
            size = row['bytes']
            with archive.open(name, 'w', force_zip64=_needs_zip64(size)) as sink:
                actual = _file_content(row, cap, sink)
                need(_same_content(actual, plan['entries'][name]), 'Program file changed')
        for locator, names in groups:
            with _program_archive(locator, cap) as source:
                for name in names:
                    info = _file_member(source.getinfo(name), 64 * 1024 * 1024)
                    expected = plan['entries'][name]
                    need(info.file_size == expected['bytes'], 'Program member size changed')
                    with _open_member(source, info) as member, archive.open(
                            name, 'w', force_zip64=_needs_zip64(info.file_size)) as sink:
                        _consume_member(member, info, expected, sink)
                    del member
            del source
    del archive, sink
    output = pin(path)
    need(output['bytes'] <= plan['fileWorstBoundBytes'],
         'Actual program container exceeds priced bound; failed output KEEP')
    inventory = zip_inventory(output, max(cap, 64 * 1024 * 1024))
    need(inventory.keys() == plan['entries'].keys() and
         all(_same_content(item, plan['entries'][name]) and
             item['compression'] == zipfile.ZIP_DEFLATED for name, item in inventory.items()),
         'Complete written program inventory differs')
    return dict(file=output, **plan)


def native_identity_reuse(entries, native_rows, association_pin):
    """Reuse completed static verification only for these exact four member byte identities."""
    a = read(association_pin)
    need(a['kind'] == 'EXACT_NATIVE4_STATIC_PROOF_IDENTITY_ASSOCIATION'
         and a['staticProof']['sha256'] ==
             'ba50db325c85e23c26c8dc6dd1c8c4cdb63c7be51f06065845bcf392b46bc80d',
         'Exact retained static native proof required')
    proof = read(a['staticProof'])
    reused = proof['reusedQualifiedLoadProof']
    need(proof['pageBytes'] == 16384 and proof['targetExecuted'] is False
         and proof['runtimeQualified'] is False and reused['previousBooleanPass'] is True,
         'Static proof scope/qualification differs')
    need(reused['unsignedMetadata'] == a['priorUnsignedMetadata']
         and reused['manifest'] == a['priorManifest']
         and reused['verifierSource'] == a['verifierSource']
         and a['verifierSource']['sha256'] ==
             'c03f36ece886b101b0f0f1799bd7643889f59771dc8e2f244cc42f42ffe7fc8b'
         and a['callerSource']['sha256'] ==
             '58e027b3d8901b2f914635b77461655e3bfeac8b4baf6e4b7354206de3895c26',
         'Retained actual verifier/caller evidence differs')
    verify(a['verifierSource']); verify(a['callerSource'])
    old = read(a['priorUnsignedMetadata']); manifest = read(a['priorManifest'])
    need(old['status'] == 'PASS_F8_UNSIGNED_APP_METADATA'
         and manifest['status'] == 'SIGNED_F8_APP_DURABLY_RETAINED'
         and manifest['unsignedMetadata'] == a['priorUnsignedMetadata']
         and old['native4Verified'] is True and old['nativeElf16KiBVerified'] is True
         and manifest['native4Verified'] is True and manifest['nativeElf16KiBVerified'] is True,
         'Retained actual native verification not successful')
    need(len(native_rows) == 4 and {x['name'] for x in native_rows} == set(NATIVE)
         and {n for n in entries if n.startswith('lib/')} == set(NATIVE), 'Exact native4 membership')
    expected = {x['name']: {k:x['file'][k] for k in ('bytes','sha256')} for x in native_rows}
    need(expected == old['native'] == manifest['archiveNativePins'], 'Actual native anchors changed')
    libraries = proof['libraries']
    need(len(libraries) == 4 and len({Path(x['path']).name for x in libraries}) == 4,
         'Static proof library membership')
    by_name = {Path(x['path']).name:x for x in libraries}
    need(a['roles'] == NATIVE, 'JNI/shared versus PIE role policy changed')
    total_loads = 0
    for name, executable in NATIVE.items():
        row = by_name[Path(name).name]
        need({k:entries[name][k] for k in ('bytes','sha256')} == expected[name] ==
             {k:row[k] for k in ('bytes','sha256')}, 'Packaged native/static byte identity differs')
        need(row['bookendsMatch'] is True and row['abi'] == 'arm64-v8a'
             and row['elfClass'] == 'ELF64' and row['endianness'] == 'little'
             and row['elfType'] == 3 and row['machine'] == 183
             and row['staticStatus'] == 'PASS_ELF_HEADER_16K_CHECKS_ONLY'
             and row['relroStatus'] == 'PASS_DOCUMENTED_RELRO_CONDITIONS', 'Native static identity/policy')
        loads = row['loads']; need(loads, 'No qualified PT_LOAD')
        for load in loads:
            align = load['align']
            need(load['type'] == 1 and align >= 16384 and align & (align-1) == 0
                 and load['vaddr'] % align == load['offset'] % align
                 and 0 <= load['filesz'] <= load['memsz']
                 and load['offset'] + load['filesz'] <= row['bytes']
                 and load['static16KiBLoadPass'] is True, 'Qualified load invariant differs')
        total_loads += len(loads)
        # The exact caller executed verify_elf(..., executable=not ...liballdoc.so).
        # Its retained successful metadata and unchanged verifier also cover program headers,
        # all segment bounds, non-executable stack and absent/exact linker64 PT_INTERP by role.
        need(executable is (name != 'lib/arm64-v8a/liballdoc.so'), 'Caller role mismatch')
    need(total_loads == 12, 'Exact retained load membership differs')
    return dict(scope='STATIC_IDENTITY_REUSE_NOT_RUNTIME', association=association_pin,
                actualZipMembers=expected, rolePolicies=NATIVE, loadCount=total_loads,
                inspectionNativeTempBytes=0, runtimeQualified=False)


def _needs_zip64(size):
    return size + (size + 19) // 20 > zipfile.ZIP64_LIMIT


def _file_content(row, cap, sink=None):
    _size_cap(row['bytes'], cap)
    with _physical_stream(row['path'], cap) as (stream, size):
        need(size == row['bytes'], 'Pinned file size differs')
        actual = _stream_identity(stream, size, sink)
        need(_same_content(actual, row), 'Pinned file bytes/SHA differ')
        return actual


def _dex_paths(dex_dir):
    paths = sorted(Path(dex_dir).glob('classes*.dex'))
    _contiguous_dex({p.name for p in paths})
    return paths


def _contiguous_dex(names):
    need(names and names == {'classes.dex'} |
         {'classes' + str(i) + '.dex' for i in range(2, len(names) + 1)},
         'Exact contiguous D8 DEX outputs')


def _apk_plan(package, dex_files, assets, java_resources, native, cap,
              total_cap=None, metadata_reserve=None, package_directories=False):
    members = {}
    sources = {}
    logical = 0
    metadata = 0

    def add(name, content, compression, origin, source):
        nonlocal logical, metadata
        need(name not in members, 'Duplicate APK member: ' + name)
        _size_cap(content['bytes'], cap)
        logical += content['bytes']
        metadata += _metadata_cost(name)
        need(total_cap is None or logical <= total_cap, 'APK uncompressed complete-member cap')
        need(len(members) < ZIP_MEMBER_COUNT_CAP and
             (metadata_reserve is None or metadata <= metadata_reserve),
             'APK ZIP metadata exceeds priced bound')
        need(compression in ZIP_READ_METHODS, 'Only measured STORED or DEFLATED members')
        members[name] = dict(**content, compression=compression, origin=origin)
        sources[name] = source

    with _pinned_stream(package, cap) as source, _source_zip(source) as archive:
        for info in archive.infolist():
            if info.is_dir() and package_directories:
                need(info.orig_filename == info.filename and
                     not stat.S_ISLNK(info.external_attr >> 16), 'Unsafe resource directory')
                safe_name(info.filename[:-1])
                continue
            name = _file_member(info, cap).filename
            need(not name.endswith('.dex') and not name.startswith(('assets/', 'lib/')),
                 'Resource package contains unqualified code/assets/native')
            with _open_member(archive, info) as stream:
                actual = _consume_member(stream, info)
            del stream
            add(name, actual, info.compress_type, 'QUALIFIED_AAPT_PACKAGE', ('package', name))
    del source, archive
    need('AndroidManifest.xml' in members and 'resources.arsc' in members,
         'Resource package incomplete')
    _contiguous_dex(set(dex_files))
    for name, row in dex_files.items():
        actual = _file_content(row, cap)
        add(name, actual, zipfile.ZIP_DEFLATED, 'ACTUAL_DIRECT_D8', ('file', row))
    for row in assets:
        name = 'assets/' + safe_name(row['name'])
        actual = _file_content(row['file'], cap)
        add(name, actual, zipfile.ZIP_DEFLATED, row['origin'], ('file', row['file']))
    for row in java_resources:
        name = safe_name(row['name'])
        need(not name.endswith('.class') and not name.startswith(('res/', 'assets/', 'lib/')),
             'Java resource role mismatch')
        actual = _locator_identity(row['locator'], cap)
        add(name, actual, zipfile.ZIP_DEFLATED, row['origin'], ('locator', row['locator']))
    need(not native or (len(native) == 4 and {x['name'] for x in native} == set(NATIVE)),
         'Exact native4 set required')
    for row in native:
        actual = _file_content(row['file'], cap)
        add(row['name'], actual, zipfile.ZIP_DEFLATED, 'PINNED_NATIVE4', ('file', row['file']))
    plan = dict(members=members, logicalBytes=logical, unsignedFileBoundBytes=measured_zip_bound(members),
                memberCount=len(members), boundKind='CONSERVATIVE_DEFLATE_AND_ZIP_HEADERS_NO_RATIO_CREDIT')
    return plan, sources


def assemble(path, package, dex_dir, assets, java_resources, native, max_bytes, total_cap,
             file_cap, metadata_reserve):
    """Plan every member, then stream exact source bytes into an exclusive output."""
    dex_files = {}
    for dex in _dex_paths(dex_dir):
        physical = os.path.abspath(dex)
        with _physical_stream(physical, max_bytes) as (stream, size):
            actual = _stream_identity(stream, size)
        dex_files[dex.name] = dict(path=physical, bytes=size, sha256=actual['sha256'])
    plan, sources = _apk_plan(package, dex_files, assets, java_resources, native, max_bytes,
                              total_cap, metadata_reserve, package_directories=True)
    members = plan['members']
    need(plan['unsignedFileBoundBytes'] <= file_cap, 'APK ZIP bound exceeds admitted file cap')
    with _pinned_stream(package, max_bytes) as resource, _source_zip(resource) as linked:
        with zipfile.ZipFile(path, 'x', allowZip64=True) as output:
            for name, expected in sorted(members.items()):
                source_kind, source = sources[name]
                info = zipfile.ZipInfo(name)
                info.compress_type = expected['compression']
                info.file_size = expected['bytes']
                with output.open(info, 'w') as sink:
                    if source_kind == 'package':
                        entry = _file_member(linked.getinfo(name), max_bytes)
                        need(entry.file_size == expected['bytes'] and
                             entry.compress_type == expected['compression'],
                             'Linked-resource member size or compression changed')
                        with _open_member(linked, entry) as stream:
                            actual = _consume_member(stream, entry, expected, sink)
                        del stream
                    elif source_kind == 'file':
                        actual = _file_content(source, max_bytes, sink)
                    else:
                        actual = _locator_identity(source, max_bytes, sink)
                    need(all(actual[k] == expected[k] for k in ('bytes', 'sha256', 'crc32')),
                         'APK source bytes/SHA/CRC changed: ' + name)
    del linked, output, sink
    need({p.name for p in _dex_paths(dex_dir)} == dex_files.keys(), 'D8 output membership changed')
    row = pin(path)
    need(row['bytes'] <= plan['unsignedFileBoundBytes'],
         'Actual unsigned APK exceeds bound; failed output KEEP')
    result = zip_inventory(row, max_bytes)
    need(result.keys() == members.keys() and
         all(all(item[k] == members[name][k] for k in ('bytes', 'sha256', 'crc32', 'compression'))
             for name, item in result.items()), 'Complete APK inventory differs')
    return dict(file=row, entries=result, originByName={n: v['origin'] for n, v in members.items()})


def zip_inventory(row, cap):
    out = {}
    with _pinned_stream(row, row['bytes']) as source, _source_zip(source) as archive:
        for info in archive.infolist():
            _file_member(info, cap)
            with _open_member(archive, info) as stream:
                actual = _consume_member(stream, info)
            out[info.filename] = dict(**actual, compression=info.compress_type)
    return dict(sorted(out.items()))


def measured_zip_bound(members, default_compression=None):
    """Conservative raw-deflate expansion plus both ZIP headers; no compression ratio."""
    need(members and len(members) <= ZIP_MEMBER_COUNT_CAP, 'Priced ZIP member count')
    total = 1024 * 1024  # EOCD/ZIP64/metadata allowance, in addition to per-entry headers.
    for name, row in members.items():
        n = row['bytes']
        compression = row.get('compression', default_compression)
        need(type(n) is int and n >= 0 and compression in ZIP_READ_METHODS,
             'Only measured STORED or DEFLATED members')
        payload = n if compression == zipfile.ZIP_STORED else n + (n+7)//8 + (n+63)//64 + 64
        total += payload + _metadata_cost(name)
    return total


def measured_member_plan(resources, dex_files, native, container_cap):
    plan, _ = _apk_plan(resources['package'], dex_files, resources['assets'],
                        resources['javaResources'], native, container_cap)
    for member in plan['members'].values():
        del member['crc32']
    return plan


def alignment_and_signature_bounds(unsigned, inventory, signature_headroom):
    need(type(signature_headroom) is int and signature_headroom >= 4*1024*1024,
         'Reviewed signature headroom cannot be silently reduced')
    padding = sum((16384 if n.startswith('lib/') and n.endswith('.so') and x['compression'] == 0 else 4)-1
                  for n, x in inventory.items())
    aligned = unsigned['bytes'] + padding + 1024*1024
    return dict(alignedFileBoundBytes=aligned, signedFileBoundBytes=aligned+signature_headroom,
                signatureHeadroomBytes=signature_headroom,
                toolOutputBoundsArePostcheckedNotFilesystemQuotas=True)


def require_last_consumer(record, bindings_pin, operator_pid, stage, targets,
                          origins, inspection, code):
    """Pure scoped metadata predicate; driver separately proves all real closures and bytes."""
    need(record['kind'] == 'OWN_SUCCESSFUL_DERIVED_ROLE_LAST_CONSUMER_RECORD'
         and record['bindings'] == bindings_pin and record['operatorPid'] == operator_pid
         and record['stage'] == stage and record['targets'] == targets
         and record['producerClosures'] == origins and record['inspectionClosure'] == inspection
         and record['code'] == code and record['knownExternalRawReaders'] == []
         and record['wholeKnownReaderSetReconciled'] is True
         and record['futureRawReadPolicy'] == 'NEW_PRODUCER_REQUIRED_NO_SILENT_MISSING_PIN',
         'Current scoped last-consumer record absent/different')
