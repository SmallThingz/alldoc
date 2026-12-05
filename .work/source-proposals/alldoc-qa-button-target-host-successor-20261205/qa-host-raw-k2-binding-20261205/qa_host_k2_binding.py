"""Literal QA-host ordinary K2 capture adapter; no import-time IO or execution."""
import os
from pathlib import Path


PRODUCER_KIND = 'ORDINARY_FULL_CANONICAL_K2_TEST_QA_HOST_DIRECTORY'
BINDING_KIND = 'ORDINARY_FULL_CANONICAL_K2_TEST_QA_HOST_ACTUAL_BINDING'


def capture(b, read, need):
    need(b['kind'] == BINDING_KIND and b['executionKind'] == 'ORDINARY_FULL_CANONICAL_K2_TEST'
         and b['rawCaptureSchema'] == 'QA_HOST_SOURCE02_DIRECT_ORDINARY_TOOL', 'Literal QA-host binding required')
    need(b['ordinaryRecipeWrapperOrBudgetPass'] is False and b['legacyGenericOrdinaryQualifierPassClaim'] is False
         and b['notMappedToInventedLegacyReceiptFields'] is True and b['testRuntimeOrApkQualified'] is False,
         'QA capture must not grant legacy wrapper or downstream credit')
    need(b['actualToolCollection'] == b['originalClosure'], 'QA raw capture uses its original collected closure')
    d = {key: read(b[key]) for key in ('originalClosure', 'actualStart', 'actualProcess', 'actualCommand',
        'result', 'terminal', 'release', 'sourceInputs', 'actualSourceGeneration', 'sourcePins', 'featureSourceCouncil')}
    closed, start, process, actual = (d[k] for k in ('originalClosure', 'actualStart', 'actualProcess', 'actualCommand'))
    result, terminal, release = (d[k] for k in ('result', 'terminal', 'release'))
    for key in ('actualCommand', 'actualStart', 'actualProcess', 'sourcePins', 'sourceInputs',
                'featureSourceCouncil', 'fullAppBinding', 'result', 'terminal', 'release'):
        need(closed[key] == b[key], 'QA original closure pin differs: ' + key)
    for key in ('sourcePins', 'sourceInputs', 'featureSourceCouncil', 'fullAppBinding'):
        need(result[key] == b[key], 'QA actual result pin differs: ' + key)
    need(closed['status'] == 'ORIGINAL_ORDINARY_QA_HOST_WHOLE_TEST_COLLECTED_CLOSED0'
         and result['status'] == 'ORDINARY_QA_HOST_FULL_TEST_MODULE_COMPILED'
         and result['executionKind'] == b['executionKind'] and result['errors'] == []
         and terminal['state'] == 'CLOSED0' and terminal['errors'] == [], 'QA original compile did not close0')
    need(b['compilerExitCode'] == b['actualToolExitCode'] == closed['compilerExitCode']
         == closed['actualToolExitCode'] == result['compilerExitCode'] == terminal['compilerExitCode'] == 0,
         'QA actual compiler/tool exit differs')
    op, child = closed['operatorPid'], closed['compilerPid']
    need(type(op) is int and op > 0 and type(child) is int and child > 0 and op != child
         and closed['processesAbsent'] is True and closed['originalTool'] == 'exec_command'
         and type(closed['originalSessionId']) is int and closed['originalSessionId'] > 0
         and all(isinstance(closed[k], str) and closed[k] for k in ('originalChunkId', 'finalCollectChunkId')),
         'QA original tool attempt or PID identity differs')
    need(start['operatorPid'] == op and start['command'] == b['actualCommand']
         and start['scope'] == 'COMPILE_ONLY_NO_JUNIT_DEVICE_OR_APK', 'QA raw START differs')
    for record in (process, result):
        need(record['operatorPid'] == op and record['compilerPid'] == child, 'QA actual process/result PID differs')
    need(process['argv'] == actual['argv'] and process['startedAtNs'] >= start['startedAtNs'], 'QA raw PROCESS argv differs')
    need(terminal['result'] == release['result'] == b['result'] and terminal['release'] == b['release']
         and release['released'] is True and release['fdClosed'] is True, 'QA result/terminal/release join differs')
    need(result['testsOrApkOrRuntimeExecuted'] is False and result['noWrapperBudgetPassClaim'] is True
         and closed['noJUnitApkOrRuntimeQualification'] is True, 'QA compile grants unearned downstream credit')
    need(b['sourceAndDependencyBookendsMatch'] is True and result['sourceAndDependencyBookendsMatch'] is True
         and closed['sourceAndDependencyBookendsMatch'] is True, 'QA original bookends failed')
    need(actual['executionKind'] == 'ORDINARY_FULL_CANONICAL_K2_TEST_QA_HOST_SUCCESSOR'
         and actual['sourcePins'] == b['sourcePins'] and actual['inputs'] == b['sourceInputs']
         and actual['featureSourceCouncil'] == b['featureSourceCouncil'] and actual['fullAppBinding'] == b['fullAppBinding']
         and actual['baselineFeatureCommand'] == b['baselineSourceCommand'] and actual['wrapperPassClaim'] is False,
         'QA actual command provenance differs')
    return d


def rebind_rows(value, replacements):
    """Replace exact Source pin dictionaries, not selectors, text or arbitrary paths."""
    if isinstance(value, dict):
        for row in replacements:
            if value == row['old']:
                return row['new']
        return {key: rebind_rows(item, replacements) for key, item in value.items()}
    if isinstance(value, list):
        return [rebind_rows(item, replacements) for item in value]
    return value


def source_generation(b, d, read, need, identity):
    m, g, seal, council = (d[k] for k in ('sourceInputs', 'actualSourceGeneration', 'sourcePins', 'featureSourceCouncil'))
    need(g['kind'] == 'ACTUAL_QA_HOST_TEST_SOURCE_GENERATION_FROM_ORIGINAL_BOOKENDS'
         and g['sourceManifest'] == b['sourcePins'] and g['sourceCouncil'] == b['featureSourceCouncil']
         and g['sourceInputs'] == b['sourceInputs'] and g['fullAppBinding'] == b['fullAppBinding']
         and g['qualifiedUiJar'] == b['qualifiedUiJar'] and g['collectedAfterOriginalCompile'] is True
         and g['notAnInventedFieldInRawStartRecord'] is True and g['allContributorPinsBeforeAfterEqual'] is True,
         'Actual QA Source generation differs')
    need(council['decision'] in ('ACCEPT', 'ACCEPT_SOURCE_ONLY') and council['findings'] == []
         and council['sourceManifest'] == b['sourcePins'] and council['source'] == seal['Source']
         and council['testSourceDelta'] == g['privateTwoWholeSourceDelta']
         and g['privateTwoWholeSourceDelta'] in seal['ownFiles'], 'QA Source-only council/delta differs')
    delta = read(g['privateTwoWholeSourceDelta'])
    meta = m['qaHostSourceSuccessor']
    need(meta['sourcePins'] == b['sourcePins'] and meta['source'] == seal['Source']
         and meta['twoWholeFileDelta'] == g['privateTwoWholeSourceDelta']
         and meta['baselineOrdinaryTestBinding'] == b['oldOutputBindingKeep'] == delta['baseline']['testBinding']
         and meta['baseInputs'] == delta['baseline']['testInputs'], 'QA preparation/delta baseline differs')
    baseline = read(delta['baseline']['testInputs'])
    rows = list(baseline['kotlinSources']); indices = set()
    need(len(delta['replacements']) == 2, 'This QA capture requires its two reviewed whole Source substitutions')
    for row in delta['replacements']:
        index = row['index']
        need(row['arrayPointer'] == '/kotlinSources' and type(index) is int and 0 <= index < len(rows)
             and index not in indices and rows[index] == row['old'] and row['wholeFile'] is True,
             'QA whole Source substitution differs')
        indices.add(index); rows[index] = row['new']
    need(m['kotlinSources'] == g['testKotlinSources'] == rows
         and m['reusedTestJavaSources'] == g['testJavaSources'] == baseline['reusedTestJavaSources']
         and m['selection'] == rebind_rows(baseline['selection'], delta['replacements']),
         'QA whole Sources, declaration pins or ordered selection differ')
    for key in ('testJavaProfile', 'testJavaInputAudit', 'testJavaOutputAudit', 'reusedTestJavaOnlyClassesRoot',
                'reusedTestJavaOnlyClasses', 'reusedAppJavaOnlyClassesRoot', 'reusedAppJavaOnlyClasses',
                'compilerVersion', 'compilerMainClass', 'compilerPlugins', 'javaExecutable',
                'orderedCompilerBootstrapClasspath', 'normalModuleName', 'expectedModule', 'expectedOwners',
                'appRuntimeR', 'testOwnR', 'newUiJar'):
        need(m[key] == baseline[key], 'QA unchanged compiler/Java/R/UI role differs: ' + key)
    need(b['selectionAuthority'] == dict(record=b['sourceInputs'], pointer='/selection')
         and b['sourceRowsAuthority'] == dict(record=b['sourceInputs'], kotlinPointer='/kotlinSources',
                                            javaPointer='/reusedTestJavaSources'), 'QA Source/selection pointers differ')
    before, after = read(g['before']), read(g['after'])
    need(before['files'] == after['files'] and after['classpathDirectoryMembershipMatch'] is True
         and len(before['files']) == d['result']['bookendCount'] == d['originalClosure']['bookendCount'],
         'QA original file/directory bookends differ')
    for row in rows + m['reusedTestJavaSources']:
        need(identity(before['files'][row['path']]) == identity(row), 'QA contributor absent from original bookends')
    # Historic bookend files are evidence; do not re-check presence of unused old outputs.
    return delta, baseline


def counts(m, g, delta, generated, need, identity):
    kotlin, java = m['kotlinSources'], m['reusedTestJavaSources']
    selected, declared = m['selection']['selectedMethods'], m['selection']['declarations']
    paths = {r['path']: identity(r) for r in kotlin}; physical = set(); owners = set()
    need(len(paths) == len(kotlin) and selected and len(selected) == len(set(selected)), 'Duplicate QA Source/selection')
    for row in declared:
        owner, sep, method = row['selector'].partition('#')
        need(owner and sep and method and '#' not in method and row['selector'] not in physical
             and paths.get(row['source']['path']) == identity(row['source']) and type(row['line']) is int
             and row['line'] > 0 and row['selected'] is (row['selector'] in selected), 'QA declaration Source differs')
        physical.add(row['selector']); owners.add(owner.replace('.', '/') + '.class')
    need(set(selected) <= physical and sum(identity(r) == identity(generated) for r in java) == 1,
         'QA selection or explicit generated Java identity differs')
    ui = sum(s.startswith('smallthingz.ui.') for s in selected)
    kbytes = sum(r['bytes'] for r in kotlin)
    pbytes = kbytes + sum(r['bytes'] for r in java if identity(r) != identity(generated))
    result = dict(kotlinSourceCount=len(kotlin), javaContributors=len(java), k2ContributorCount=len(kotlin)+len(java),
        sourceFileCount=len(kotlin)+len(java)-1, selected=len(selected), selectedAPP=len(selected)-ui,
        selectedUI=ui, physicalTestDeclarations=len(physical), unselected=len(physical-set(selected)))
    feature = dict(sourceFiles=result['sourceFileCount'], kotlinFiles=len(kotlin), javaFiles=len(java)-1,
        sourceBytes=pbytes, physicalTestDeclarations=len(physical), unselected=result['unselected'],
        selected=len(selected), selectedAPP=result['selectedAPP'], selectedUI=ui)
    need(delta['derivedCounts'] == m['qaHostSourceSuccessor']['derivedCounts'] == feature
         and delta['k2Contributors'] == result['k2ContributorCount'] and delta['kotlinSourceBytes'] == kbytes
         and delta['k2InclusiveSourceBytes'] == pbytes + generated['bytes'] and m['kotlinSourceBytes'] == kbytes,
         'QA physical/inclusive Source counts differ')
    need(g['counts'] == result and g['kotlinSourceBytes'] == kbytes and g['physicalSourceBytes'] == pbytes
         and g['inclusiveK2SourceBytes'] == pbytes + generated['bytes'], 'QA actual generation counts differ')
    return result, selected, declared, owners


def argv(b, d, delta, baseline, app_binding, read, need, baseline_argv):
    m, actual = d['sourceInputs'], d['actualCommand']
    old_binding = read(b['oldOutputBindingKeep']); accepted = read(b['baselineSourceCommand'])
    old_actual = read(actual['baselineActualCommand'])
    need(old_binding['sourceInputs'] == delta['baseline']['testInputs']
         and old_binding['actualCommand'] == actual['baselineActualCommand']
         and old_binding['sourceCommand'] == b['baselineSourceCommand']
         and delta['baseline']['sourceCommand'] == b['baselineSourceCommand']
         and old_binding['fullAppBinding'] == b['fullAppBinding'], 'QA baseline argv references differ')
    # Reuse the exact accepted pure argv validator, without qualifying old output bodies.
    baseline_argv('TEST', old_binding, baseline, accepted, old_actual, app_binding, need)
    wanted = list(old_actual['argv']); old_phase = Path(old_binding['classesRoot']).parent
    new_root = Path(b['classesRoot']); phase = new_root.parent
    need(new_root.is_absolute() and new_root.name == 'classes' and Path(actual['cwd']).is_absolute(), 'QA physical output/cwd differs')
    for prefix, tail in (('-Djava.io.tmpdir=', 'tmp'), ('-Duser.home=', 'home'), ('-XX:ErrorFile=', 'hs_err_pid%p.log')):
        old = prefix + str(old_phase / tail)
        need(wanted.count(old) == 1, 'QA private-path baseline differs')
        wanted[wanted.index(old)] = prefix + str(phase / tail)
    need(wanted.count('-d') == 1 and wanted[wanted.index('-d')+1] == str(old_phase/'classes'), 'QA output baseline differs')
    wanted[wanted.index('-d')+1] = str(new_root)
    for row in delta['replacements']:
        need(wanted.count(row['old']['path']) == 1, 'QA Source argv occurrence differs')
        wanted[wanted.index(row['old']['path'])] = row['new']['path']
    changes = [dict(index=i, old=a, new=z) for i, (a,z) in enumerate(zip(old_actual['argv'], wanted, strict=True)) if a != z]
    need(len(changes) == 6 and actual['twoWholeSourceAndFourPrivatePathChangesOnly'] == changes
         and actual['argv'] == d['actualProcess']['argv'] == wanted, 'QA actual argv differs beyond four private and two Source paths')
    need(wanted[wanted.index('-classpath')+1] == os.pathsep.join(m['orderedCompileClasspath'])
         and m['orderedCompileClasspath'][0] == app_binding['classesRoot']
         and m['orderedFriends'] == [app_binding['classesRoot'], m['newUiJar']['path']]
         and wanted.count('-Xfriend-paths='+','.join(m['orderedFriends'])) == 1,
         'QA actual current APP/raw UI compile classpath or friends differ')
    sources = m['reusedTestJavaSources'] + m['kotlinSources']
    need(wanted[-len(sources):] == [r['path'] for r in sources]
         and wanted[wanted.index('-module-name')+1] == m['normalModuleName']
         and m['compilerVersion'] == '2.4.21' and m['compilerPlugins'] == []
         and m['compilerMainClass'] == 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler'
         and wanted[0] == m['javaExecutable']['path'] and wanted.count('-cp') == 1
         and wanted[wanted.index('-cp')+1] == os.pathsep.join(r['path'] for r in m['orderedCompilerBootstrapClasspath'])
         and wanted[wanted.index('-jvm-target')+1] == '17', 'QA actual K2 compiler/module/contributors differ')
    return wanted


def output_inventory(b, item, m, d, owners, need, safe_name):
    result, closed = d['result'], d['originalClosure']; files = item['files']; root = Path(item['destination'])
    module = m['expectedModule']
    need(str(root) == b['classesRoot'] == result['classesRoot'] == closed['classesRoot'] and root.is_absolute()
         and files == b['outputFiles'] == result['outputFiles'] and len(files) == result['outputCount'] == closed['outputCount']
         and files[module] == b['module'] == result['module'] == closed['module'] == item['module']['file']
         and item['module']['name'] == module, 'QA full output/module inventory differs')
    need(result['classCount'] == closed['classCount'] == sum(n.endswith('.class') for n in files)
         and result['logicalBytes'] == closed['logicalBytes'] == sum(r['bytes'] for r in files.values())
         and owners | set(m['expectedOwners']) <= files.keys() and not (files.keys() & item['javaFiles'].keys())
         and all((n.endswith('.class') or n == module) and r['bytes'] > 0 and str(root/safe_name(n)) == r['path']
                 for n,r in files.items()), 'QA class owners/logical identities differ')


def qualify(c, item, producer, actual_sources, *, read, need, identity, safe_name, baseline_argv):
    need(producer['kind'] == PRODUCER_KIND and producer is item['producer'], 'Typed QA TEST producer required')
    b = read(producer['binding']); d = capture(b, read, need)
    m, g = d['sourceInputs'], d['actualSourceGeneration']
    delta, baseline = source_generation(b, d, read, need, identity)
    need(producer['appBinding'] == b['fullAppBinding'] == c['roles']['APP']['producer']['binding']
         == delta['unchangedAPPBinding'], 'QA TEST binds foreign APP operation')
    app = read(b['fullAppBinding']); am = read(app['sourceInputs'])
    need(app['classesRoot'] == c['roles']['APP']['destination'] and app['outputFiles'] == c['roles']['APP']['files']
         and m['reusedAppJavaOnlyClasses'] == am['javaOnlyClasses']
         and g['baselineCompileSourceSnapshot'] == app['sourceSnapshot'], 'QA APP directory/Java/baseline Source roles differ')
    generated = read(m['testJavaProfile'])['file']
    actual_counts, selected, declared, owners = counts(m, g, delta, generated, need, identity)
    for record in (b, d['result'], d['originalClosure']):
        need(record['counts'] == actual_counts, 'QA actual Source-derived counts differ')
    for key in ('kotlinSourceBytes', 'physicalSourceBytes', 'inclusiveK2SourceBytes'):
        need(b[key] == d['result'][key] == g[key], 'QA actual Source byte semantics differ')
    for key in ('kotlinSourceCount', 'javaContributors', 'k2ContributorCount', 'sourceFileCount'):
        need(b[key] == actual_counts[key], 'QA direct contributor count differs')
    contributing = m['kotlinSources'] + m['reusedTestJavaSources']
    need(item['sourceRows'] == contributing and {r['path']:identity(r) for r in actual_sources}
         == {r['path']:identity(r) for r in contributing}, 'Cohort QA complete Source rows differ')
    java_root = Path(m['reusedTestJavaOnlyClassesRoot'])
    need({Path(r['path']).relative_to(java_root).as_posix():identity(r) for r in m['reusedTestJavaOnlyClasses']}
         == {safe_name(k):identity(v) for k,v in item['javaFiles'].items()}, 'QA reused Java class role differs')
    need(b['qualifiedUiJar'] == g['qualifiedUiJar'] == m['newUiJar'] == c['outputRoles']['actualUiCompileJar'],
         'QA qualified current UI jar differs')
    argv(b, d, delta, baseline, app, read, need, baseline_argv)
    output_inventory(b, item, m, d, owners, need, safe_name)
    root, files = Path(item['destination']), item['files']
    observed = set()
    for path in root.rglob('*'):
        need(not path.is_symlink(), 'Aliased current QA output')
        if path.is_file():
            observed.add(path.relative_to(root).as_posix())
    need(observed == set(files), 'QA current output membership differs')
    return m, selected, declared
