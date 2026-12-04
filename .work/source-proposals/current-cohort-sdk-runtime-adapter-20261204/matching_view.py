"""Typed current-cohort receipt/current-byte view. No CLI, import-time work or receipt emission."""
from pathlib import Path


def closed_view(binding, receipt, load_recipe, require, cohort):
    """Closed receipt/source joins only; callers must separately qualify current class bytes."""
    source, p, counts = cohort['source'], cohort['profile'], cohort['counts']
    require(binding['sourcePins']==p['sourcePins'] and binding['appOriginMode']==p['appOriginMode']
            and binding['uiAuthority']==p['uiAuthority'], 'Current cohort class/source/origin/UI authority differs')
    result, terminal, guards, release = (receipt(binding[key]) for key in
        ('compileResult', 'compileTerminal', 'compileGuards', 'compileRelease'))
    require(result['status'] == 'MATCHING_APP_TEST_CLASSES_COMPILED_NOT_APK_NOT_RUNTIME'
            and result['exitCode'] == result['gradleExitCode'] == result['driverExitCode'] == terminal['exitCode'] == 0
            and result['terminal'] == binding['compileTerminal'] and result['guardsAfter'] == binding['compileGuards']
            and guards['matches'] is True and release['released'] is True and release['result'] == binding['compileResult']
            and result['apkProduced'] is False and result['runtimeVerified'] is False,
            'Closed successful current-cohort class command required, not a provisional APP or APK claim')
    closure, context = (receipt(binding[key]) for key in ('compileClosure', 'matchingClassContext'))
    require(closure['exitCode'] == 0 and closure['status'] == 'CURRENT_MATCHING_COMPILE_CLOSED_PHASE_FILES_CATALOGUED'
            and closure['sourceOnlyQualification'] is False and closure['sourcePins']==p['sourcePins']
            and closure['appOriginMode']==p['appOriginMode']
            and closure['excludedOwnFinalRecords']==['CLOSURE.json','CLASSDATA.json']
            and closure['phaseFiles'] and len(closure['phaseFiles']) == closure['phaseFileCount']
            and len({row['path'] for row in closure['phaseFiles']}) == closure['phaseFileCount']
            and all(closure[key] == binding[value] for key, value in
                [('result','compileResult'), ('terminal','compileTerminal'), ('guardsAfter','compileGuards'),
                 ('release','compileRelease'), ('matchingClassContext','matchingClassContext')]),
            'Actual successful class catalogue/context differs')
    require(context['schema'] == 1 and context['status'] == 'ACTUAL_MATCHING_APP_TEST_CLASSDATA_NOT_APK_NOT_RUNTIME'
            and all(context[key] == binding[value] for key, value in
                [('rootResult','compileResult'), ('rootTerminal','compileTerminal'), ('rootGuardsAfter','compileGuards'),
                 ('rootRelease','compileRelease'), ('sourcePins','sourcePins')])
            and all(context[key] is None for key in ('APK','SDK','JUnit','device','runtime','signing')),
            'Matching context must retain its actual class-only scope')
    require(result['selectedMethods'] == cohort['selectors'] and result['selectedMethodCount'] == counts['selectedTotal']
            and result['sourceExpectedTestDeclarations'] == counts['sourceTestDeclarations']
            and context['appOriginMode'] == p['appOriginMode'], 'Actual closed current source/selection/origin differs')
    require(result['provisionalAppClassData'] == binding['appProof'], 'Current APP proof pin differs')
    app = receipt(binding['appProof'])
    require(app['kind']=='IN_GRAPH_APP_CLASSDATA' and app['status']=='PROVISIONAL_PRODUCER_OUTPUT_NOT_COMMAND_TERMINAL'
            and app['gradleCommandPassed'] is None and all(app[key] is None for key in ('test','apk','runtime'))
            and app['sourceOverlay']==p['appSourceOverlay'] and result['appCompileJar']==app['actualAppCompileJar'],
            'Provisional APP scope/source/role differs; never rewrite it to PASS')
    mode = p['appOriginMode']
    if mode == 'CURRENT_CLOSED_MATCHING_COMMAND':
        require(result['appOriginMode']==mode and app['phase']==str(Path(binding['compileResult']['path']).parent)
                and app['bindingsSha256']==context['bindings']['sha256'], 'Fresh current APP proof must belong to this closed command')
        for task in (':app:compileDebugKotlin',':app:compileDebugJavaWithJavac',':app:bundleDebugClassesToCompileJar'):
            require(result['taskLines'][task]==['> Task '+task], 'Fresh APP producer did not execute bare exactly once')
        require(context['APP']['appProof']==binding['appProof'] and context['APP']['wholeOriginCommandPassed'] is True
                and context['APP']['freshAppProductionCompleted'] is True, 'Current APP completion scope differs')
        origin_passed = True
    elif mode == 'REUSED_PRIOR_FAILED_COMMAND':
        partial = load_recipe('partialApp')['qualify'](binding['partialAppDescriptor'])
        require(partial['validatedCurrentAppBytes'] is True and partial['proof']==app
                and partial['origin']==binding['partialAppDescriptor']==result['completedAppOrigin']
                and partial['postClosureProof']==result['completedAppProducerByteProof']
                and result['originalMatchingCommandPassed'] is False and result['appClassProductionRepeated'] is False,
                'Explicit prior failed APP origin/current bytes differ')
        origin_passed = False
    else:
        require(False,'UNQUALIFIED APP origin mode')
    return dict(source=source,result=result,context=context,closure=closure,app=app,originalAppCommandPassed=origin_passed,currentBytesValidated=False)


def qualify(binding, receipt, read, verify, load_recipe, require, cohort, normalize):
    closed = closed_view(binding,receipt,load_recipe,require,cohort)
    source,p,counts = cohort['source'],cohort['profile'],cohort['counts']
    result,context,closure,app,origin_passed = (closed[key] for key in ('result','context','closure','app','originalAppCommandPassed'))
    for row in closure['phaseFiles']:
        read(row)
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
    require(inventory['selectedMethods'] == source['selectors'] and inventory['selectedMethodCount'] == counts['selectedTotal']
            and inventory['selectedMethodsExecuted'] is False and inventory['registrationQualification'] is None
            and len(inventory['outputs']) == 2, 'Normal Kotlin/Java class inventory is not a runtime/JUnit qualification')
    for output in inventory['outputs']:
        rows = output['files']
        files = {row['relativePath']:{key:row[key] for key in ('bytes','sha256')} for row in rows}
        require(len(files) == len(rows), 'Duplicate TEST class/module output')
        tree(output['path'], files)
    for row in inventory['kotlinModuleFiles']:
        verify(row)
    overlay = cohort['overlay']
    require(app['sourceIdentity']==overlay['sourceIdentity'] and app['appOutput']==overlay['appOutput'], 'Current APP overlay identity differs')
    for root,files in [(app['appDestination'],app['appFiles']),(app['appJavaDestination'],app['appJavaFiles'])]:
        tree(root,files)
    for role in ('actualAppCompileJar','actualAppOwnR','actualAppRuntimeR'):
        verify(app[role])
    runtime_r = normalize(dict(app['actualAppRuntimeR'],kind='jar'))
    compile_jar = normalize(dict(app['actualAppCompileJar'],kind='jar'))
    expected_classes = {}
    for files in (app['appFiles'],app['appJavaFiles'],{row['name']:{key:row[key] for key in ('bytes','sha256')} for row in runtime_r['files']}):
        for name,row in files.items():
            if name.endswith('.class'):
                require(name not in expected_classes or expected_classes[name]==row, 'APP Kotlin/Java/R class collision')
                expected_classes[name]=row
    require({row['name']:{key:row[key] for key in ('bytes','sha256')} for row in compile_jar['files'] if row['name'].endswith('.class')}==expected_classes,
            'APP compile JAR differs from exact Kotlin+normalJava+runtimeR class union')
    module = app['appModuleMetadata']
    require(app['appFiles'][module['name']]=={key:module[key] for key in ('bytes','sha256')}
            and [row for row in compile_jar['files'] if row['name']==module['name']]==[module], 'APP Kotlin/JAR module union differs')
    qa = app['diagnosticBuildConfig']
    require(qa['debug'] is True and qa['readerTiming'] is True and qa['property']=='alldocReaderTiming'
            and qa['propertyValue']=='true', 'Current APP diagnostic profile differs')
    verify(qa['file'])
    for row in app['compilerEvidence'].values():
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
    require(context['UI']['compileJar']==outputs['actualUiCompileJar']
            and context['UI']['module']==outputs['actualUiModuleMetadata'] and context['UI']['ownR']==outputs['actualUiOwnR']
            and context['UI']['role']=='IMMUTABLE_UI_ONLY_NO_OLD_APP_AUTHORITY', 'Independent UI current role differs')
    require(context['APP']['actualCompileJar']==app['actualAppCompileJar'] and context['APP']['actualOwnR']==app['actualAppOwnR']
            and context['APP']['actualRuntimeR']==app['actualAppRuntimeR'] and context['APP']['kotlinDestination']==app['appDestination']
            and context['APP']['javaDestination']==app['appJavaDestination'] and context['APP']['module']==app['appModuleMetadata']
            and context['APP']['sourceOverlay']==p['appSourceOverlay'] and context['APP']['sourceIdentity']==overlay['sourceIdentity']
            and context['APP']['diagnosticBuildConfig']==qa and context['APP']['qaProfile']==dict(debug=True,readerTiming=True,variant='debug'),
            'Closed APP role/source/profile joins differ')
    require(context['UI']['authority']==p['uiAuthority'] and context['UI']['tree']==binding['uiTree']
            and context['UI']['sourceReceipt']==binding['uiSourceReceipt'], 'Independent UI source authority differs')
    require(tuple(context['TEST'][key] for key in ('sourceFiles','sourceBytes','sourceDeclaredTestAnnotations','selectedMethods','selectedAPP','selectedUI','selectedOwners'))
            ==tuple(counts[key] for key in ('sourceFileCount','sourceBytes','sourceTestDeclarations','selectedTotal','appNamespace','uiComponent','ownerCount'))
            and context['TEST']['selectedMethodsExecuted'] is False and context['TEST']['registrationQualification'] is None,
            'Closed TEST source/count scope differs')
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
        require(audits[key]['sourcePins'] == binding['sourcePins'] and audits[key]['expectedOwnedTestAnnotations'] == counts['sourceTestDeclarations']
                and audits[key]['expectedOwnedTestAnnotationsByClass'] == source['expectedOwnedTestAnnotationsByClass']
                and audits[key]['kotlinSources'] == sorted(row['path'] for row in source['kotlinSources'])
                and audits[key]['generatedTestBuildConfig'] == observed['execution']['generatedTestBuildConfig'],
                'Actual TEST source/BuildConfig compiler audit differs')
    require(audits['argumentsAfter'] == audits['kotlin']['arguments'] and context['TEST']['observedConsumerBindings'] == result['observedConsumerBindings']
            and context['TEST']['classInventory'] == result['testClassInventory'], 'Actual TEST context/ENTRY-AFTER arguments differ')
    return dict(qualifiedSourceRoles=dict(cohortProfile=cohort['profilePin'],sourcePins=p['sourcePins'],appOriginMode=p['appOriginMode'],closedResult=binding['compileResult'],appProof=binding['appProof'],uiAuthority=binding['uiAuthority'],currentBytesValidated=True,apkQualified=False,runtimeQualified=False),source=source,result=result,context=context,app=app,observed=observed,audits=audits,outputs=outputs,
        appInputs=app['compilerEvidence']['kotlinInputs'],appOutputs=app['compilerEvidence']['kotlinOutputs'],
        uiInputs=ui_descriptor['compilerEvidence']['uiInputs'],uiOutputs=ui_descriptor['compilerEvidence']['uiOutputs'],
        originalAppCommandPassed=origin_passed,matchingClassCommandPassed=True)
