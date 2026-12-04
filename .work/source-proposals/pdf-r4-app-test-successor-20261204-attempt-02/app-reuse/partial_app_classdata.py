"""Explicit partial APP class-data reuse from closed Gradle TEST failure; no CLI/emission/mutation."""
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import zipfile

HERE = Path(__file__).resolve().parent
INTERFACE_SHA = '8627d869c21663d5e23e955cbaf3ac2f2fcd6d182b65806182a5f83fd7e80aa5'
DESCRIPTOR_SHA = 'c38d823e433bb953c497fdd3fcf17492b2bf442df464c7ddb9e9bab5a5ca5cea'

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


def read(row):
    path = Path(row['path'])
    require(path.is_file() and path.resolve(strict=True) == path, 'Expected physical JSON receipt')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read(4194305)
        after_fd = os.fstat(stream.fileno())
    after_name = path.stat()
    keys = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    require(all(getattr(before, key) == getattr(after_fd, key) == getattr(after_name, key) for key in keys),
            'JSON receipt changed while read')
    require(len(raw) <= 4194304 and len(raw) == row['bytes'] and
            hashlib.sha256(raw).hexdigest() == row['sha256'], 'Exact JSON byte buffer differs')
    return json.loads(raw)


def tree(path):
    path = Path(path)
    require(path.is_dir() and path.resolve(strict=True) == path, 'Physical new output directory required')
    result = {}
    for entry in sorted(path.rglob('*')):
        require(not entry.is_symlink(), 'Output alias refused')
        if entry.is_file():
            row = pin(entry)
            result[str(entry.relative_to(path))] = {k: row[k] for k in ('bytes', 'sha256')}
    require(result, 'Empty compiler output')
    return result


def zip_entries(path):
    verify(pin(path))
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        require(len(names) == len(set(names)), 'Duplicate JAR entry')
        result = {}
        for entry in archive.infolist():
            require(not entry.filename.startswith('/') and '..' not in Path(entry.filename).parts,
                    'Unsafe JAR entry')
            if entry.is_dir():
                continue
            data = archive.read(entry)
            result[entry.filename] = dict(bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
    return result


def union_classes(*maps):
    result = {}
    for rows in maps:
        for name,row in rows.items():
            if not name.endswith('.class'): continue
            require(name not in result, 'Duplicate generated/compiled class: '+name)
            result[name] = row
    return result


def current_record(path):
    row = pin(path)
    return row, read(row)


def _qualified_original_proof(d):
    interface_path = Path(d['interface']['path'])
    interface_pin = verify(d['interface'])
    require(interface_pin['sha256'] == INTERFACE_SHA, 'Exact PDF R4 interface differs')
    interface = read(interface_pin)
    phase = Path(interface['phase'])
    start_pin, start = current_record(phase / 'START.json')
    require(start_pin == d['start'], 'Original START receipt changed')
    bpath = Path(d['bindings']['path']).absolute()
    require(start['bindings'] == d['bindings'], 'Original START/BIND pin differs')
    require(start['phase'] == str(phase) and start['bindings']['path'] == str(bpath), 'Current START path/phase differs')
    b = read(start['bindings'])
    bindings_sha = start['bindings']['sha256']
    production = b['appProduction']
    require(start['sourceOverlay'] == production['sourceOverlay'] and
            production['proofTask'] == interface['appProofTask'], 'Current source overlay/proof task differs')
    verify(production['proofScript']); verify(production['mainAuditScript'])
    require(production['proofScript'] == d['proofImplementation'] and
            production['mainAuditScript'] == d['mainAuditScript'], 'Exact original APP helper roles differ')
    overlay = read(production['sourceOverlay'])
    require(overlay['checkout'] == interface['checkout'] and overlay['appOutput'] == interface['newAppOutput'],
            'APP output/source checkout differs')
    adoption = read(overlay['canonicalAdoption'])
    products = [row['postimage'] for row in adoption['targets'] if row['kind'] == 'PRODUCT']
    require(products == overlay['addedSources'] and len(products) == 3, 'Exact three adopted R4 product inputs differ')
    for row in products:
        verify(row)
    base_inputs = read(overlay['baseAppKotlinAudit'])
    removed = {row['path'] for row in overlay['removedSources']}
    require(len(base_inputs['kotlinSources']) == 245 and len(removed) == 2, 'Old source-membership basis differs')
    expected = {row['physicalPath']: {k: row[k] for k in ('bytes', 'sha256')}
                for row in base_inputs['kotlinSources'] if row['physicalPath'] not in removed}
    expected.update({row['path']: {k: row[k] for k in ('bytes', 'sha256')} for row in products})
    selected = {row['path']: {k: row[k] for k in ('bytes', 'sha256')} for row in overlay['selectedSources']}
    require(len(selected) == len(overlay['selectedSources']) == overlay['kotlinSourceCount'] == 246
            and selected == expected, 'Exact 245 minus2 plus3 readonly overlay differs')
    evidence = {}
    for key, name in [('kotlinInputs','KOTLIN-INPUTS'), ('kotlinOutputs','KOTLIN-OUTPUTS'),
                      ('javaInputs','JAVA-INPUTS'), ('javaOutputs','JAVA-OUTPUTS'),
                      ('jarAudit','JAR-OUTPUT'), ('producerActions','PRODUCER-ACTIONS')]:
        row, value = current_record(phase / ('APP-PDF-R4-' + name + '.json'))
        require(row == d['compilerEvidence'][key], 'Original compiler audit pin differs')
        evidence[key] = row
        if key in ('kotlinInputs','javaInputs','jarAudit','producerActions'):
            require(value['phase'] == str(phase) and value['bindingsSha256'] == bindings_sha,
                    'Current producer audit phase/binding differs: ' + key)
    kotlin = read(evidence['kotlinInputs']); java = read(evidence['javaInputs'])
    kotlin_out = read(evidence['kotlinOutputs']); java_out = read(evidence['javaOutputs'])
    actions = read(evidence['producerActions'])['tasks']
    producers = {':app:compileDebugKotlin', ':app:compileDebugJavaWithJavac',
                 ':app:bundleDebugClassesToCompileJar', ':app:generateDebugBuildConfig', ':app:processDebugResources'}
    require(set(actions) == producers, 'Exact normal APP producer actions missing')
    for path, state in actions.items():
        require(state['task'] == path and state['executed'] is True and state['skipped'] is False
                and state['upToDate'] is False and state['noSource'] is False and state['failure'] is None
                and state['actionTypes'], 'Fresh APP producer action did not complete: ' + path)
    require(kotlin['sourceOverlay'] == production['sourceOverlay'] and kotlin['task'] == ':app:compileDebugKotlin'
            and kotlin['moment'] == 'AT_COMPILE_AFTER_DEPENDENCY_PRODUCERS'
            and kotlin['compilerExecutionStrategy'] == 'in-process', 'Actual APP Kotlin entry audit differs')
    actual = {row['physicalPath']: {k: row[k] for k in ('bytes','sha256')} for row in kotlin['kotlinSources']}
    require(actual == selected and len(actual) == len(kotlin['kotlinSources']), 'Actual compiler APP246 source set differs')
    for path, row in actual.items():
        verify(dict(path=path, **row))
    app_output = Path(interface['newAppOutput'])
    old_app = Path(overlay['oldAppOutput'])
    libraries = kotlin['orderedExistingCompilerDependencies']
    forbidden_app_roots = [old_app, Path('/dev/shm/alldoc-control8a-build-c64cc5a/primary-r7-9aac9002-app-output-20261204')]
    require(not any(Path(row['physicalPath']).is_relative_to(root) for row in kotlin['orderedTaskLibraries']
                    for root in forbidden_app_roots), 'Old APP output leaked into new APP compiler libraries')
    for row in libraries:
        if not row['directory']:
            verify(dict(row, path=row['physicalPath']))
    ui_expected = overlay['immutableUiCompileJar']
    ui_rows = [row for row in libraries if row['physicalPath'] == ui_expected['path']]
    require(len(ui_rows) == 1 and all(ui_rows[0][k] == ui_expected[k] for k in ('bytes','sha256')),
            'APP did not consume the independently qualified immutable UI artifact exactly once')
    own_rows = [row for row in libraries if not row['directory'] and Path(row['physicalPath']).is_relative_to(app_output)
                and Path(row['physicalPath']).name == 'R.jar']
    require(len(own_rows) == 1, 'Actual fresh ordinary APP compile R input missing')
    own_r = pin(own_rows[0]['physicalPath'])
    config = kotlin['diagnosticBuildConfig']; generated = overlay['generatedBuildConfig']
    require(config['file']['physicalPath'] == generated['path'] and config['file']['bytes'] == 861
            and config['file']['sha256'] == generated['sha256']
            and config['debug'] is True and config['readerTiming'] is True and config['variant'] == 'debug'
            and config['property'] == 'alldocReaderTiming' and config['propertyValue'] == 'true', 'Actual generated QA BuildConfig differs')
    verify(dict(path=generated['path'], bytes=861, sha256=generated['sha256']))
    text = Path(generated['path']).read_text()
    require(re.search(r'public static final boolean DEBUG\s*=\s*(?:true|Boolean\.parseBoolean\("true"\));', text)
            and re.search(r'public static final boolean READER_TIMING\s*=\s*true;', text), 'Generated QA source predicates differ')
    expected_java = {row['path']: {k: row[k] for k in ('bytes','sha256')} for row in overlay['normalJavaSourcePins']}
    expected_java[generated['path']] = {k: generated[k] for k in ('bytes','sha256')}
    actual_java = {row['physicalPath']: {k: row[k] for k in ('bytes','sha256')} for row in java['sources']}
    require(java['task'] == ':app:compileDebugJavaWithJavac' and actual_java == expected_java
            and len(actual_java) == len(java['sources']), 'Normal Java/generated source producer closure differs')
    for path, row in actual_java.items():
        verify(dict(path=path, **row))
    for output in [kotlin_out, java_out]:
        require(output['directory'] is True and Path(output['physicalPath']).is_relative_to(app_output),
                'Compiler destination is not inside ONE fresh APP output')
    app_dir, java_dir = Path(kotlin_out['physicalPath']), Path(java_out['physicalPath'])
    app_files, java_files = tree(app_dir), tree(java_dir)
    for raw, files in [(kotlin_out,app_files),(java_out,java_files)]:
        require(files == {row['relativePath']: {k: row[k] for k in ('bytes','sha256')} for row in raw['files']},
                'Completed class bytes differ from task doLast audit')
    require('app/smallthingz/alldoc/BuildConfig.class' in java_files, 'Ordinary Java BuildConfig class missing')
    runtime_r = pin(app_output/'intermediates/compile_and_runtime_r_class_jar/debug/processDebugResources/R.jar')
    jar = pin(app_output/'intermediates/compile_app_classes_jar/debug/bundleDebugClassesToCompileJar/classes.jar')
    jar_audit = read(evidence['jarAudit'])
    require(jar_audit['task'] == ':app:bundleDebugClassesToCompileJar' and
            all(jar_audit['artifact'][k] == jar[k] for k in ('path','bytes','sha256')), 'Current bundle compile JAR audit differs')
    entries = zip_entries(jar['path'])
    require({name: row for name,row in entries.items() if name.endswith('.class')} ==
            union_classes(app_files, java_files, zip_entries(runtime_r['path'])), 'Full fresh APP compile JAR class-byte union differs')
    modules = [name for name in app_files if name.startswith('META-INF/') and name.endswith('.kotlin_module')]
    require(len(modules) == 1 and [name for name in entries if name.endswith('.kotlin_module')] == modules
            and entries[modules[0]] == app_files[modules[0]], 'Fresh APP Kotlin module metadata differs')
    proof = dict(kind='IN_GRAPH_APP_CLASSDATA', status='PROVISIONAL_PRODUCER_OUTPUT_NOT_COMMAND_TERMINAL',
        phase=str(phase), bindingsSha256=bindings_sha, sourceOverlay=production['sourceOverlay'],
        sourceIdentity=overlay['sourceIdentity'], checkout=interface['checkout'], appOutput=str(app_output),
        actualAppCompileJar=jar, actualAppOwnR=own_r, actualAppRuntimeR=runtime_r,
        appDestination=str(app_dir), appFiles=app_files, appJavaDestination=str(java_dir), appJavaFiles=java_files,
        appJavaOutputs=java_out, appModuleMetadata=dict(name=modules[0], **app_files[modules[0]]),
        diagnosticBuildConfig=config, qaProfile=dict(debug=True,readerTiming=True,variant='debug'),
        compilerEvidence=evidence, producerStart=start_pin, test=None, apk=None, runtime=None, gradleCommandPassed=None)
    return proof



def _closed_origin(d):
    require(d['kind'] == 'PARTIAL_APP_CLASSDATA_AFTER_FAILED_MATCHING_TEST_COMMAND', 'Explicit partial APP kind required')
    result, terminal, before, after, release = (read(d[key]) for key in
        ('result','terminal','guardsBefore','guardsAfter','release'))
    start, bindings, command, graph = (read(d[key]) for key in ('start','bindings','command','graph'))
    proof = read(d['appProof'])
    post, catalogue, final = (read(d[key]) for key in ('postClosureAppProof','originClosure','originFinal'))
    facts = dict(originGradlePassed=False, originGradleExitCode=1, matchingTESTCompiled=False,
                 APPproducerActionsCompleted=True, APK=False, SDK=False, runtime=False,
                 sourceAuthoredFreshByteQualification=False)
    require(d['qualification'] == facts and result['status'] == 'GRADLE_FAILURE'
            and result['exitCode'] == result['gradleExitCode'] == result['driverExitCode'] == terminal['exitCode'] == 1
            and result['apkProduced'] is False and result['runtimeVerified'] is False,
            'Original whole command must remain failed, no TEST/APK/runtime success')
    require(result['terminal'] == d['terminal'] and result['guardsAfter'] == d['guardsAfter']
            and result['retainedOldAppAndUiClassDataPreserved'] is True
            and after['matches'] is True and after['state'] == before
            and release['released'] is True and release['result'] == d['result']
            and release['retainedOldAppAndUiClassDataPreserved'] is True, 'Failed command guard/release joins differ')
    require(start['phase'] == d['originPhase'] and start['bindings'] == d['bindings']
            and start['sourceOverlay'] == d['sourceOverlay'] and start['command'] == d['command']
            and start['acceptance'] == d['sourceCouncil'] and start['argv'] == command['argv']
            and start['cwd'] == command['cwd'], 'Original START/BIND/command/source joins differ')
    council = read(d['sourceCouncil'])
    require(council['decision'] == 'ACCEPT', 'Original source council did not accept')
    require(graph['allowed'] is True and graph['producerDependencyChainAllowed'] is True
            and graph['requested'] == command['argv'][-5:], 'Original graph/producer order differs')
    require(proof['kind'] == 'IN_GRAPH_APP_CLASSDATA'
            and proof['status'] == 'PROVISIONAL_PRODUCER_OUTPUT_NOT_COMMAND_TERMINAL'
            and proof['phase'] == d['originPhase'] and proof['bindingsSha256'] == d['bindings']['sha256']
            and proof['producerStart'] == d['start'] and proof['sourceOverlay'] == d['sourceOverlay']
            and proof['compilerEvidence'] == d['compilerEvidence']
            and all(proof[k] == v for k,v in d['qualifiedAppRoleFacts'].items())
            and all(proof[k] is None for k in ('gradleCommandPassed','test','apk','runtime')),
            'Original provisional APP proof cannot be retagged as whole command PASS')
    require(catalogue['status'] == 'ORIGINAL_MATCHING68_CLOSEDFAIL_FROZEN32_PHASE_FILES_CATALOGUED'
            and catalogue['phase'] == d['originPhase'] and catalogue['exitCode'] == 1
            and catalogue['wholeCommandPassed'] is False and catalogue['testClassCompilationPassed'] is False
            and catalogue['result'] == d['result'] and catalogue['terminal'] == d['terminal']
            and catalogue['guardsAfter'] == d['guardsAfter'] and catalogue['release'] == d['release']
            and catalogue['provisionalAppProof'] == d['appProof']
            and catalogue['originalPhaseWritesCompleteNoFurtherAppends'] is True
            and catalogue['phaseFileCount'] == len(catalogue['phaseFiles']) == 32,
            'Authoritative closed failed phase catalogue differs')
    for row in catalogue['phaseFiles']:
        verify(row)  # Frozen original metadata/log leaves only, never current HEAD/canonical replay.
    require(final['closure'] == d['originClosure'] and final['postAppProof'] == d['postClosureAppProof']
            and final['noActiveOwnSession'] is True and final['oldAPPrawRetirementConditionMet'] is False,
            'Final failed-window handoff differs')
    require(post['status'] == 'NEW_APP_PRODUCER_BYTES_MATCH_PROVISIONAL_AFTER_FAILED_MATCHING_COMMAND'
            and post['originalResult'] == d['result'] and post['originalTerminal'] == d['terminal']
            and post['originalGuardsAfter'] == d['guardsAfter'] and post['originalRelease'] == d['release']
            and post['inGraphProvisionalProof'] == d['appProof'] and post['sourceOverlay'] == d['sourceOverlay']
            and post['originalPhaseUnmodified'] is True and post['matchingCommandPassed'] is False
            and post['testClassCompilationPassed'] is False and post['testClassQualification'] is None
            and post['wholeKotlinJavaModuleMembershipAndShaMatchInGraphProof'] is True
            and all(post[k] is None for k in ('APK','SDK','JUnit','runtime'))
            and post['diagnosticBuildConfig'] == proof['diagnosticBuildConfig']
            and post['qaProfile'] == proof['qaProfile'], 'Actual post-JVM APP-only byte proof joins differ')
    app_tasks = [':app:compileDebugKotlin', ':app:compileDebugJavaWithJavac', ':app:bundleDebugClassesToCompileJar']
    require(d['appReuseTasks'] == post['originalNormalAppProducerTasks'] == app_tasks, 'Exact APP3 reuse tasks differ')
    raw = Path(d['commandLog']['path']).read_bytes()
    require(len(raw) == d['commandLog']['bytes'] and hashlib.sha256(raw).hexdigest() == d['commandLog']['sha256'], 'Original log buffer changed')
    log = raw.decode('utf-8', 'strict').splitlines()
    for task in app_tasks + [':app:qualifyPdfR4AppClassData']:
        require([line for line in log if line.split()[:3] == ['>','Task',task]] == ['> Task '+task], 'Actual APP producer task did not execute: '+task)
    require([line for line in log if line.split()[:3] == ['>','Task',':app:compileDebugAndroidTestKotlin']] ==
            ['> Task :app:compileDebugAndroidTestKotlin FAILED'] and
            not any(line.split()[:3] == ['>','Task',':app:compileDebugAndroidTestJavaWithJavac'] for line in log),
            'Known TEST Kotlin failure/no TEST Java completion differs')
    overlay = read(d['sourceOverlay'])
    require(post['currentR4Products'] == overlay['addedSources'], 'Post-JVM adopted product source differs')
    module = proof['appModuleMetadata']
    module_pin = dict(path=str(Path(proof['appDestination'])/module['name']), bytes=module['bytes'], sha256=module['sha256'])
    expected_roles = [proof['actualAppCompileJar'],proof['actualAppOwnR'],proof['actualAppRuntimeR'],module_pin]
    require(post['actualNewAppArtifacts'] == expected_roles, 'Post-JVM APP JAR/module/R roles differ')
    for key, label, directory in [('appFiles','actualAppKotlinTree','appDestination'), ('appJavaFiles','actualAppJavaTree','appJavaDestination')]:
        digest = hashlib.sha256(json.dumps(proof[key],sort_keys=True,separators=(',',':')).encode()).hexdigest()
        require(post[label]['path'] == proof[directory] and post[label]['files'] == len(proof[key])
                and post[label]['canonicalSha256'] == digest, 'Post-JVM whole class/module membership digest differs')
    return proof


def qualify(descriptor_pin):
    require(descriptor_pin['path'] == str(HERE/'PARTIAL-APP-CLASSDATA.json') and
            descriptor_pin['sha256'] == DESCRIPTOR_SHA, 'Use the exact reviewed partial APP descriptor')
    d = read(descriptor_pin)
    proof = _closed_origin(d)
    rechecked = _qualified_original_proof(d)  # Same original source/class/JAR/QA predicates, NO emission.
    require(rechecked == proof, 'Fresh original APP byte qualification differs from c2d9 proof')
    return dict(proof=proof, qualification=d['qualification'], origin=descriptor_pin,
                postClosureProof=d['postClosureAppProof'], validatedCurrentAppBytes=True)
