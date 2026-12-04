"""Inspect future unsigned matching69 APP/TEST with maintained SDK/DEX recipes; source only until bound."""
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
OWNERS = {'app.smallthingz.alldoc.ui.NativeWorksheetCopyUiTest': 1, 'app.smallthingz.alldoc.ui.OrdinaryMainActivityFullscreenTest': 1, 'app.smallthingz.alldoc.ui.MarkdownHistoryTextFieldTest': 29, 'app.smallthingz.alldoc.ui.NativeSelectionEdgeAnchorTest': 4, 'smallthingz.ui.components.NativeMaterialButtonContrastIntegrationTest': 3, 'app.smallthingz.alldoc.ui.MarkdownReturnEditsRecoveryTest': 2, 'app.smallthingz.alldoc.ui.PdfCrossPageScanPinchTest': 1, 'app.smallthingz.alldoc.editing.MarkdownPublicationFailureRecoveryTest': 3, 'app.smallthingz.alldoc.ui.NativeTableProjectionTest': 7, 'app.smallthingz.alldoc.ui.NativeMarkdownTablePanLifecycleTest': 2, 'app.smallthingz.alldoc.ui.NativeTextSelectionTest': 3, 'smallthingz.ui.alldoc.AllDocSelectionHandlePainterTest': 2, 'app.smallthingz.alldoc.ui.PhysicalWorksheetGestureTest': 1, 'app.smallthingz.alldoc.pdf.PdfSelectionDirectionTest': 5, 'app.smallthingz.alldoc.pdf.PdfDocumentTest': 2, 'app.smallthingz.alldoc.ui.FixtureTaskTeardownTest': 1, 'app.smallthingz.alldoc.ui.MountedReaderRetryTest': 1, 'app.smallthingz.alldoc.ui.NativeReaderTextViewTest': 1}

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
        require(path.is_file() and path.resolve(strict=True) == path, 'Physical receipt/source required: ' + str(path))
        with path.open('rb') as stream:
            before = os.fstat(stream.fileno())
            raw = stream.read(8388609)
            after = os.fstat(stream.fileno())
        named = path.stat()
        require(len(raw) <= 8388608 and all(getattr(before,k) == getattr(after,k) == getattr(named,k) for k in
            ('st_dev','st_ino','st_size','st_mtime_ns','st_ctime_ns')), 'Receipt/source changed or exceeds8MiB')
        row = dict(path=str(path),bytes=len(raw),sha256=hashlib.sha256(raw).hexdigest())
        require(expected is None or row == shape(expected), 'Receipt/source pin differs: ' + str(path))
        evidence[str(path)] = row
        return raw

    def read_row(row):
        return read(row['path'],row)

    def receipt(row):
        return json.loads(read_row(row))

    def verify_artifact(row):
        require(artifact_pin(Path(row['path'])) == shape(row), 'Artifact pin differs: ' + str(row['path']))

    def load_recipe(name):
        row = config['recipes'][name]
        namespace = dict(__name__='matching69_retained_'+name,__file__=row['path'])
        exec(compile(read_row(row),row['path'],'exec'),namespace)
        return namespace

    require(Path(config['inspectorSource']['path']) == Path(__file__).resolve(), 'Inspector source identity differs')
    read_row(config['inspectorSource'])
    source = receipt(config['sourcePins'])
    manifest = receipt(config['selectors'])
    declared = receipt(config['sourceDeclarations'])
    read_row(config['sourceCouncil']); receipt(config['schema']); receipt(config['providerSemantics'])
    selectors = manifest['selectors']
    require(selectors == source['selectors'] == declared['selected'] and len(set(selectors)) == 69
            and manifest['sourcePins'] == declared['sourcePins'] == config['sourcePins']
            and manifest['ownerCounts'] == OWNERS and {owner:len(methods) for owner,methods in declared['byOwner'].items()}
                == source['expectedOwnedTestAnnotationsByClass']
            and declared['sourceDeclarations'] == source['expectedOwnedTestAnnotations'] == 139,
            'Exact source69 selection/full139 declaration inventory differs')
    binding = receipt(config['classData'])
    require(binding['sourcePins'] == config['sourcePins'], 'Foreign matching class source')
    view = load_recipe('matching69')['qualify'](binding,receipt,read_row,verify_artifact,load_recipe,require)
    result69, context, app = view['result'],view['context'],view['app']
    bindings = view['observed']
    execution,target,ui = (bindings[key] for key in ('execution','targetApp','ui420'))
    outputs = view['outputs']
    output_names = {'actualUiCompileJar','actualUiModuleMetadata','actualAppCompileJar','actualUiOwnR',
                    'actualAppOwnR','actualAppRuntimeR','uiDestination','appDestination'}
    app_inputs,ui_inputs,ui_outputs = (receipt(view[key]) for key in ('appInputs','uiInputs','uiOutputs'))
    app_outputs = receipt(view['appOutputs'])
    # Base source association is historical-to-compiled/staged mapping, never an old live e82 requirement.
    base = receipt(config['baseSourcePins'])
    associated = load_recipe('canonicalAssociation')['resolve_history_canonical'](
        receipt(config['baseCanonicalAssociation']),config['baseSourcePins'],base,read_row,require)
    overlay = receipt(app['sourceOverlay'])
    candidates = source['kotlinSources'] + overlay['selectedSources']
    canonical_rows = []
    for old in base['requiredCanonicalPostimages']:
        required = associated['current'] if old == associated['historical'] else old
        rows = [row for row in candidates if Path(row['path']).name == Path(required['path']).name
                and all(row[k] == required[k] for k in ('bytes','sha256'))]
        require(len(rows) == 1, 'Base canonical/scoped compiled source association is not unique')
        canonical_rows.append(shape(rows[0])); read_row(rows[0])
    for row in config['hostSources'].values():
        read_row(row)
    require(shape(next(row for row in source['kotlinSources'] if Path(row['path']).name == 'NativeMaterialButtonContrastIntegrationTest.kt'))
            == shape(next(row for row in base['selectedSources'] if row['owner'].startswith('smallthingz.'))),
            'Inherited private button projection differs')
    # Current ordinary packaging RESULT is authoritative. There is no legacy COMPLETE/FROZEN pair.
    packaged = receipt(actual['packagingResult'])
    terminal = receipt(actual['packagingTerminal']); released = receipt(actual['packagingRelease']); guards = receipt(actual['packagingGuards'])
    require(packaged['status'] == 'MATCHING_APP_TEST_UNSIGNED_APKS_ASSEMBLED_NOT_SIGNED_NOT_SDK_NOT_RUNTIME'
            and packaged['exitCode'] == packaged['gradleExitCode'] == terminal['exitCode'] == 0
            and packaged['terminal'] == actual['packagingTerminal'] and packaged['guardsAfter'] == actual['packagingGuards']
            and packaged['classData'] == binding and packaged['sourcePins'] == config['sourcePins']
            and packaged['classBytesPreserved'] is True and guards['matches'] is True
            and released['released'] is True and released['classBytesPreserved'] is True
            and released['result'] == actual['packagingResult'] and released['terminal'] == actual['packagingTerminal']
            and packaged['app'] == actual['unsignedRoles']['target'] and packaged['test'] == actual['unsignedRoles']['tests'],
            'Current coherent ordinary unsigned pair/class/terminal/guard/release joins differ')
    for key in ('context','contextAfter','appContext','appContextAfter'):
        observed_context = receipt(packaged[key])
        require(observed_context['matchesSuccessfulCompilerContext'] is True and observed_context['compilerInvocation'] is False,
                'Packaging configured compiler context differs')
    for key,package,variant,role in [('appMetadata',APP,'debug','target'),('testMetadata',TESTS,'debugAndroidTest','tests')]:
        require(packaged[key] == actual[key], 'Current AGP metadata pin differs')
        metadata = receipt(packaged[key])
        require(metadata['applicationId'] == package and metadata['variantName'] == variant
                and len(metadata['elements']) == 1 and metadata['elements'][0]['filters'] == [],
                'Current AGP role must be single/unfiltered')
        filename = metadata['elements'][0]['outputFile']
        require(filename and Path(filename).name == filename, 'Unsafe AGP output file')
        output_apk = artifact_pin(Path(packaged[key]['path']).parent/filename)
        require(all(output_apk[k] == actual['unsignedRoles'][role][k] for k in ('bytes','sha256')), 'Adjacent AGP APK differs from role')
    audits = view['audits']
    source_audits = {key:result69['sourceAudits'][key] for key in ('graph','kotlin','java','argumentsAfter')}
    generated = execution['generatedTestBuildConfig']; read_row(generated)
    require(generated['bytes'] > 0, 'Normal generated TEST BuildConfig required')
    expected_java = sorted([row['path'] for row in source['javaSources']] + [generated['path']])
    for key in ('kotlin','java'):
        require(audits[key]['atCompile'] is True and audits[key]['kotlinJavaSources'] == audits[key]['javacSources'] == expected_java,
                'Actual normal TEST Kotlin/Java configuration differs')
    args = audits['kotlin']['arguments']
    require(audits['argumentsAfter'] == args and args['allContributorCli']
            and args['argumentTypes'] == ['Primitive','PluginClasspath','DependencyClasspath','Sources'], 'Actual full KGP contributor ENTRY/AFTER differs')
    normal_paths = sorted(row['path'] for row in target['normalFriends']); ui_path = ui['classpathRoot']['path']
    union = sorted(normal_paths + [ui_path])
    require(normal_paths and len(union) == len(set(union)) and args['ordinaryFriendFiles'] == args['ordinaryFriendProvider'] == normal_paths
            and args['expectedFriends'] == args['friendCollection'] == args['resolvedFriendProvider'] == union
            and sorted(str(Path(path).resolve(strict=True)) for path in args['literalFriends']) == union
            and sorted(str(Path(path).resolve(strict=True)) for path in args['parsedFriends']) == union,
            'Actual after-deps default APP friends plus UI union differs')
    spelling = args['uiFriendSpelling']; raw_ui = spelling['selectedLibraryPath']
    require(spelling['physicalRoot'] == ui_path and spelling['classpathOccurrences'] == spelling['literalFriendOccurrences'] == spelling['parsedFriendOccurrences'] == 1
            and args['parsedCompilerClasspath'].count(raw_ui) == args['literalFriends'].count(raw_ui) == args['parsedFriends'].count(raw_ui) == 1
            and args['uiCarriers'] == [dict(root=ui_path,button=ui['buttonClass'],module=ui['moduleMetadata'])]
            and args['uiProducerOutputs'] == ui['producerOutputs'], 'Exact raw UI library/friend spelling or class/module carrier differs')
    for inputs,own_r in [(app_inputs,outputs['actualAppOwnR']),(ui_inputs,outputs['actualUiOwnR'])]:
        require(sum(Path(row['physicalPath']).resolve(strict=True) == Path(own_r['path'])
                    for row in inputs['orderedExistingCompilerDependencies']) == 1, 'Qualified ownR must be a compile input exactly once')
    require(ui_outputs['physicalPath'] == ui_inputs['destination'] == outputs['uiDestination'] and len(ui_inputs['kotlinSources']) == 420,
            'Independent UI420 source/output directory differs')
    for row in ui_inputs['kotlinSources'] + ui_inputs['javaSources']:
        read(row['physicalPath'],dict(row,path=row['physicalPath']))
    for carrier in (ui['buttonClass'],ui['moduleMetadata']):
        rows = [row for row in ui_outputs['files'] if row['relativePath'] == carrier['relativePath']]
        require(len(rows) == 1 and all(rows[0][k] == carrier[k] for k in ('bytes','sha256')), 'Actual UI class/module output differs')
    require(all(outputs['actualUiModuleMetadata'][k] == ui['moduleMetadata'][k] for k in ('bytes','sha256')), 'Standalone UI module differs')
    with zipfile.ZipFile(outputs['actualUiCompileJar']['path']) as archive:
        for row in (ui['buttonClass'],ui['moduleMetadata']):
            raw = archive.read(row['relativePath'])
            require(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256'], 'UI JAR carrier differs')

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
        for label, prefix, expected in [('app', 'Lapp/smallthingz/alldoc/', 64), ('ui', 'Lsmallthingz/', 5)]:
            required = {s for s in selectors if s.startswith('app.smallthingz.alldoc.')} if label == 'app' else {
                s for s in selectors if s.startswith('smallthingz.')}
            full_required = {owner+'#'+method for owner,methods in declared['byOwner'].items() for method in methods if ('L'+owner.replace('.','/')+'/').startswith(prefix)}
            junit.__globals__['APP_PREFIX'] = prefix
            result = junit(roles['tests']['path'], required)
            require(result['status'] == 'PASS' and result['runtimeAnnotationCounts'].get('Test') == len(full_required) and
                    result['requiredSelectorCount'] == expected and set(result['annotatedTests']) == full_required and required <= set(result['annotatedTests']) and
                    not any(result[key] for key in ('methodFailures', 'classFailures', 'missingRequiredTests')),
                    'Actual namespace JUnit signatures/constructors/inventory differ: ' + label)
            inventories[label] = result
    finally:
        junit.__globals__['APP_PREFIX'] = unsigned['NAMESPACE']
        if previous_dex is None:
            sys.modules.pop('dex_checks', None)
        else:
            sys.modules['dex_checks'] = previous_dex
    require(set(selectors) <= (set(inventories['app']['annotatedTests']) | set(inventories['ui']['annotatedTests'])) and
            set(test_data['selectors']) == set(selectors), 'Exact69 selected subset/public no-argument void union differs')
    app_types = sorted(app_data['defined_classes'])
    test_types = sorted(test_data['defined_classes'])
    production = dict(destination=ui_outputs)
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
        read_row, require)
    require(not ((set(app_types) & set(test_types)) - shared_types) and not set(OWNERS) & set(app_types),
            'TEST shadows nonqualified APP production or APP contains selected test owners')
    shared_path = Path(actual['outputDirectory']) / 'SHARED-GENERATED-CARRIER.json'
    with shared_path.open('x', encoding='utf-8') as stream:
        json.dump(carrier_record, stream, indent=2)
        stream.write('\n')
    evidence[str(shared_path)] = artifact_pin(shared_path)
    require(view['appInputs'] == app['compilerEvidence']['kotlinInputs'], 'APP exclusion must use the joined ordinary compiler audit')
    exclusion = app_inputs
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
        source=dict(publicationCommit=None, publicationTree=None,
                    publicationEvidence='MIXED_PINNED_SOURCE_CLOSURE_NOT_SINGLE_GIT_SNAPSHOT', sourcePins=config['sourcePins'], selectorManifest=config['selectors'],
                    canonicalRows=canonical_rows, privateButton=next(row for row in source['kotlinSources'] if Path(row['path']).name == 'NativeMaterialButtonContrastIntegrationTest.kt'),
                    hostSources=config['hostSources'], byteEqualRanges=base['byteEqualRanges'], fixtureProjectionProvenance=base['fixtureProjectionProvenance'],
                    appSourceOverlay=app['sourceOverlay'],matchingClassContext=binding['matchingClassContext'],matchingClassResult=binding['compileResult'],
                    matchingClassTerminal=binding['compileTerminal'],matchingClassGuards=binding['compileGuards'],matchingClassRelease=binding['compileRelease'],supportProjections=config['sourcePins']),
        selection=dict(selectedTotal=69, appNamespace=64, uiComponent=5, ownerCounts=OWNERS, selectors=selectors,
                       ownerDefinitions={owner: test_data['defined_classes'][owner] for owner in OWNERS}, appJUnit=inventories['app'], uiJUnit=inventories['ui']),
        closure=dict(sourceFileCount=42, kotlinSourceCount=39, javaSourceCount=3, sourceBytes=1018308, sourceTestDeclarations=139,
                     generatedTestBuildConfig=generated, sourceAudits=source_audits),
        artifacts=dict(unsignedRoles=roles, signedRoles=None), app=facts['target'], tests=facts['tests'], qualifiedManifests=qualified,
        ui=dict(publicUiCommit='0c89035943edd2177c7bbef1669957468fec11bc', projectionTree='0fe35364d787cd7c2fff03fed11d73f0821031b7',
                sourceEvidence=[ui['sourceEvidence']], compilerInputs=view['uiInputs'], compilerOutputs=view['uiOutputs'],
                classpathRoot=ui_root, moduleMetadata=normalized_module,
                normalAppFriends=[normalized_root(row) for row in target['normalFriends']], uiFriendRoot=ui_root,
                argumentEvidence=[source_audits['kotlin'], source_audits['argumentsAfter']], argumentEvidenceKind='RECONSTRUCTED_ALL_KGP_CONTRIBUTORS'),
        compiler=dict(appInputs=view['appInputs'], appOutputs=view['appOutputs'], appCompileJar=shape(target['compileJar']),
                      testArgumentEvidence=[source_audits['kotlin'], source_audits['argumentsAfter']], actualInvocationObserved=False, outputByteProof=byte_proof,matchingClassCommandPassed=True,originAppProducerWholeCommandPassed=False,
                      matchingClassContext=binding['matchingClassContext'],originAppProducerProof=result69['provisionalAppClassData'],partialAppDescriptor=result69['completedAppOrigin']),
        sdk=dict(aapt=aapt, javaHome=actual['javaHome'], commands=sdk_commands, helperSources=config['recipes']),
        native=dict(appNative4=native_report, testsHaveNoNativePayload=True),
        productionExclusion=dict(appProductionTypeCount=len(app_types), appProductionTypes=app_types, uiProductionTypeCount=len(ui_types), uiProductionTypes=ui_types,
                                 testDefinedTypes=test_types, testShadowedProductionTypes=[], appContainsSelectedTestOwners=[], agpProductionExclusionProof=view['appInputs']),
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
    require(isinstance(config.get('actual'), dict) and all(config['actual'].get(key) is not None for key in
        ('packagingResult','packagingTerminal','packagingRelease','packagingGuards','unsignedRoles','appMetadata','testMetadata','aapt','javaHome','native4','outputDirectory'))
        and config.get('sharedCarrierEvidence') is not None, 'UNBOUND: future current unsigned packaging/SDK/carrier data absent')
    require(config['actualSignedRoles'] is None and config['actualSignedPayloadCarry'] is None, 'Unsigned inspection does not verify signed carry')
    directory = Path(config['actual']['outputDirectory'])
    require(directory.is_dir() and directory.resolve(strict=True) == directory, 'Existing physical output directory required')
    os.umask(0o077)
    with LOCK.open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        with (directory / 'UNSIGNED-METADATA.json').open('x', encoding='utf-8') as output:
            report = dict(schemaVersion=1, status='FAIL_PDF_R4_MATCHING69_METADATA', scope='PDF_R4_MATCHING69_SDK_METADATA')
            try:
                inspect(config, report)
                report['status'] = 'PASS_UNSIGNED_PDF_R4_MATCHING69_METADATA'
            except (Exception, KeyboardInterrupt) as error:
                report['errors'] = [f'{type(error).__name__}: {error}']
            json.dump(report, output, indent=2)
            output.write('\n')
    print(json.dumps(dict(status=report['status'], metadata=str(directory / 'UNSIGNED-METADATA.json'))))
    return 0 if report['status'] == 'PASS_UNSIGNED_PDF_R4_MATCHING69_METADATA' else 1


if __name__ == '__main__':
    raise SystemExit(main())
