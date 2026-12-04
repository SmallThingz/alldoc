"""Inspect future unsigned R7 APP and combined39 TEST with maintained SDK/DEX recipes."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import types
import zipfile

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
CERT = '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
APP = 'app.smallthingz.alldoc'
TESTS = APP + '.test'
OWNERS = {
    APP + '.ui.MarkdownHistoryTextFieldTest': 29,
    APP + '.ui.NativeSelectionEdgeAnchorTest': 4,
    'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest': 3,
    APP + '.ui.MarkdownReturnEditsRecoveryTest': 2,
    APP + '.ui.PdfCrossPageScanPinchTest': 1,
}
REGISTRATIONS = [
    ['androidx.test.runner.AndroidJUnitRunner', APP],
    [APP + '.ui.fixturecleanup.FixtureCleanupInstrumentation$Reader', APP],
    [APP + '.ui.fixturecleanup.FixtureCleanupInstrumentation$AndroidX', TESTS],
]


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def shape(row):
    return {key: row[key] for key in ('path', 'bytes', 'sha256')}


def artifact_pin(path):
    require(path.is_file() and path.resolve(strict=True) == path, f'Expected physical artifact: {path}')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    after = path.stat()
    keys = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    require(all(getattr(before, key) == getattr(after, key) for key in keys), f'Artifact changed: {path}')
    return dict(path=str(path), bytes=before.st_size, sha256=digest)


def normalized_root(row, required_entries=()):
    if row['kind'] == 'jar':
        path = Path(row['path'])
        require(artifact_pin(path) == shape(row), 'JAR artifact pin differs')
        files = []
        with zipfile.ZipFile(path) as archive:
            entries = archive.infolist()
            names = [entry.filename for entry in entries]
            require(len(names) == len(set(names)), 'Duplicate JAR entry')
            for entry in entries:
                name = entry.filename
                relative = name[:-1] if entry.is_dir() else name
                require(name == entry.orig_filename and relative and Path(relative).parts and '\\' not in relative and ':' not in relative and
                        not Path(relative).is_absolute() and '..' not in Path(relative).parts and
                        Path(relative).as_posix() == relative, 'Unsafe or noncanonical JAR entry')
                if entry.is_dir():
                    continue
                data = archive.read(entry)
                files.append(dict(name=name, bytes=len(data), sha256=hashlib.sha256(data).hexdigest()))
        require(files, 'Empty JAR inventory')
        require(artifact_pin(path) == shape(row), 'JAR artifact changed during inventory')
        result = dict(path=row['path'], kind='jar', artifact=shape(row), files=sorted(files, key=lambda child: child['name']))
    else:
        require(row['kind'] == 'directory', 'Unsupported actual output root')
        directory = Path(row['path'])
        require(directory.is_dir() and directory.resolve(strict=True) == directory, 'Physical output directory required')
        files = []
        for child in row['files']:
            relative = child.get('relativePath', child.get('name'))
            require(relative and not Path(relative).is_absolute() and '..' not in Path(relative).parts, 'Invalid output relative path')
            actual_child = artifact_pin(directory / relative)
            require(all(actual_child[key] == child[key] for key in ('bytes', 'sha256')), 'Output file differs')
            files.append(dict(name=relative, bytes=child['bytes'], sha256=child['sha256']))
        require(sorted(p.relative_to(directory).as_posix() for p in directory.rglob('*') if p.is_file()) == sorted(row['name'] for row in files), 'Output directory inventory differs')
        result = dict(path=str(directory), kind='directory', artifact=None, files=files)
    for expected in required_entries:
        require([child for child in result['files'] if child['name'] == expected['name']] == [expected],
                'Required class/module inventory row differs: ' + expected['name'])
    return result


def inspect(config, report):
    actual = config['actual']
    evidence = report['inputs'] = {}

    def read(path, expected=None):
        path = Path(path)
        require(path.is_file() and path.resolve(strict=True) == path and path.stat().st_size <= 2097152,
                f'Expected physical bounded receipt/source: {path}')
        raw = path.read_bytes()
        row = dict(path=str(path), bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())
        require(expected is None or row == shape(expected), f'Receipt/source changed: {path}')
        evidence[str(path)] = row
        return raw

    def receipt(row):
        return json.loads(read(row['path'], row))

    def verify_artifact(row):
        require(artifact_pin(Path(row['path'])) == shape(row), f'Artifact pin differs: {row["path"]}')

    def load_recipe(name):
        row = config['recipes'][name]
        namespace = dict(__name__='combined39_retained_' + name, __file__=row['path'])
        exec(compile(read(row['path'], row), row['path'], 'exec'), namespace)
        return namespace

    source = receipt(config['sourcePins'])
    manifest = receipt(config['selectors'])
    read(config['sourceCouncil']['path'], config['sourceCouncil'])
    receipt(config['schema'])
    require(source['scope'] == manifest['scope'] == 'ALLDOC_COMBINED39' and
            source['publication']['commit'] == '9aac9002bf694bea50b103fb5ba82dd96a100ca5' and
            source['publication']['tree'] == '1c88daa8211abb911ee8309d5dae895e6d662cbe', 'Source authority differs')
    selectors = manifest['selectors']
    require(len(selectors) == len(set(selectors)) == 39 and manifest['ownerCounts'] == OWNERS and
            source['expectedOwnedTestAnnotationsByClass'] == OWNERS and source['expectedOwnedTestAnnotations'] == 39 and
            len(source['kotlinSources']) == 17 and len(source['javaSources']) == 3 and
            (source['sourceFileCount'], source['sourceBytes']) == (20, 325041), 'Combined39 source closure differs')
    for row in source['kotlinSources'] + source['javaSources'] + [source['manifest'], source['serviceRegistration']]:
        read(row['path'], row)
    association = receipt(config['canonicalAssociation'])
    resolver = load_recipe('canonicalAssociation')['resolve_history_canonical']
    canonical = resolver(association, config['sourcePins'], source,
                         lambda row: read(row['path'], row), require)
    for row in source['requiredCanonicalPostimages']:
        current_row = canonical['current'] if row == canonical['historical'] else row
        read(current_row['path'], current_row)
    bindings = receipt(actual['consumerBindings'])
    require(bindings['sourcePins'] == config['sourcePins'] and bindings['selectors'] == config['selectors'] and
            all(isinstance(bindings.get(key), dict) for key in ('execution', 'targetApp', 'ui420')),
            'Actual combined39 consumer binding missing')
    execution, target, ui = (bindings[key] for key in ('execution', 'targetApp', 'ui420'))
    frozen = receipt(actual['frozenPair'])
    result = receipt(frozen['assemblyResult'])
    complete = receipt(frozen['assemblyComplete'])
    terminal = receipt(frozen['terminal'])
    released = receipt(actual['packagingRelease'])
    require(result == complete and result.get('exitCode') == terminal.get('exitCode') == 0 and
            released.get('released') is True and released['result'] == frozen['assemblyResult'] and
            released['frozenPair'] == actual['frozenPair'], 'Coherent successful packaging closure required')
    compiler_evidence = dict(appInputs=actual['appCompilerInputs'], appOutputs=actual['appCompilerOutputs'],
                             uiInputs=actual['uiCompilerInputs'], uiOutputs=actual['uiCompilerOutputs'],
                             outputByteProof=actual['outputByteProof'], primaryProvenance=actual['primaryProvenance'])
    if actual.get('classDataVariant') == 'RECOVERED_CLASSDATA':
        compiler_evidence['classDataVariant'] = 'RECOVERED_CLASSDATA'
    for document in (frozen, result):
        require(document['app'] == actual['unsignedRoles']['target'] and document['test'] == actual['unsignedRoles']['tests'] and
                document['appSourceCheckpoint'] == document['testSourceCheckpoint'] == source['publication']['commit'] and
                document['appSourceTree'] == document['testSourceTree'] == source['publication']['tree'] and
                document['focusedSourceClosure'] == config['sourcePins'] and
                document['sourceAudits'] == actual['sourceAudits'] and
                document['compilerEvidence'] == compiler_evidence,
                'APK roles/source closure/compiler outputs are not joined by the same packaging provenance')
    require(result['terminal'] == frozen['terminal'], 'Packaging terminal pin differs')
    for key, package, variant, role in [('appMetadata', APP, 'debug', 'target'), ('testMetadata', TESTS, 'debugAndroidTest', 'tests')]:
        require(frozen[key] == result[key], 'AGP output metadata pin differs: ' + key)
        output_metadata = receipt(frozen[key])
        require(output_metadata['applicationId'] == package and output_metadata['variantName'] == variant and
                len(output_metadata['elements']) == 1 and output_metadata['elements'][0]['filters'] == [],
                'Actual single unfiltered AGP output metadata differs: ' + key)
        filename = output_metadata['elements'][0]['outputFile']
        require(filename and Path(filename).name == filename, 'AGP output filename is not a single file')
        output_apk = artifact_pin(Path(frozen[key]['path']).parent / filename)
        require(all(output_apk[field] == actual['unsignedRoles'][role][field] for field in ('bytes', 'sha256')),
                'AGP output file differs from the frozen role APK: ' + role)
    primary = receipt(actual['primaryProvenance'])
    recovered = actual.get('classDataVariant') == 'RECOVERED_CLASSDATA'
    if recovered:
        recovery = load_recipe('recoveredClassData')
        primary = recovery['recovered_view'](primary, receipt, require)
        require(all(primary[key] == actual[value] for key, value in [
            ('actualAppCompilerInputs', 'appCompilerInputs'), ('actualAppCompilerOutputs', 'appCompilerOutputs'),
            ('actualUiCompilerInputs', 'uiCompilerInputs'), ('actualUiCompilerOutputs', 'uiCompilerOutputs'),
            ('outputByteProof', 'outputByteProof')]), 'Recovered compiler/output binding differs')
    else:
        require(actual.get('classDataVariant') is None, 'Unknown class-data variant')
        require(primary['state'] == 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK' and
                primary['sourceQualification'] == 'FRESH_CURRENT_NOT_HISTORICAL' and
                primary['projectCommit'] == source['publication']['commit'] and primary['projectTree'] == source['publication']['tree'] and
                primary['actualUiSourceReceipt'] == config['sourceOnlyUiEvidence'][1] and
                primary['actualUiSourceQualification'] == config['sourceOnlyUiEvidence'][0] and
                all(primary[key] == actual[value] for key, value in [('actualAppCompilerInputs', 'appCompilerInputs'),
                    ('actualAppCompilerOutputs', 'appCompilerOutputs'), ('actualUiCompilerInputs', 'uiCompilerInputs'),
                    ('actualUiCompilerOutputs', 'uiCompilerOutputs')]), 'Actual primary R7 source/compiler bridge differs')
    primary_closed = recovered
    for triple in actual['buildClosures']:
        prior, prior_terminal, prior_release = (receipt(triple[key]) for key in ('result', 'terminal', 'release'))
        require(prior.get('exitCode') == prior_terminal.get('exitCode') == 0 and prior_release.get('released') is True,
                'Named producer build closure is not successful and closed')
        if not recovered and triple['result']['path'] == primary['actualResultPath']:
            require(prior['status'] == primary['state'] and prior['actualProvenance'] == actual['primaryProvenance'] and
                    prior['terminal'] == triple['terminal'] and prior_release['result'] == triple['result'] and
                    prior['outputProof'] == primary['qualifiedOutputProof'], 'Primary producer closure does not join its actual provenance')
            primary_closed = True
    require(primary_closed, 'Actual closed primary compiler result missing')
    audits = {key: receipt(row) for key, row in actual['sourceAudits'].items()}
    require(set(audits) == {'graph', 'kotlin', 'java', 'argumentsAfter'}, 'Four actual compiler/source audits required')
    expected_kotlin = sorted(row['path'] for row in source['kotlinSources'])
    generated = execution['generatedTestBuildConfig']
    read(generated['path'], generated)
    require(generated['bytes'] == 775, 'Generated TEST BuildConfig differs')
    expected_java = sorted([row['path'] for row in source['javaSources']] + [generated['path']])
    for name in ('graph', 'kotlin', 'java'):
        audit = audits[name]
        require(audit['scope'] == 'ALLDOC_COMBINED39' and audit['sourcePins'] == config['sourcePins'] and
                audit['expectedOwnedTestAnnotations'] == 39 and audit['expectedOwnedTestAnnotationsByClass'] == OWNERS and
                audit['kotlinSources'] == expected_kotlin and audit['generatedTestBuildConfig'] == generated,
                'Actual combined39 source audit differs')
        if name != 'graph':
            require(audit['atCompile'] is True and audit['kotlinJavaSources'] == audit['javacSources'] == expected_java,
                    'Actual TEST compiler source/BuildConfig wiring differs')
    args = audits['kotlin']['arguments']
    require(audits['argumentsAfter'] == args and args['allContributorCli'] and
            args['argumentTypes'] == ['Primitive', 'PluginClasspath', 'DependencyClasspath', 'Sources'],
            'Reconstructed argument entry/after evidence differs')
    normal_paths = sorted(row['path'] for row in target['normalFriends'])
    ui_path = ui['classpathRoot']['path']
    union = sorted(normal_paths + [ui_path])
    require(normal_paths and len(union) == len(set(union)) and args['ordinaryFriendFiles'] == normal_paths and
            args['ordinaryFriendProvider'] == normal_paths and args['expectedFriends'] == union and
            args['friendCollection'] == args['resolvedFriendProvider'] == union and
            sorted(str(Path(path).resolve(strict=True)) for path in args['literalFriends']) == union and
            sorted(str(Path(path).resolve(strict=True)) for path in args['parsedFriends']) == union,
            'Normal APP friend union actual UI root differs')
    require(args['uiCarriers'] == [dict(root=ui_path, button=ui['buttonClass'], module=ui['moduleMetadata'])] and
            args['uiProducerOutputs'] == ui['producerOutputs'], 'Actual UI class/module carrier evidence differs')
    verify_artifact(target['compileJar'])
    outputs = receipt(actual['outputByteProof'])
    output_names = {'actualUiCompileJar', 'actualUiModuleMetadata', 'actualAppCompileJar', 'actualUiOwnR',
                    'actualAppOwnR', 'actualAppRuntimeR', 'uiDestination', 'appDestination'}
    require(output_names <= outputs.keys() and all(outputs[key] is not None for key in output_names),
            'Actual eight-field output byte proof missing')
    if recovered:
        require(outputs == primary['outputs'], 'Recovered Root byte proof differs')
    else:
        qualified_outputs = receipt(primary['qualifiedOutputProof'])
        require(qualified_outputs['receipt'] == actual['outputByteProof'] and
                {key: value for key, value in qualified_outputs.items() if key != 'receipt'} == outputs and
                all(primary[key] == outputs[key] for key in ('actualUiCompileJar', 'actualUiModuleMetadata', 'actualAppCompileJar')),
                'Primary output byte proof is not the closed producer output')
    for name in output_names - {'uiDestination', 'appDestination'}:
        verify_artifact(outputs[name])
    require(outputs['actualAppCompileJar'] == shape(target['compileJar']) and
            ui_path == (outputs['actualUiCompileJar']['path'] if ui['classpathRoot']['kind'] == 'jar' else outputs['uiDestination']),
            'Actual APP/UI library roots differ')
    app_inputs = receipt(actual['appCompilerInputs'])
    receipt(actual['appCompilerOutputs'])
    ui_inputs = receipt(actual['uiCompilerInputs'])
    ui_outputs = receipt(actual['uiCompilerOutputs'])
    qualified_source = receipt(ui['sourceEvidence'])
    require(shape(ui['sourceEvidence']) == config['sourceOnlyUiEvidence'][1] and
            qualified_source['state'] == 'VERIFIED_BUILD_INPUTS' and
            qualified_source['publishedCommit'] == 'cbafb22be7ea37ac2d81f6ab1d181abdd85a8b51' and
            qualified_source['sourceProjectionTree'] == '072c2d17dedabdf44f87952604f58e0bd1265538',
            'Actual UI source evidence is not the qualified R7 projection')
    qualification = receipt(config['sourceOnlyUiEvidence'][0])
    require(qualification['sourceReceipt'] == shape(ui['sourceEvidence']) and
            qualification['sourceDirectory'] == qualified_source['sourceDirectory'] and
            qualification['sourceProjectionTree'] == qualified_source['sourceProjectionTree'], 'R7 source qualification differs')
    bound_ui_outputs = receipt(ui['producerOutputs'])
    if recovered:
        require(ui['producerOutputs'] == actual['primaryProvenance'], 'Recovered producer descriptor differs')
        bound_ui_outputs = dict(destination=primary['uiOutputs'])
    require(bound_ui_outputs['destination'] == ui_outputs, 'Bound UI destination wrapper differs from actual primary output inventory')
    ui_rows = ui_inputs['kotlinSources'] + ui_inputs['javaSources']
    require(len(ui_inputs['kotlinSources']) == 420 and not ui_inputs['javaSources'] and
            ui_outputs['physicalPath'] == ui_inputs['destination'] == outputs['uiDestination'], 'Actual UI420 input/output roots differ')
    source_root = Path(qualified_source['sourceDirectory'])
    require(ui_rows and all(Path(row['physicalPath']).is_relative_to(source_root) for row in ui_rows),
            'UI compiled sources are outside the qualified R7 projection')
    qualified_inventory = receipt(qualification['fullHashReadback'])['files']
    for row in ui_rows:
        path = row['physicalPath']
        original = qualified_inventory[Path(path).relative_to(source_root).as_posix()]
        require(all(row[key] == original[key] for key in ('bytes', 'sha256')), 'Compiled UI source differs from qualified projection')
        read(path, dict(row, path=path))
    module_row = ui['moduleMetadata']
    for carrier in (ui['buttonClass'], module_row):
        produced = [row for row in ui_outputs['files'] if row['relativePath'] == carrier['relativePath']]
        require(len(produced) == 1 and all(produced[0][key] == carrier[key] for key in ('bytes', 'sha256')),
                'UI carrier differs from the actual compiler output')
    produced_modules = [row for row in ui_outputs['files'] if row['relativePath'] == module_row['relativePath']]
    require(len(produced_modules) == 1 and all(produced_modules[0][key] == module_row[key] for key in ('bytes', 'sha256')) and
            all(outputs['actualUiModuleMetadata'][key] == module_row[key] for key in ('bytes', 'sha256')),
            'Actual module file/producer/classpath evidence differs')
    with zipfile.ZipFile(outputs['actualUiCompileJar']['path']) as archive:
        for entry_row in (ui['buttonClass'], ui['moduleMetadata']):
            content = archive.read(entry_row['relativePath'])
            require(len(content) == entry_row['bytes'] and hashlib.sha256(content).hexdigest() == entry_row['sha256'],
                    'Actual UI classpath class/module differs from compiler output')
    for inputs, own_r in [(app_inputs, outputs['actualAppOwnR']), (ui_inputs, outputs['actualUiOwnR'])]:
        dependencies = inputs['orderedExistingCompilerDependencies']
        paths = [row['physicalPath'] for row in dependencies]
        require(sum(Path(path).resolve(strict=True) == Path(own_r['path']) for path in paths) == 1,
                'Actual compiler inputs do not name the qualified own R jar')

    # Reuse the maintained loader and inspectors. Only namespace selection is configured here.
    adapter = load_recipe('focusedAdapter')
    unsigned = load_recipe('unsignedVerifier')
    dex_row = config['recipes']['dex']
    dex_module = types.ModuleType('dex_checks')
    dex_module.__file__ = dex_row['path']
    previous_dex = sys.modules.get('dex_checks')
    sys.modules['dex_checks'] = dex_module
    exec(compile(read(dex_row['path'], dex_row), dex_row['path'], 'exec'), dex_module.__dict__)
    unsigned['HELPERS']['retained_junit'] = (Path(config['recipes']['junit']['path']), config['recipes']['junit']['sha256'])
    junit, _ = adapter['load_junit_inventory'](unsigned, dex_module, evidence)
    native = load_recipe('nativeArchive')
    elf = load_recipe('elf')
    roles = {role: shape(row) for role, row in actual['unsignedRoles'].items()}
    require(set(roles) == {'target', 'tests'} and roles['target']['sha256'] != roles['tests']['sha256'], 'Two actual unsigned roles required')
    for row in roles.values():
        verify_artifact(row)
        native['check_unsigned'](row['path'])
    app_data = dex_module.inspect_apk(roles['target']['path'], [], [])
    test_data = dex_module.inspect_apk(roles['tests']['path'], sorted(OWNERS), selectors)
    inventories = {}
    try:
        for label, prefix, expected in [('app', 'Lapp/smallthingz/alldoc/', 36), ('ui', 'Lsmallthingz/', 3)]:
            required = {s for s in selectors if s.startswith('app.smallthingz.alldoc.')} if label == 'app' else {
                s for s in selectors if s.startswith('smallthingz.')}
            junit.__globals__['APP_PREFIX'] = prefix
            result = junit(roles['tests']['path'], required)
            require(result['status'] == 'PASS' and result['runtimeAnnotationCounts'].get('Test') == expected and
                    result['requiredSelectorCount'] == expected and set(result['annotatedTests']) == required and
                    not any(result[key] for key in ('methodFailures', 'classFailures', 'missingRequiredTests')),
                    'Actual namespace JUnit signatures/constructors/inventory differ: ' + label)
            inventories[label] = result
    finally:
        junit.__globals__['APP_PREFIX'] = unsigned['NAMESPACE']
        if previous_dex is None:
            sys.modules.pop('dex_checks', None)
        else:
            sys.modules['dex_checks'] = previous_dex
    require(set(inventories['app']['annotatedTests']) | set(inventories['ui']['annotatedTests']) == set(selectors) and
            set(test_data['selectors']) == set(selectors), 'Exact39 public no-argument void union differs')
    app_types = sorted(app_data['defined_classes'])
    test_types = sorted(test_data['defined_classes'])
    production = dict(destination=primary['uiOutputs']) if recovered else receipt(ui['producerOutputs'])
    ui_types = sorted({row['relativePath'][:-6].replace('/', '.') for row in production['destination']['files']
                       if row['relativePath'].endswith('.class')})
    require(ui_types and not set(ui_types) & set(test_types), 'TEST shadows actual UI production definitions')
    shared_evidence = receipt(config['sharedCarrierEvidence'])
    diagnostic = receipt(shared_evidence['diagnostic'])
    carrier_context = receipt(shared_evidence['carrierComparison'])['carrierPairs'][0]
    owned_r_roots = [dict(role=key, **normalized_root(dict(outputs[key], kind='jar')))
                     for key in ('actualAppOwnR', 'actualAppRuntimeR')]
    carrier_record = dict(kind='EXACT_COMMON_GENERATED_CARRIER_RECORD_V1', evidence=config['sharedCarrierEvidence'], unsignedRoles=roles,
        sharedTypes=[row['binaryName'] for row in diagnostic['overlap']], ownedRRoots=owned_r_roots,
        classDefinitions={role: {name: row for name, row in data['defined_classes'].items()
                                if row['dex'] == carrier_context[side + 'Member']}
                          for role, side, data in [('target','app',app_data),('tests','test',test_data)]},
        carriers={role: next(row for row in data['dex_files'] if row['name'] == carrier_context[side + 'Member'])
                  for role, side, data in [('target','app',app_data),('tests','test',test_data)]})
    shared_types = load_recipe('sharedCarrier')['qualify_common_carrier'](shared_evidence, carrier_record,
        app_types, test_types, {'target': app_data['dex_files'], 'tests': test_data['dex_files']}, OWNERS,
        lambda row: read(row['path'], row), require)
    require(not ((set(app_types) & set(test_types)) - shared_types) and not set(OWNERS) & set(app_types),
            'TEST shadows nonqualified APP production or APP contains selected test owners')
    shared_path = Path(actual['outputDirectory']) / 'SHARED-GENERATED-CARRIER.json'
    with shared_path.open('x', encoding='utf-8') as stream:
        json.dump(carrier_record, stream, indent=2)
        stream.write('\n')
    evidence[str(shared_path)] = artifact_pin(shared_path)
    require(actual['agpProductionExclusionProof'] == actual['appCompilerInputs'], 'APP exclusion must use the joined ordinary compiler audit')
    exclusion = receipt(actual['agpProductionExclusionProof'])
    source_rows = exclusion.get('kotlinSources', exclusion.get('sources', [])) + exclusion.get('javaSources', [])
    source_paths = [row['path'] if isinstance(row, dict) else row for row in source_rows]
    require(source_paths and not any('/src/androidTest/' in path or '/test-support/' in path for path in source_paths) and
            not set(source_paths) & {row['path'] for row in source['kotlinSources'] + source['javaSources']},
            'Normal AGP APP production source exclusion differs')

    output = Path(actual['outputDirectory'])
    sdk_commands = []
    sdk_diagnostics = report['sdkDiagnostics'] = []
    aapt = actual['aapt']
    verify_artifact(aapt)
    env = dict(os.environ, JAVA_HOME=actual['javaHome'])
    facts, qualified = {}, {}
    for role, package in [('target', APP), ('tests', TESTS)]:
        values = {}
        for mode, suffix in [('badging', '-badging.txt'), ('xmltree', '-manifest.xml')]:
            command = [aapt['path'], 'dump', mode, roles[role]['path']]
            if mode == 'xmltree':
                command.append('AndroidManifest.xml')
            result = subprocess.run(command, env=env, capture_output=True, check=False)
            raw_pins = {}
            for label, data in [('stdout', result.stdout), ('stderr', result.stderr)]:
                raw_path = output / (role + '-' + mode + '.' + label)
                with raw_path.open('xb') as stream:
                    stream.write(data)
                raw_pins[label] = artifact_pin(raw_path)
            sdk_diagnostics.append(dict(argv=command, exitCode=result.returncode, **raw_pins))
            require(result.returncode == 0 and result.stdout and not result.stderr, 'SDK read incomplete: ' + role + '/' + mode)
            text = result.stdout.decode('utf-8', 'strict')
            path = output / (role + suffix)
            with path.open('xb') as stream:
                stream.write(result.stdout)
            saved = artifact_pin(path)
            evidence[str(path)] = saved
            sdk_commands.append(dict(argv=command, exitCode=0))
            values[mode] = text
            if mode == 'xmltree':
                qualified[package] = dict(text=text, pin=saved, artifact=roles[role], tool=aapt, command=command, exitCode=0)
        require('A: package="' + package + '"' in values['xmltree'] and "package: name='" + package + "'" in values['badging'] and "sdkVersion:'28'" in values['badging'] and
                "targetSdkVersion:'37'" in values['badging'], 'Actual package/SDK differs: ' + role)
        data = app_data if role == 'target' else test_data
        facts[role] = dict(packageId=package, minSdkVersion=28, targetSdkVersion=37,
                           badging=values['badging'], manifestXml=values['xmltree'], definedTypes=sorted(data['defined_classes']),
                           dexInventory=dict(count=len(data['dex_files']), files=[{k: row[k] for k in ('name', 'bytes', 'sha256')} for row in data['dex_files']]))
    registrations = []
    for block in re.findall(r'(?ms)^    E: instrumentation .*?(?=^    E: |\Z)', facts['tests']['manifestXml']):
        name = re.findall(r'android:name\(0x01010003\)="([^"]+)"', block)
        target_package = re.findall(r'android:targetPackage\(0x01010021\)="([^"]+)"', block)
        require(len(name) == len(target_package) == 1, 'Instrumentation attributes differ')
        registrations.append([name[0], target_package[0]])
    require(registrations == REGISTRATIONS and not re.search(r'^    E: instrumentation ', facts['target']['manifestXml'], re.M), 'APP/TEST instrumentation differs')
    with zipfile.ZipFile(roles['tests']['path']) as archive:
        require(not any(not row.is_dir() and (row.filename.startswith('lib/') or row.filename.endswith('.so')) for row in archive.infolist()), 'TEST native payload present')
        service = archive.read('META-INF/services/androidx.test.internal.platform.app.ActivityInvoker').decode('utf-8', 'strict')
        require(service == read(source['serviceRegistration']['path'], source['serviceRegistration']).decode('utf-8'), 'ActivityInvoker service differs')
    facts['tests'].update(instrumentation=registrations, activityInvokerService=service)
    native_rows = actual['native4']
    native_executable_roles = {
        'lib/arm64-v8a/liballdoc.so': False,
        'lib/arm64-v8a/liballpdf.so': True,
        'lib/arm64-v8a/liballrender.so': True,
        'lib/arm64-v8a/liballrun.so': True,
    }
    expected_native = set(native_executable_roles)
    require(set(native_rows) == expected_native, 'Exact native4 input set required')
    native['verify_native'](roles['target']['path'], native_rows)
    native_report = []
    with zipfile.ZipFile(roles['target']['path']) as archive:
        for name in sorted(native_rows):
            data = archive.read(name)
            elf['verify_elf'](types.SimpleNamespace(read_bytes=lambda data=data: data), 'arm64-v8a', executable=native_executable_roles[name])
            native_report.append(dict(name=name, bytes=len(data), sha256=hashlib.sha256(data).hexdigest(), elf16KiB=True))


    byte_proof = {key: outputs[key] for key in output_names - {'uiDestination', 'appDestination'}}
    byte_proof.update({key: normalized_root(dict(path=outputs[key], kind='directory',
                      files=[dict(relativePath=name, **row) for name, row in outputs[files_key].items()]))
                      for key, files_key in [('uiDestination', 'uiFiles'), ('appDestination', 'appFiles')]})
    module = ui['moduleMetadata']
    normalized_module = dict(name=module['relativePath'], bytes=module['bytes'], sha256=module['sha256'])
    button = ui['buttonClass']
    normalized_button = dict(name=button['relativePath'], bytes=button['bytes'], sha256=button['sha256'])
    ui_root = normalized_root(ui['classpathRoot'], [normalized_module, normalized_button])
    report.update(
        source=dict(publicationCommit=source['publication']['commit'], publicationTree=source['publication']['tree'],
                    publicationEvidence=source['publication']['evidence'], sourcePins=config['sourcePins'], selectorManifest=config['selectors'],
                    canonicalRows=source['requiredCanonicalPostimages'], privateButton=next(row for row in source['selectedSources'] if row['owner'].startswith('smallthingz.')),
                    hostSources=source['hostSources'], byteEqualRanges=source['byteEqualRanges'], fixtureProjectionProvenance=source['fixtureProjectionProvenance']),
        selection=dict(selectedTotal=39, appNamespace=36, uiComponent=3, ownerCounts=OWNERS, selectors=selectors,
                       ownerDefinitions={owner: test_data['defined_classes'][owner] for owner in OWNERS}, appJUnit=inventories['app'], uiJUnit=inventories['ui']),
        closure=dict(sourceFileCount=20, kotlinSourceCount=17, javaSourceCount=3, sourceBytes=325041,
                     generatedTestBuildConfig=generated, sourceAudits=actual['sourceAudits']),
        artifacts=dict(unsignedRoles=roles, signedRoles=None), app=facts['target'], tests=facts['tests'], qualifiedManifests=qualified,
        ui=dict(publicUiCommit='cbafb22be7ea37ac2d81f6ab1d181abdd85a8b51', projectionTree='072c2d17dedabdf44f87952604f58e0bd1265538',
                sourceEvidence=[ui['sourceEvidence']], compilerInputs=actual['uiCompilerInputs'], compilerOutputs=actual['uiCompilerOutputs'],
                classpathRoot=ui_root, moduleMetadata=normalized_module,
                normalAppFriends=[normalized_root(row) for row in target['normalFriends']], uiFriendRoot=ui_root,
                argumentEvidence=[actual['sourceAudits']['kotlin'], actual['sourceAudits']['argumentsAfter']], argumentEvidenceKind='RECONSTRUCTED_ALL_KGP_CONTRIBUTORS'),
        compiler=dict(appInputs=actual['appCompilerInputs'], appOutputs=actual['appCompilerOutputs'], appCompileJar=shape(target['compileJar']),
                      testArgumentEvidence=[actual['sourceAudits']['kotlin'], actual['sourceAudits']['argumentsAfter']], actualInvocationObserved=False, outputByteProof=byte_proof),
        sdk=dict(aapt=aapt, javaHome=actual['javaHome'], commands=sdk_commands, helperSources=config['recipes']),
        native=dict(appNative4=native_report, testsHaveNoNativePayload=True),
        productionExclusion=dict(appProductionTypeCount=len(app_types), appProductionTypes=app_types, uiProductionTypeCount=len(ui_types), uiProductionTypes=ui_types,
                                 testDefinedTypes=test_types, testShadowedProductionTypes=[], appContainsSelectedTestOwners=[], agpProductionExclusionProof=actual['agpProductionExclusionProof']),
        signing=dict(state='PENDING_ACTUAL_SIGNING', expectedCertificateSha256=CERT, verifiedCertificateSha256=None, signedRoles=None, fullZipPayloadCarry=None),
        qualification=dict(testsExecuted=False, installedStateClaimed=False, runtime='PENDING', compatibility='PENDING', api28PhysicalResults=None), errors=[])
    report['source']['privateButton'] = shape(report['source']['privateButton'])
    for row in roles.values():
        verify_artifact(row)
    verify_artifact(aapt)
    for path, row in list(evidence.items()):
        read(path, row)
    # Raw command records include zero-byte stderr pins and belong only to failure diagnostics.
    del report['sdkDiagnostics']


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config-sha256', required=True)
    args = parser.parse_args()
    config_path = HERE / 'CONFIG.json'
    raw = config_path.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == args.config_sha256, 'Exact reviewed CONFIG pin required')
    config = json.loads(raw)
    require(isinstance(config.get('actual'), dict), 'UNBOUND: actual APP/TEST/compiler/SDK data are absent')
    require(config['actualSignedRoles'] is None and config['actualSignedPayloadCarry'] is None, 'Unsigned inspection does not verify signed carry')
    directory = Path(config['actual']['outputDirectory'])
    require(directory.is_dir() and directory.resolve(strict=True) == directory, 'Existing physical output directory required')
    os.umask(0o077)
    with LOCK.open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        with (directory / 'UNSIGNED-METADATA.json').open('x', encoding='utf-8') as output:
            report = dict(schemaVersion=1, status='FAIL_R7_COMBINED39_METADATA', scope='R7_COMBINED39_SDK_METADATA')
            try:
                inspect(config, report)
                report['status'] = 'PASS_UNSIGNED_R7_COMBINED39_METADATA'
            except (Exception, KeyboardInterrupt) as error:
                report['errors'] = [f'{type(error).__name__}: {error}']
            json.dump(report, output, indent=2)
            output.write('\n')
    print(json.dumps(dict(status=report['status'], metadata=str(directory / 'UNSIGNED-METADATA.json'))))
    return 0 if report['status'] == 'PASS_UNSIGNED_R7_COMBINED39_METADATA' else 1


if __name__ == '__main__':
    raise SystemExit(main())
