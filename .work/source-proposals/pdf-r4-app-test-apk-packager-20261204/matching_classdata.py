"""Receipt and current-file qualification for a future closed matching class cohort. No CLI or writes."""
import hashlib
import json
import os
import runpy
from pathlib import Path


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def pin(path):
    path = Path(path)
    require(path.is_file() and path.resolve(strict=True) == path, 'Physical regular input required')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        after = os.fstat(stream.fileno())
    named = path.stat()
    require(all(getattr(before, k) == getattr(after, k) == getattr(named, k) for k in
        ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')), 'Input changed while read')
    return dict(path=str(path), bytes=before.st_size, sha256=digest)


def verify(row):
    require(isinstance(row, dict) and set(row) >= {'path', 'bytes', 'sha256'}, 'Future input is UNBOUND')
    actual = pin(row['path'])
    require(actual == {k: row[k] for k in ('path', 'bytes', 'sha256')}, 'Exact file pin differs')
    return actual


def receipt(row):
    verify(row)
    path = Path(row['path'])
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read(8388609)
        after = os.fstat(stream.fileno())
    named = path.stat()
    require(len(raw) <= 8388608 and len(raw) == row['bytes'] and
        hashlib.sha256(raw).hexdigest() == row['sha256'] and
        all(getattr(before, k) == getattr(after, k) == getattr(named, k) for k in
        ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')), 'Receipt changed or exceeds bounded metadata size')
    return json.loads(raw)


def tree(path, expected):
    root = Path(path)
    require(root.is_dir() and root.resolve(strict=True) == root, 'Physical class directory required')
    actual = {}
    for file in sorted(root.rglob('*')):
        require(not file.is_symlink(), 'Class output alias refused')
        if file.is_file():
            row = pin(file)
            actual[file.relative_to(root).as_posix()] = {k: row[k] for k in ('bytes', 'sha256')}
    require(actual == expected and actual, 'Whole class/module membership or bytes differ')
    return dict(path=str(root), files=len(actual), canonicalSha256=hashlib.sha256(
        json.dumps(actual, sort_keys=True, separators=(',', ':')).encode()).hexdigest())


def qualified_view(binding):
    # This reader accepts only actual final successful matching class closure. Origin APP-only
    # provisional/partial records remain separately tagged and cannot satisfy this predicate.
    result = receipt(binding['compileResult'])
    terminal = receipt(binding['compileTerminal'])
    release = receipt(binding['compileRelease'])
    guards = receipt(binding['compileGuards'])
    require(result['status'] == 'MATCHING_APP_TEST_CLASSES_COMPILED_NOT_APK_NOT_RUNTIME' and
        result['exitCode'] == result['gradleExitCode'] == result['driverExitCode'] == terminal['exitCode'] == 0 and
        result['terminal'] == binding['compileTerminal'] and result['guardsAfter'] == binding['compileGuards'] and
        guards['matches'] is True and release['released'] is True and release['result'] == binding['compileResult'],
        'Final matching APP and TEST class success/terminal/guards/release is required')
    require(result['apkProduced'] is False and result['runtimeVerified'] is False,
        'Compiler qualification scope differs')
    closure = receipt(binding['compileClosure'])
    context = receipt(binding['matchingClassContext'])
    require(closure['status'] == 'ORIGINAL_TEST69_SUCCESS_FROZEN37_PHASE_FILES_CATALOGUED' and
        closure['exitCode'] == 0 and closure['originalPhaseWritesComplete'] is True and
        closure['original68Failed32FilesRehashedUnchanged'] is True and
        closure['result'] == binding['compileResult'] and closure['terminal'] == binding['compileTerminal'] and
        closure['guardsAfter'] == binding['compileGuards'] and closure['release'] == binding['compileRelease'] and
        closure['matchingClassContext'] == binding['matchingClassContext'] and
        len(closure['phaseFiles']) == closure['phaseFileCount'] == 37, 'Actual frozen successful class catalogue differs')
    for row in closure['phaseFiles']:
        verify(row)
    require(context['status'] == 'ACTUAL_MATCHING_PDFR4_APP_TEST69_CLASSDATA_NOT_APK_NOT_RUNTIME' and
        context['rootResult'] == binding['compileResult'] and context['rootTerminal'] == binding['compileTerminal'] and
        context['rootGuardsAfter'] == binding['compileGuards'] and context['rootRelease'] == binding['compileRelease'] and
        context['sourcePins'] == binding['sourcePins'] and
        all(context[k] is None for k in ('APK', 'SDK', 'JUnit', 'device', 'runtime', 'signing')),
        'Actual matching context must preserve class-only scope')
    source = receipt(binding['sourcePins'])
    require(result['selectedMethods'] == source['selectors'] and
        result['selectedMethodCount'] == source['selectedCount'] == binding['selectedCount'] and
        len(set(source['selectors'])) == binding['selectedCount'] and
        result['sourceExpectedTestDeclarations'] == source['expectedOwnedTestAnnotations'] == binding['sourceDeclarations'],
        'Actual final selected/declaration source cohort differs')
    for row in source['kotlinSources'] + source['javaSources'] + [source['manifest'], source['serviceRegistration']]:
        verify(row)
    inventory = receipt(result['testClassInventory'])
    require(inventory['selectedMethods'] == source['selectors'] and
        inventory['selectedMethodCount'] == source['selectedCount'] and
        inventory['selectedMethodsExecuted'] is False and inventory['registrationQualification'] is None,
        'Class inventory cannot substitute JUnit registration or runtime qualification')
    test_roots = []
    require(len(inventory['outputs']) == 2, 'Normal Kotlin and Java output inventories required')
    for output in inventory['outputs']:
        rows = output['files']
        expected = {x['relativePath']: {k: x[k] for k in ('bytes', 'sha256')} for x in rows}
        require(len(expected) == len(rows) and any(x.endswith('.class') for x in expected), 'Unique nonempty class inventory required')
        test_roots.append(tree(output['path'], expected))
    require(inventory['kotlinModuleFiles'] and all(row['bytes'] > 0 for row in inventory['kotlinModuleFiles']),
        'TEST Kotlin module missing')
    for row in inventory['kotlinModuleFiles']:
        verify(row)
    app = receipt(result['provisionalAppClassData'])
    # Preserve producer identity; do not rewrite original Gradle1 or provisional fields as PASS.
    require(app['kind'] == 'IN_GRAPH_APP_CLASSDATA' and
        app['status'] == 'PROVISIONAL_PRODUCER_OUTPUT_NOT_COMMAND_TERMINAL' and
        app['gradleCommandPassed'] is None and app['test'] is None and app['apk'] is None and app['runtime'] is None and
        result['appCompileJar'] == app['actualAppCompileJar'], 'Actual APP producer role differs')
    for key in ('actualAppCompileJar', 'actualAppOwnR', 'actualAppRuntimeR'):
        verify(app[key])
    app_roots = [tree(app['appDestination'], app['appFiles']), tree(app['appJavaDestination'], app['appJavaFiles'])]
    partial_helper = verify(binding['partialAppHelper'])
    partial = runpy.run_path(partial_helper['path'])['qualify'](binding['partialAppDescriptor'])
    require(partial['validatedCurrentAppBytes'] is True and partial['proof'] == app and
        partial['origin'] == binding['partialAppDescriptor'] == result['completedAppOrigin'] and
        partial['postClosureProof'] == result['completedAppProducerByteProof'] and
        result['originalMatchingCommandPassed'] is False and result['appClassProductionRepeated'] is False,
        'APP-only origin/full byte proof or matching TEST continuation differs')
    ui_descriptor = receipt(result['immutableUiClassData'])
    require(result['immutableUiClassData'] == binding['uiAuthority'] and
        ui_descriptor['kind'] == 'FRESH_SUCCESSFUL_CLASSDATA', 'Independent UI producer authority differs')
    ui_result = receipt(ui_descriptor['rootResult'])
    ui_release = receipt(ui_descriptor['release'])
    ui_terminal = receipt(ui_descriptor['actualTerminal'])
    ui = receipt(ui_descriptor['outputByteProof'])
    ui_provenance = receipt(ui_descriptor['classProvenance'])
    ui_qualified = receipt(ui_descriptor['qualifiedOutputProof'])
    require(ui_result['exitCode'] == ui_result['gradleExitCode'] == ui_terminal['exitCode'] == 0 and
        ui_release['released'] is True and ui_release['result'] == ui_descriptor['rootResult'] and
        ui_result['terminal'] == ui_descriptor['actualTerminal'] and
        ui_result['actualProvenance'] == ui_descriptor['classProvenance'] and
        ui_result['outputProof'] == ui_descriptor['qualifiedOutputProof'] and
        ui_provenance['qualifiedOutputProof'] == ui_descriptor['qualifiedOutputProof'] and
        ui_qualified['receipt'] == ui_descriptor['outputByteProof'], 'Immutable UI closed producer joins differ')
    require(ui_provenance['uiTree'] == binding['uiTree'] and
        ui_provenance['actualUiSourceReceipt'] == binding['uiSourceReceipt'], 'UI source/projection identity differs')
    for key in ('actualUiCompileJar', 'actualUiModuleMetadata', 'actualUiOwnR'):
        require(ui_qualified[key] == ui[key] == binding['uiRoles'][key], 'Independent UI artifact role differs')
        verify(ui[key])
    ui_roots = [tree(ui['uiDestination'], ui['uiFiles'])]
    module = Path(ui['actualUiModuleMetadata']['path']).relative_to(Path(ui['uiDestination'])).as_posix()
    require(ui['uiFiles'][module] == {k: ui['actualUiModuleMetadata'][k] for k in ('bytes', 'sha256')},
        'Whole UI raw module inventory differs')
    # The descriptor also records a historical APP cohort; none of its APP roles authorize this target.
    observed = receipt(result['observedConsumerBindings'])
    require(observed['targetApp']['compileJar'] == app['actualAppCompileJar'] and
        observed['targetApp']['normalFriendsObserved'] is True and observed['targetApp']['normalFriends'],
        'Actual normal APP friends are required')
    audits = {key: receipt(row) for key, row in result['sourceAudits'].items()}
    require(all(audits[key]['sourcePins'] == binding['sourcePins'] for key in ('graph', 'kotlin', 'java')) and
        audits['javaInputs'] == audits['javaAfter'] and
        audits['javaInputs']['scope'] == 'NORMAL_JAVAC_TASK_CONFIGURATION_NOT_OS_ARGV',
        'Actual source/Kotlin/normal Java compiler audits differ')
    profile = audits['testProfile']
    require(profile['debug'] is True and profile['readerTiming'] is True and
        app['diagnosticBuildConfig']['debug'] is True and app['diagnosticBuildConfig']['readerTiming'] is True,
        'Matching diagnostic source profile required')
    verify(profile['file']); verify(app['diagnosticBuildConfig']['file'])
    return dict(result=result, app=app, observed=observed, source=source,
        currentAppClassTrees=app_roots, currentTestClassTrees=test_roots, currentUiClassTrees=ui_roots,
        originGradleCommandPassed=app['gradleCommandPassed'], finalMatchingClassCommandPassed=True,
        apkQualified=False, sdkQualified=False, runtimeVerified=False)
