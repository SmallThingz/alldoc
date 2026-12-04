"""Typed matching69 receipt/current-byte view. No CLI, import-time work or receipt emission."""
from pathlib import Path


def qualify(binding, receipt, read, verify, load_recipe, require):
    result, terminal, guards, release = (receipt(binding[key]) for key in
        ('compileResult', 'compileTerminal', 'compileGuards', 'compileRelease'))
    require(result['status'] == 'MATCHING_APP_TEST_CLASSES_COMPILED_NOT_APK_NOT_RUNTIME'
            and result['exitCode'] == result['gradleExitCode'] == result['driverExitCode'] == terminal['exitCode'] == 0
            and result['terminal'] == binding['compileTerminal'] and result['guardsAfter'] == binding['compileGuards']
            and guards['matches'] is True and release['released'] is True and release['result'] == binding['compileResult']
            and result['apkProduced'] is False and result['runtimeVerified'] is False,
            'Closed successful matching69 class command required, not a provisional APP or APK claim')
    closure, context = (receipt(binding[key]) for key in ('compileClosure', 'matchingClassContext'))
    require(closure['status'] == 'ORIGINAL_TEST69_SUCCESS_FROZEN37_PHASE_FILES_CATALOGUED'
            and closure['exitCode'] == 0 and closure['originalPhaseWritesComplete'] is True
            and closure['original68Failed32FilesRehashedUnchanged'] is True
            and len(closure['phaseFiles']) == closure['phaseFileCount'] == 37
            and all(closure[key] == binding[value] for key, value in
                [('result','compileResult'), ('terminal','compileTerminal'), ('guardsAfter','compileGuards'),
                 ('release','compileRelease'), ('matchingClassContext','matchingClassContext')]),
            'Actual successful class catalogue/context differs')
    for row in closure['phaseFiles']:
        read(row)
    require(context['schema'] == 1 and context['status'] == 'ACTUAL_MATCHING_PDFR4_APP_TEST69_CLASSDATA_NOT_APK_NOT_RUNTIME'
            and all(context[key] == binding[value] for key, value in
                [('rootResult','compileResult'), ('rootTerminal','compileTerminal'), ('rootGuardsAfter','compileGuards'),
                 ('rootRelease','compileRelease'), ('sourcePins','sourcePins')])
            and all(context[key] is None for key in ('APK','SDK','JUnit','device','runtime','signing')),
            'Matching context must retain its actual class-only scope')
    source = receipt(binding['sourcePins'])
    require(result['selectedMethods'] == source['selectors'] and result['selectedMethodCount'] == source['selectedCount'] == 69
            and source['selectedAppCount'] == 64 and source['selectedUiCount'] == 5 and source['selectedOwnerCount'] == 18
            and source['expectedOwnedTestAnnotations'] == result['sourceExpectedTestDeclarations'] == 139
            and len(source['kotlinSources']) == 39 and len(source['javaSources']) == 3
            and source['sourceFileCount'] == 42 and source['sourceBytes'] == 1018308,
            'Exact matching69 source/selection differs;139 is a source declaration count')
    for row in source['kotlinSources'] + source['javaSources'] + [source['manifest'],source['serviceRegistration']]:
        read(row)
    for projection in source['attempt02SupportProjections']:
        original, projected = read(projection['donor']), read(projection['projection'])
        first, last = projection['byteRangeHalfOpen']
        require(projection['bodyByteEqual'] is True and projection['forwardReconstructionByteEqual'] is True
                and original[first:last] in projected and projected.count(original[first:last]) == 1,
                'Exact compiled helper projection differs')

    def tree(path, files):
        root = Path(path)
        require(root.is_dir() and root.resolve(strict=True) == root and files, 'Physical nonempty class root required')
        require(len(files) == len(set(files)), 'Duplicate class/module row')
        require(sorted(p.relative_to(root).as_posix() for p in root.rglob('*') if p.is_file()) == sorted(files),
                'Whole class/module membership differs')
        for name, row in files.items():
            require(name and Path(name).parts and not Path(name).is_absolute() and '..' not in Path(name).parts,
                    'Unsafe class/module path')
            verify(dict(path=str(root/name), **row))

    inventory = receipt(result['testClassInventory'])
    require(inventory['selectedMethods'] == source['selectors'] and inventory['selectedMethodCount'] == 69
            and inventory['selectedMethodsExecuted'] is False and inventory['registrationQualification'] is None
            and len(inventory['outputs']) == 2, 'Normal Kotlin/Java class inventory is not a runtime/JUnit qualification')
    for output in inventory['outputs']:
        rows = output['files']
        files = {row['relativePath']:{key:row[key] for key in ('bytes','sha256')} for row in rows}
        require(len(files) == len(rows), 'Duplicate TEST class/module output')
        tree(output['path'], files)
    for row in inventory['kotlinModuleFiles']:
        verify(row)
    app = receipt(result['provisionalAppClassData'])
    partial = load_recipe('partialApp')['qualify'](binding['partialAppDescriptor'])
    require(partial['validatedCurrentAppBytes'] is True and partial['proof'] == app
            and partial['origin'] == binding['partialAppDescriptor'] == result['completedAppOrigin']
            and partial['postClosureProof'] == result['completedAppProducerByteProof']
            and app['kind'] == 'IN_GRAPH_APP_CLASSDATA' and app['status'] == 'PROVISIONAL_PRODUCER_OUTPUT_NOT_COMMAND_TERMINAL'
            and app['gradleCommandPassed'] is None and all(app[key] is None for key in ('test','apk','runtime'))
            and result['originalMatchingCommandPassed'] is False and result['appClassProductionRepeated'] is False
            and result['appCompileJar'] == context['APP']['actualCompileJar'] == app['actualAppCompileJar']
            and context['APP']['originalProvisionalProof'] == result['provisionalAppClassData']
            and context['APP']['partialDescriptor'] == result['completedAppOrigin']
            and context['APP']['wholeOriginalCommandPassed'] is False,
            'Actual APP partial producer origin/FAIL1/byte authority differs')
    require(context['APP']['qaProfile'] == {'debug':True,'readerTiming':True,'variant':'debug'}
            and app['diagnosticBuildConfig']['debug'] is True and app['diagnosticBuildConfig']['readerTiming'] is True,
            'Actual diagnostic APP profile differs')
    overlay = receipt(app['sourceOverlay'])
    require(overlay['kotlinSourceCount'] == len(overlay['selectedSources']) == 246
            and app['sourceIdentity'] == context['APP']['sourceIdentity'] == overlay['sourceIdentity'],
            'Current APP source overlay identity differs')
    for row in overlay['selectedSources']:
        read(row)
    ui_descriptor = receipt(binding['uiAuthority'])
    require(result['immutableUiClassData'] == binding['uiAuthority'] and ui_descriptor['kind'] == 'FRESH_SUCCESSFUL_CLASSDATA',
            'Independent UI-only authority differs')
    ui_result, ui_terminal, ui_release, provenance, qualified, ui_output = (receipt(ui_descriptor[key]) for key in
        ('rootResult','actualTerminal','release','classProvenance','qualifiedOutputProof','outputByteProof'))
    require(ui_result['exitCode'] == ui_result['gradleExitCode'] == ui_terminal['exitCode'] == 0
            and ui_release['released'] is True and ui_release['result'] == ui_descriptor['rootResult']
            and ui_result['terminal'] == ui_descriptor['actualTerminal']
            and ui_result['actualProvenance'] == ui_descriptor['classProvenance']
            and ui_result['outputProof'] == provenance['qualifiedOutputProof'] == ui_descriptor['qualifiedOutputProof']
            and qualified['receipt'] == ui_descriptor['outputByteProof']
            and provenance['uiTree'] == binding['uiTree']
            and provenance['actualUiSourceReceipt'] == binding['uiSourceReceipt'],
            'Independent closed UI5803/moduleeffbe/source producer joins differ')
    outputs = {key:ui_output[key] for key in ('actualUiCompileJar','actualUiModuleMetadata','actualUiOwnR','uiDestination','uiFiles')}
    for key in ('actualUiCompileJar','actualUiModuleMetadata','actualUiOwnR'):
        require(qualified[key] == outputs[key] == binding['uiRoles'][key], 'UI-only output role differs')
        verify(outputs[key])
    tree(outputs['uiDestination'], outputs['uiFiles'])
    outputs.update({key:app[key] for key in ('actualAppCompileJar','actualAppOwnR','actualAppRuntimeR','appDestination','appFiles','appJavaFiles')})
    for key, value in [('actualAppCompileJar','actualCompileJar'),('actualAppOwnR','actualOwnR'),('actualAppRuntimeR','actualRuntimeR')]:
        require(outputs[key] == context['APP'][value], 'New APP role differs from actual matching context')
        verify(outputs[key])
    tree(app['appDestination'],app['appFiles']); tree(app['appJavaDestination'],app['appJavaFiles'])
    require(context['UI']['compileJar'] == outputs['actualUiCompileJar']
            and context['UI']['module'] == outputs['actualUiModuleMetadata']
            and context['UI']['ownR'] == outputs['actualUiOwnR']
            and context['UI']['role'] == 'IMMUTABLE_UI_ONLY_NO_OLD_APP_AUTHORITY', 'UI context role or scope differs')
    observed = receipt(result['observedConsumerBindings'])
    require(observed['sourcePins'] == binding['sourcePins'] and observed['targetApp']['compileJar'] == app['actualAppCompileJar']
            and observed['targetApp']['normalFriendsObserved'] is True and observed['targetApp']['normalFriends']
            and observed['ui420']['sourceEvidence'] == binding['uiSourceReceipt']
            and observed['ui420']['producerOutputs'] == binding['uiAuthority'], 'Observed current APP/default friend/UI provenance differs')
    for moment in ('ENTRY','AFTER'):
        rows = [row for row in closure['phaseFiles'] if Path(row['path']).name == 'COMPILER-IDENTITY-'+moment+'.json']
        require(len(rows) == 1, 'Actual typed compiler identity receipt missing')
        identity = receipt(rows[0])
        require(identity['moment'] == moment and identity['task'] == ':app:compileDebugAndroidTestKotlin'
                and identity['valueType'] == 'org.jetbrains.kotlin.tooling.core.KotlinToolingVersion'
                and identity['canonicalVersion'] == identity['expectedCompilerVersionConstraint'] == '2.4.21'
                and identity['pluginIdentity'] == observed['kgp'], 'Typed canonical compiler/plugin identity differs')
        verify(identity['pluginIdentity']['pluginJar']); verify(identity['pluginIdentity']['apiJar'])
        # Default compiler classpath remains optional diagnostics, never a distribution gate.
    profile_rows = [row for row in closure['phaseFiles'] if Path(row['path']).name == 'GENERATED-TEST-BUILDCONFIG-PROFILE.json']
    require(len(profile_rows) == 1, 'Actual TEST diagnostic profile missing')
    profile = receipt(profile_rows[0])
    require(profile['debug'] is True and profile['readerTiming'] is True, 'Matching TEST diagnostic profile differs')
    verify(profile['file'])
    audits = {key:receipt(row) for key,row in result['sourceAudits'].items()}
    for key in ('graph','kotlin','java'):
        require(audits[key]['sourcePins'] == binding['sourcePins'] and audits[key]['expectedOwnedTestAnnotations'] == 139
                and audits[key]['expectedOwnedTestAnnotationsByClass'] == source['expectedOwnedTestAnnotationsByClass']
                and audits[key]['kotlinSources'] == sorted(row['path'] for row in source['kotlinSources'])
                and audits[key]['generatedTestBuildConfig'] == observed['execution']['generatedTestBuildConfig'],
                'Actual TEST source/BuildConfig compiler audit differs')
    require(audits['argumentsAfter'] == audits['kotlin']['arguments'] and context['TEST']['observedConsumerBindings'] == result['observedConsumerBindings']
            and context['TEST']['classInventory'] == result['testClassInventory'], 'Actual TEST context/ENTRY-AFTER arguments differ')
    return dict(source=source,result=result,context=context,app=app,observed=observed,audits=audits,outputs=outputs,
        appInputs=app['compilerEvidence']['kotlinInputs'],appOutputs=app['compilerEvidence']['kotlinOutputs'],
        uiInputs=ui_descriptor['compilerEvidence']['uiInputs'],uiOutputs=ui_descriptor['compilerEvidence']['uiOutputs'],
        originalAppCommandPassed=False,matchingClassCommandPassed=True)
