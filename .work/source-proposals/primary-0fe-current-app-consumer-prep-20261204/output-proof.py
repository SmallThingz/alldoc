"""Future post-compile class/JAR byte proof. No JVM, SDK tool, APK or DEX reader."""
import hashlib
import json
from pathlib import Path
import struct
import zipfile
from input_guard import emit, pin, read, require, verify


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


def recorded_output(phase, label):
    audit = read(pin(phase/(label+'-CURRENT-KOTLIN-OUTPUTS.json')))
    files = tree(audit['physicalPath'])
    require(files == {r['relativePath']: {k: r[k] for k in ('bytes', 'sha256')} for r in audit['files']},
            'Completed Kotlin output differs from task doLast: '+label)
    return Path(audit['physicalPath']), files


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


def constructors(path):
    data = Path(path).read_bytes()
    cursor = 0
    def take(n):
        nonlocal cursor
        require(n >= 0 and cursor+n <= len(data), 'Truncated class data')
        result = data[cursor:cursor+n]; cursor += n
        return result
    def u1(): return take(1)[0]
    def u2(): return struct.unpack('>H', take(2))[0]
    def u4(): return struct.unpack('>I', take(4))[0]
    require(u4() == 0xcafebabe, 'Class magic differs')
    minor, major, count = u2(), u2(), u2()
    pool = {}; index = 1
    while index < count:
        tag = u1()
        if tag == 1:
            pool[index] = take(u2()).decode('utf-8', errors='replace')
        elif tag in (3, 4): take(4)
        elif tag in (5, 6): take(8); index += 1
        elif tag in (7, 8, 16, 19, 20): take(2)
        elif tag in (9, 10, 11, 12, 17, 18): take(4)
        elif tag == 15: take(3)
        else: raise RuntimeError('Unknown class constant tag '+str(tag))
        index += 1
    take(6)
    take(2*u2())
    def attributes():
        for _ in range(u2()): u2(); take(u4())
    for _ in range(u2()): take(6); attributes()
    methods = []
    for _ in range(u2()):
        access, name, descriptor = u2(), u2(), u2()
        if pool.get(name) == '<init>': methods.append(dict(access=access, descriptor=pool[descriptor]))
        attributes()
    attributes()
    require(cursor == len(data), 'Trailing class data')
    prefix = '(Landroid/content/Context;Lsmallthingz/ui/controls/ControlPalette;Lsmallthingz/ui/components/NativeTextFieldStyle;'
    expected = [(prefix+')V', 0x0001), (prefix+'ILkotlin/jvm/internal/DefaultConstructorMarker;)V', 0x1001),
                (prefix+'Lkotlin/jvm/functions/Function3;)V', 0x0004)]
    for descriptor, access in expected:
        matches = [r for r in methods if r['descriptor'] == descriptor]
        require(len(matches) == 1 and matches[0]['access'] & 0x1007 == access,
                'NativeTextField public3/synthetic5/protected4 constructor ABI differs: '+descriptor)
    return dict(classFile=pin(path), major=major, minor=minor, constructors=methods,
                assertion='PUBLIC_3ARG_SYNTHETIC_5ARG_PROTECTED_4ARG_CLASS_DATA_NOT_RUNTIME')


def source_and_libraries(b, phase, label):
    audit = read(pin(phase/(label+'-CURRENT-KOTLIN-INPUTS.json')))
    before = read(pin(phase/(label+'-BEFORE-DEPENDENCIES.json')))
    require(before['moment'] == 'GRAPH_READY_BEFORE_DEPENDENCY_TASKS' and
            before['fullInputs'] == 'DEFERRED' and before['task'] == audit['task'] and before['stage'] == b['stage'] and
            audit['moment'] == 'AT_COMPILE_AFTER_DEPENDENCY_PRODUCERS' and
            audit['compilerExecutionStrategy'] == 'in-process', 'Current compiler audit missing')
    inventory = read(b['uiInventory'])['files'] if label == 'UI' else read(pin(Path(b['stage'])/'SCOPED-INPUTS.json'))['files']
    if label == 'UI':
        expected = {str(Path(b['uiSource'])/name): inventory[name] for name in b['uiProductionSources']}
    else:
        expected = {r['path']: r for r in inventory if r['relativePath'].startswith(('app/src/main/', 'app/src/debug/'))
                    and r['relativePath'].endswith('.kt')}
    actual = {r['physicalPath']: r for r in audit['kotlinSources']}
    require(len(actual) == len(audit['kotlinSources']) and set(actual) == set(expected), 'Compiler source membership differs: '+label)
    if label == 'UI': require(len(actual) == 420 and not audit['javaSources'], 'Fresh UI420 sources differ')
    for name,row in actual.items():
        require(all(row[k] == expected[name][k] for k in ('bytes', 'sha256')), 'Compiler source bytes differ: '+name)
        verify(dict(row, path=name))
    # Existing dependency artifacts are checked in their original order, not a set.
    # Fresh Java output directories may be populated by the later ordinary Java task;
    # the at-compile snapshot remains the honest input record for such directories.
    libraries = audit['orderedExistingCompilerDependencies']
    require(not any(Path(r['physicalPath']).is_relative_to(Path(root)) for r in audit['orderedTaskLibraries']
                    for root in b['forbiddenCompilerRoots']), 'Old APP/UI output leaked into compiler libraries')
    for row in libraries:
        if not row['directory']:
            verify(dict(row, path=row['physicalPath']))
    private = Path(b['uiOutput'] if label == 'UI' else b['appOutput'])
    own_r = [r for r in libraries if not r['directory'] and Path(r['physicalPath']).is_relative_to(private) and
             Path(r['physicalPath']).name == 'R.jar']
    require(len(own_r) == 1 and own_r[0]['bytes'] > 0, 'Exact fresh own R.jar missing: '+label)
    return audit, pin(own_r[0]['physicalPath'])


def union_classes(*maps):
    result = {}
    for rows in maps:
        for name,row in rows.items():
            if not name.endswith('.class'): continue
            require(name not in result, 'Duplicate generated/compiled class: '+name)
            result[name] = row
    return result


def qualify(b, phase):
    phase = Path(phase)
    ui, ui_r = source_and_libraries(b, phase, 'UI')
    app, app_r = source_and_libraries(b, phase, 'APP')
    ui_dir, ui_files = recorded_output(phase, 'UI')
    app_dir, app_files = recorded_output(phase, 'APP')
    require(ui_dir.is_relative_to(Path(b['uiOutput'])) and app_dir.is_relative_to(Path(b['appOutput'])),
            'Compiler outputs escaped private producer roots')
    java = read(pin(phase/'APP-CURRENT-JAVA-OUTPUTS.json'))
    java_files = tree(java['physicalPath'])
    require(Path(java['physicalPath']).is_relative_to(Path(b['appOutput'])) and java_files ==
            {r['relativePath']: {k:r[k] for k in ('bytes','sha256')} for r in java['files']}, 'APP Java output differs')
    java_inputs = read(pin(phase/'APP-CURRENT-JAVA-INPUTS.json'))
    require(java_inputs['sources'], 'Normal APP Java sources were not compiled')
    stage_files = read(pin(Path(b['stage'])/'SCOPED-INPUTS.json'))['files']
    expected_java = {r['path']:r for r in stage_files if r['relativePath'].startswith(('app/src/main/','app/src/debug/'))
                     and r['relativePath'].endswith('.java')}
    generated = str(Path(b['appOutput'])/'generated/source/buildConfig/debug/app/smallthingz/alldoc/BuildConfig.java')
    actual_java = {r['physicalPath']:r for r in java_inputs['sources']}
    require(len(actual_java) == len(java_inputs['sources']) and set(actual_java) == set(expected_java)|{generated},
            'Normal APP Java/BuildConfig source membership differs')
    for name,row in actual_java.items():
        verify(dict(row, path=name))
        if name in expected_java:
            require(all(row[k] == expected_java[name][k] for k in ('bytes','sha256')), 'APP Java source bytes differ')
    config = app['diagnosticBuildConfig']
    require(config['debug'] is True and config['readerTiming'] is True and config['variant'] == 'debug' and
            config['property'] == 'alldocReaderTiming' and config['propertyValue'] == 'true' and
            config['file']['physicalPath'] == generated and
            all(config['file'][k] == actual_java[generated][k] for k in ('bytes', 'sha256')),
            'Actual generated DEBUG/READER_TIMING compiler witness differs')
    require('app/smallthingz/alldoc/BuildConfig.class' in java_files, 'Normal Java BuildConfig output absent')
    for name, expected in b['requiredProductionWitnesses'].items():
        candidates = [r for r in app['kotlinSources'] if r['physicalPath'] == str(Path(b['stage'])/name)]
        require(len(candidates) == 1 and all(candidates[0][k] == expected[k] for k in ('bytes', 'sha256')),
                'Adopted production compiler bytes differ: '+name)
    # APP's ordinary classpath must consume THIS fresh UI compile artifact once.
    ui_jars = [r for r in app['orderedExistingCompilerDependencies'] if not r['directory'] and
               Path(r['physicalPath']).is_relative_to(Path(b['uiOutput'])) and
               Path(r['physicalPath']).name == 'classes.jar']
    require(len(ui_jars) == 1, 'APP did not consume exactly one fresh R7 UI compile JAR')
    ui_jar = pin(ui_jars[0]['physicalPath'])
    ui_entries = zip_entries(ui_jar['path'])
    require({k:v for k,v in ui_entries.items() if k.endswith('.class')} ==
            union_classes(ui_files, zip_entries(ui_r['path'])), 'UI compile JAR class byte union differs')
    app_jar = pin(Path(b['appOutput'])/'intermediates/compile_app_classes_jar/debug/bundleDebugClassesToCompileJar/classes.jar')
    require(app_jar['bytes'] > 0, 'APP compile JAR empty')
    # AGP 9.5 bundles processDebugResources' compile-and-runtime R artifact,
    # not Kotlin's smaller compile_r_class_jar input. Keep both exact proofs.
    runtime_r_path = Path(b['appOutput'])/'intermediates/compile_and_runtime_r_class_jar/debug/processDebugResources/R.jar'
    runtime_r = pin(runtime_r_path)
    require(runtime_r['bytes'] > 0, 'Fresh APP runtime R.jar empty')
    graph_pin = pin(phase/'TASK-GRAPH.json')
    graph = read(graph_pin)
    require(':app:processDebugResources' in [r['path'] for r in graph['tasks']] and
            ':app:bundleDebugClassesToCompileJar' in graph['requested'],
            'Normal APP runtime R producer/consumer graph missing')
    lines = (phase/'command.log').read_text(errors='replace').splitlines()
    producer_lines = [line for line in lines if line.split()[:3] == ['>', 'Task', ':app:processDebugResources']]
    require(producer_lines == ['> Task :app:processDebugResources'], 'Fresh normal runtime R producer did not execute')
    app_entries = zip_entries(app_jar['path'])
    require({k:v for k,v in app_entries.items() if k.endswith('.class')} ==
            union_classes(app_files, java_files, zip_entries(runtime_r['path'])), 'APP compile JAR class byte union differs')
    modules = [name for name in ui_files if name.startswith('META-INF/') and name.endswith('.kotlin_module')]
    require(modules == ['META-INF/native-ui.kotlin_module'] and ui_entries.get(modules[0]) == ui_files[modules[0]],
            'Fresh UI module metadata did not survive compile JAR')
    module = pin(ui_dir/modules[0])
    abi = constructors(ui_dir/'smallthingz/ui/components/NativeTextField.class')
    proof = dict(scope='SOURCE_COMPILED_NOT_RUNTIME_NOT_APK', sourceIdentity=b['sourceIdentity'],
        diagnosticBuildConfig=config, qaProfile=b['qaProfile'], actualUiCompileJar=ui_jar,
        actualUiModuleMetadata=module, actualAppCompileJar=app_jar, actualUiOwnR=ui_r, actualAppOwnR=app_r,
        actualAppRuntimeR=runtime_r, appRuntimeRProvenance=dict(producer=':app:processDebugResources',
            consumer=':app:bundleDebugClassesToCompileJar', graph=graph_pin, actualProducerTaskLines=producer_lines,
            artifactScope='EXACT_FRESH_PRIVATE_AGP95_COMPILE_AND_RUNTIME_R_ARTIFACT_CLASS_BYTE_UNION'),
        uiDestination=str(ui_dir), appDestination=str(app_dir), uiFiles=ui_files, appFiles=app_files,
        appJavaFiles=java_files, nativeTextFieldAbi=abi, native4=b['native4'],
        friendPlanning='Future TEST must UNION default APP friends with this actual UI classpath artifact/module; not yet executed',
        apk=None, test=None, runtime=None)
    proof['receipt'] = emit(phase, 'OUTPUT-BYTE-PROOF.json', proof)
    return proof
