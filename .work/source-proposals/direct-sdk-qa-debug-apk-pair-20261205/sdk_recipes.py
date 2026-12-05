"""Pinned data recipes for an independent direct-SDK QA producer. No import-time work."""
from pathlib import Path, PurePosixPath
import hashlib
import io
import json
import os
import re
import stat
import zipfile

KIND = 'INDEPENDENT_DIRECT_SDK_QA_DEBUG'
ROLES = ('APP', 'TEST', 'UI')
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
        need(stat.S_ISREG(before.st_mode), 'Regular input required')
        raw = stream.read(cap + 1)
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


def qualify_cohort(row):
    c = read(row)
    need(c['kind'] == 'CURRENT_CANONICAL_FULL_APP_TEST_UI_COMPILE_COHORT'
         and c['appOriginMode'] == 'FRESH_FULL_CANONICAL_COMMANDS', 'Current full cohort only')
    need(c['diagnosticOverlay'] is False and c['historicalBaselineReuse'] is False,
         'Historical b584/0b377 or diagnostic overlay cannot qualify')
    snapshot = read(c['sourceSnapshot'])
    need(snapshot['kind'] == 'CURRENT_APP_TEST_UI_SOURCE_SNAPSHOT', 'Current source snapshot required')
    for role in ('APP', 'TEST'):
        item = c['roles'][role]
        need(snapshot['roles'][role] == item['sourceRows'], 'Snapshot/producer source role differs')
        actual_sources = source_rows(item['sourceRows'])
        producer = item['producer']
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
        mapping = producer['collectionMapping']
        collection(producer['collection'], mapping, dict(driverPid=producer['driverPid'],
                   driverExitCode=0, command=producer['command'], bindings=producer['bindings']))
        output = pointer(result, producer['outputFilesPointer'])
        need(output == item['files'], role + ' result/output map differs')
        need(item['files'] and item['module']['name'] in item['files'], role + ' module absent')
        for name, file_row in item['files'].items():
            safe_name(name)
            verify(file_row)
        need(identity(item['files'][item['module']['name']]) == identity(item['module']['file']),
             role + ' actual module differs')
        need(actual_sources and producer['source'] and producer['council'], 'Producer Source/council absent')
        verify(producer['source'])
        need(read(producer['council'])['decision'] in ('ACCEPT', 'ACCEPT_SOURCE_ONLY'),
             'Producer source council differs')
        java = read(item['javaAssociation'])
        need(java['kind'] == 'CURRENT_JAVA_SOURCE_CLASS_ASSOCIATION' and java['role'] == role
             and java['sourceSnapshot'] == c['sourceSnapshot'] and java['classFiles'] == item['javaFiles'],
             'Actual generated/normal Java class/source association required')
        source_rows(java['sourceRows'])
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
    member_bytes(dict(container=c['outputRoles']['actualUiCompileJar'], member=ui['moduleMemberName'],
                      memberIdentity=c['outputRoles']['actualUiModuleMetadata']), 64 * 1024 * 1024)
    collection(producer['collection'], producer['collectionMapping'], dict(driverPid=producer['driverPid'],
               driverExitCode=0, command=producer['command'], bindings=producer['bindings']))
    verify(producer['source'])
    need(read(producer['council'])['decision'] in ('ACCEPT', 'ACCEPT_SOURCE_ONLY'), 'UI Source council absent')
    test_manifest = read(c['roles']['TEST']['producer']['inputManifest'])
    selected = pointer(test_manifest, c['roles']['TEST']['producer']['selectorsPointer'])
    declared = pointer(test_manifest, c['roles']['TEST']['producer']['declarationsPointer'])
    need(c['selectors'] == selected and len(selected) == len(set(selected)), 'Actual ordered selector source differs')
    declarations = [x['selector'] for x in declared]
    need(len(declarations) == len(set(declarations)), 'Duplicate physical declaration identity')
    need(set(declarations) == {s for group in c['namespaceDeclarations'].values() for s in group},
         'Complete APP/UI namespace source declarations differ')
    need(c['compilerVersion'] == '2.4.21' and c['jvmTarget'] == 17,
         'Compiler identity contract differs')
    need(c['testFriends']['mode'] == 'RECORDED_REAL_COMPILER_CLASSPATH_FRIEND_ROLES'
         and c['testFriends']['normalAPP'] and c['testFriends']['rawUIFile']
         and pointer(test_manifest, c['roles']['TEST']['producer']['friendsPointer']) ==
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
    app_result = read(c['roles']['APP']['producer']['result'])
    need(pointer(app_result, c['roles']['APP']['producer']['destinationPointer']) ==
         app_role['destination'], 'APP producer destination differs')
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
    p = PurePosixPath(name)
    need(isinstance(name, str) and name and p.parts and not p.is_absolute()
         and '\\' not in name and '\x00' not in name and '..' not in p.parts
         and '.' not in p.parts and p.as_posix() == name, 'Unsafe ZIP name: ' + str(name))
    return name


def member_bytes(locator, cap):
    if locator.get('member') is None:
        raw = read_bytes(locator['container'], cap)
        need(len(raw) == locator['memberIdentity']['bytes']
             and digest(raw) == locator['memberIdentity']['sha256'], 'Whole-container origin identity differs')
        return raw
    data = read_bytes(locator['container'], cap)
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        infos = z.infolist()
        need(len({i.filename for i in infos}) == len(infos), 'Duplicate source ZIP members')
        name = safe_name(locator['member'])
        info = z.getinfo(name)
        need(not info.is_dir() and not stat.S_ISLNK(info.external_attr >> 16), 'Unsafe source member')
        need(info.file_size <= cap, 'Member read cap')
        result = z.read(info)
    need(len(result) == locator['memberIdentity']['bytes']
         and digest(result) == locator['memberIdentity']['sha256'], 'Member identity mismatch')
    return result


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


def program_jar(path, c, role, origins, config):
    """Exact class union, authoritative runtime R, explicit entry-qualified exclusions."""
    classes = {}
    origins_by_class = {}
    excluded = []
    program_bytes = 0
    runtime_r = config['runtimeR']
    r_entries = jar_entries(read_bytes(runtime_r, config['maxContainerBytes']))
    policy = config['projectRExclusions']

    def add(label, entries, exclusions=None):
        nonlocal program_bytes
        exclusions = exclusions or {}
        for name, data in sorted(entries.items()):
            if not name.endswith('.class') or name == 'module-info.class':
                continue
            if name in exclusions:
                expected = exclusions[name]
                need(re.search(r'/(?:R|R\$[^/]+)\.class$', name), 'Only literal R-class exclusion')
                need(name in r_entries and digest(data) == expected['sourceSha256']
                     and digest(r_entries[name]) == expected['runtimeRSha256'], 'Exact R exclusion mismatch')
                excluded.append(dict(origin=label, name=name, **expected))
                continue
            need(name not in classes, 'Duplicate program class: ' + name)
            need(program_bytes + len(data) <= config['maxProgramBytes'][role],
                 'Complete program-byte cap exceeded')
            classes[name] = data
            program_bytes += len(data)
            origins_by_class[name] = label
        need(set(exclusions) <= set(entries), 'Missing expected excluded R entry')

    own = {}
    need(not(set(c['roles'][role]['files']) & set(c['roles'][role]['javaFiles'])),
         'Kotlin/Java class roles must not silently overwrite one another')
    for name, row in {**c['roles'][role]['files'], **c['roles'][role]['javaFiles']}.items():
        if name.endswith('.class'):
            own[safe_name(name)] = read_bytes(row, config['maxContainerBytes'])
    add('CURRENT_' + role, own)
    if role == 'APP':
        add('AUTHORITATIVE_APP_RUNTIME_R', r_entries)
        need({p['project'] for p in config['projects']} ==
             {':native-ui', ':api', ':oacp-sdk', ':androidsvg'}, 'Exact project role set')
        for project in config['projects']:
            association = read(project['currentSourceAssociation'])
            need(association['kind'] == 'CURRENT_PROJECT_RUNTIME_ROLE'
                 and association['project'] == project['project']
                 and association['jar'] == project['jar']
                 and association['currentSourceSnapshot'] == c['sourceSnapshot'],
                 'Current project source/body association required')
            source_rows(association['sourceRows'])
            for file_row in association['compiledTreeMembers'].values():
                verify(file_row)
            if project['project'] == ':native-ui':
                need(project['jar'] == c['outputRoles']['actualUiCompileJar'],
                     'Current UI jar must be actual current cohort role')
            entries = jar_entries(read_bytes(project['jar'], config['maxContainerBytes']))
            for name, file_row in association['compiledTreeMembers'].items():
                need(name in entries and len(entries[name]) == file_row['bytes']
                     and digest(entries[name]) == file_row['sha256'], 'Project body/tree mismatch')
            need({n for n in entries if n.endswith('.class')} <=
                 set(association['compiledTreeMembers']) | set(policy[project['project']]),
                 'Unqualified project class')
            need(project['project'] in policy, 'Exact project R policy row required')
            add(project['project'], entries, policy[project['project']])
    else:
        add('TEST_OWN_R', jar_entries(read_bytes(config['testOwnR'], config['maxContainerBytes'])))
    seen_origins = set()
    for origin in origins:
        key = (origin['container']['sha256'], origin.get('member'))
        need(key not in seen_origins, 'Duplicate runtime origin')
        seen_origins.add(key)
        add(origin['gav'] + ':' + str(origin.get('member')),
            jar_entries(member_bytes(origin, config['maxContainerBytes'])))
    need(classes, 'No program classes')
    need(len(classes) <= 65535 and sum(256 + 2*len(n.encode()) for n in classes) <=
         config['zipMetadataReserveBytes'], 'Program ZIP metadata exceeds priced bound')
    # Normal compressed ZIP input to D8; retain the entire program for TEST's APP classpath.
    # Compression is not a promised ratio: the bill retains the full uncompressed bound.
    with zipfile.ZipFile(path, 'x', compression=zipfile.ZIP_DEFLATED,
                         compresslevel=1, allowZip64=True) as z:
        for name, data in sorted(classes.items()):
            z.writestr(name, data)
    need(Path(path).stat().st_size <= config['maxProgramFileBytes'][role],
         'Actual program container exceeds priced cap; failed output KEEP')
    return dict(file=pin(path), containerPolicy='ZIP_DEFLATED_LEVEL_1_NO_RATIO_CREDIT',
                classNames=sorted(n[:-6].replace('/', '.') for n in classes),
                entries={n:dict(bytes=len(v), sha256=digest(v), origin=origins_by_class[n])
                         for n, v in sorted(classes.items())}, exactRExclusions=excluded)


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


def assemble(path, package, dex_dir, assets, java_resources, native, max_bytes, total_cap,
             file_cap, metadata_reserve):
    """Bounded explicit member map. The bill includes its complete simultaneous memory."""
    wanted = {}
    apk_bytes = 0

    def add(name, data, compression, origin):
        nonlocal apk_bytes
        safe_name(name)
        need(name not in wanted, 'Duplicate APK member: ' + name)
        need(len(data) <= max_bytes, 'APK member cap')
        need(apk_bytes + len(data) <= total_cap,
             'APK uncompressed complete-member cap')
        wanted[name] = (data, compression, origin)
        apk_bytes += len(data)

    with zipfile.ZipFile(io.BytesIO(read_bytes(package, max_bytes))) as z:
        infos = z.infolist()
        need(len({i.filename for i in infos}) == len(infos), 'Duplicate linked-resource entries')
        for i in infos:
            if not i.is_dir():
                need(not i.filename.endswith('.dex') and not i.filename.startswith(('assets/', 'lib/')),
                     'Resource package contains unqualified code/assets/native')
                add(i.filename, z.read(i), i.compress_type, 'QUALIFIED_AAPT_PACKAGE')
    dex = sorted(Path(dex_dir).glob('classes*.dex'))
    need(dex and {p.name for p in dex} == {'classes.dex'} |
         {'classes' + str(i) + '.dex' for i in range(2, len(dex) + 1)}, 'Contiguous D8 DEX outputs')
    for p in dex:
        add(p.name, p.read_bytes(), zipfile.ZIP_DEFLATED, 'ACTUAL_DIRECT_D8')
    for row in assets:
        add('assets/' + safe_name(row['name']), read_bytes(row['file'], max_bytes),
            zipfile.ZIP_DEFLATED, row['origin'])
    for row in java_resources:
        need(not row['name'].endswith('.class') and not row['name'].startswith(('res/', 'assets/', 'lib/')),
             'Java resource role mismatch')
        data = member_bytes(row['locator'], max_bytes)
        add(row['name'], data, zipfile.ZIP_DEFLATED, row['origin'])
    need(not native or {x['name'] for x in native} == set(NATIVE), 'Exact native4 set required')
    for row in native:
        add(row['name'], read_bytes(row['file'], max_bytes), zipfile.ZIP_DEFLATED, 'PINNED_NATIVE4')
    need('AndroidManifest.xml' in wanted and 'resources.arsc' in wanted, 'Resource package incomplete')
    need(len(wanted) <= 65535 and sum(256 + 2*len(n.encode()) for n in wanted) <= metadata_reserve,
         'APK ZIP metadata exceeds priced bound')
    # Deliberately retain one explicit complete input map; its peak is included in the stage bill.
    with zipfile.ZipFile(path, 'x', allowZip64=True) as z:
        for name, (data, compression, _) in sorted(wanted.items()):
            z.writestr(name, data, compress_type=compression)
    need(Path(path).stat().st_size <= file_cap, 'Actual unsigned APK exceeds cap; failed output KEEP')
    result = zip_inventory(pin(path), max_bytes)
    expected = {n:dict(bytes=len(v[0]), sha256=digest(v[0])) for n, v in wanted.items()}
    need({n:{k:v[k] for k in ('bytes','sha256')} for n,v in result.items()} == expected,
         'Complete APK inventory differs')
    return dict(file=pin(path), entries=result, originByName={n:v[2] for n,v in wanted.items()})


def zip_inventory(row, cap):
    verify(row)
    out = {}
    with zipfile.ZipFile(row['path']) as z:
        for i in z.infolist():
            need(not i.is_dir() and i.filename not in out, 'Duplicate/directory APK member')
            safe_name(i.filename)
            need(not stat.S_ISLNK(i.external_attr >> 16) and i.file_size <= cap, 'Unsafe/oversized member')
            with z.open(i) as stream:
                h = hashlib.sha256(); total = 0
                for block in iter(lambda: stream.read(1024 * 1024), b''):
                    total += len(block); h.update(block)
            need(total == i.file_size, 'ZIP member length/CRC failure')
            out[i.filename] = dict(bytes=total, sha256=h.hexdigest(), crc32=i.CRC,
                                   compression=i.compress_type)
    verify(row)
    return dict(sorted(out.items()))
