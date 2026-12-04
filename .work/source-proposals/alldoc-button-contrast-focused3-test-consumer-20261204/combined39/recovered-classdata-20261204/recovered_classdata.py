"""Receipt-only RECOVERED_CLASSDATA view. No CLI, artifact reader or execution."""
KIND = 'RECOVERED_CLASSDATA'
UNKNOWN = 'UNKNOWN_ZERO_RESULT_ZERO_RELEASE_PARTIAL_GUARDS_AFTER'
STATUS = 'EXISTING_CLASS_DATA_VERIFIED_AFTER_GRADLE_EXIT_1_POST_REPORT_ENOSPC'


def recovered_view(data, receipt, require):
    require(data['kind'] == KIND, 'Explicit recovered class-data tag required')
    result = receipt(data['rootResult'])
    provenance = receipt(data['classProvenance'])
    outputs = receipt(data['outputByteProof'])
    fresh = receipt(data['freshGuardClosure'])
    terminal = receipt(data['proofTerminal'])
    released = receipt(data['release'])
    flags = dict(gradlePassed=False, gradleExitCode=1, sourceBuildPassed=False,
                 originalClosure=UNKNOWN, apkQualified=False, sdkQualified=False,
                 runtimeVerified=False, nativeRebuilt=False)
    require(data['qualification'] == flags and result['status'] == STATUS and
            all(result[key] == value for key, value in flags.items()), 'Recovered failure facts differ')
    require(result['classProvenance'] == data['classProvenance'] and
            result['outputByteProof'] == provenance['outputByteProof'] == data['outputByteProof'] and
            result['freshGuardClosure'] == data['freshGuardClosure'], 'Root result/provenance/output joins differ')
    require(all(provenance[key] == flags[key] for key in flags if key not in ('sourceBuildPassed', 'originalClosure')) and
            fresh['matchesFreshBefore'] is True and fresh['noParentPhaseWrites'] is True and
            fresh['originalCompileClosureStillUnknown'] is True, 'Recovered fresh data closure differs')
    require(released['released'] is True and released['result'] == data['rootResult'] and
            released['scope'] == 'NEW_READ_ONLY_DATA_WINDOW_NOT_ORIGINAL_GRADLE_RELEASE' and
            terminal['exitCode'] == 0 and terminal['result'] == data['rootResult'] and
            terminal['freshGuardAfter'] == data['freshGuardClosure'] and terminal['newDataWindowRelease'] == data['release'] and
            terminal['scope'] == 'READ_ONLY_EXISTING_CLASS_DATA_PROOF_NOT_GRADLE_BUILD_PASS' and
            terminal['originalGradleExecution']['exitCode'] == 1 and
            terminal['originalGradleExecution']['originalClosure'] == UNKNOWN and terminal['gradlePassed'] is False,
            'Proof-only terminal/release cannot replace the original failed build')
    facts = result['executionFacts']
    original = receipt(provenance['actualTerminal'])
    require(facts['actualTerminal'] == provenance['actualTerminal'] and original['exitCode'] == 1 and
            facts['gradleExitCode'] == 1 and facts['gradlePassed'] is False and facts['originalClosure'] == UNKNOWN and
            facts['actionableSummary'] == '79 actionable tasks: 79 executed' and
            all(lines == ['> Task ' + task] for task, lines in facts['requiredTaskLines'].items()) and
            len(facts['requiredTaskLines']) == 6, 'Original execution facts differ')
    guarded = fresh['state']['originalPhaseFiles']
    require(provenance['actualTerminal'] in guarded and
            all(row in guarded for row in facts['originalPartials']) and
            [row['bytes'] for row in facts['originalPartials'][:2]] == [0, 0], 'Original unknown/partial closure evidence differs')
    for key in ('parentSource', 'parentBindings', 'parentCouncil'):
        require(provenance[key] == data[key], 'Parent receipt differs: ' + key)
    source, bindings, council = (receipt(data[key]) for key in ('parentSource', 'parentBindings', 'parentCouncil'))
    cohort = data['compiledCohort']
    require(cohort == dict(appCommit='9aac9002bf694bea50b103fb5ba82dd96a100ca5',
            appTree='1c88daa8211abb911ee8309d5dae895e6d662cbe', uiCommit='cbafb22be7ea37ac2d81f6ab1d181abdd85a8b51',
            uiProjection='072c2d17dedabdf44f87952604f58e0bd1265538') and
            source['projectCommit'] == bindings['projectCommit'] == cohort['appCommit'] and
            source['projectTree'] == bindings['projectTree'] == cohort['appTree'] and
            source['uiProjectionTree'] == bindings['uiTree'] == cohort['uiProjection'] and
            source['actualSourceReceipt'] == bindings['actualUiSourceReceipt'] and
            source['bundle']['BINDINGS.json'] == data['parentBindings'] and
            council['decision'] == 'ACCEPT' and not council['unresolvedConcreteFindings'] and
            council['sourceManifest'] == data['parentSource'], 'Compiled source cohort differs')
    qualified_ui = receipt(bindings['actualUiSourceReceipt'])
    require(qualified_ui['publishedCommit'] == cohort['uiCommit'] and
            qualified_ui['sourceProjectionTree'] == cohort['uiProjection'], 'Compiled UI source identity differs')
    compiler = data['compilerEvidence']
    require(all(row in guarded for row in compiler.values()), 'Compiler evidence is outside fresh guarded original phase')
    ui_inputs, ui_outputs = receipt(compiler['uiInputs']), receipt(compiler['uiOutputs'])
    app_inputs, app_outputs = receipt(compiler['appInputs']), receipt(compiler['appOutputs'])
    fields = ['actualUiCompileJar', 'actualUiModuleMetadata', 'actualAppCompileJar', 'actualUiOwnR',
              'actualAppOwnR', 'actualAppRuntimeR', 'uiDestination', 'appDestination']
    require(data['outputRoleFields'] == fields and all(outputs[key] is not None for key in fields) and
            outputs['apk'] is None and outputs['test'] is None and outputs['runtime'] is None and
            all(provenance[key] == outputs[key] for key in ('actualUiCompileJar', 'actualUiModuleMetadata', 'actualAppCompileJar')) and
            ui_inputs['destination'] == ui_outputs['physicalPath'] == outputs['uiDestination'] and
            app_inputs['destination'] == app_outputs['physicalPath'] == outputs['appDestination'], 'Recovered output roles differ')
    require(all(set(outputs[key]) == {'path', 'bytes', 'sha256'} for key in fields[:6]) and
            all(isinstance(outputs[key], str) for key in fields[6:]), 'Recovered eight-role types differ')
    for raw, inventory in ((ui_outputs, outputs['uiFiles']), (app_outputs, outputs['appFiles'])):
        require({row['relativePath']: {key: row[key] for key in ('bytes', 'sha256')} for row in raw['files']} == inventory,
                'Recovered raw output inventory differs from byte proof')
    module = 'META-INF/native-ui.kotlin_module'
    button = 'smallthingz/ui/components/NativeMaterialButtonView.class'
    require(module in outputs['uiFiles'] and button in outputs['uiFiles'] and
            outputs['actualUiModuleMetadata']['path'] == outputs['uiDestination'] + '/' + module and
            all(outputs['actualUiModuleMetadata'][key] == outputs['uiFiles'][module][key] for key in ('bytes', 'sha256')) and
            len(ui_inputs['kotlinSources']) == 420 and not ui_inputs['javaSources'], 'Recovered UI420 module/class data differs')
    return dict(state=KIND, qualification=flags, projectCommit=cohort['appCommit'], projectTree=cohort['appTree'],
                actualUiSourceReceipt=bindings['actualUiSourceReceipt'], actualUiSourceQualification=bindings['uiSourceQualification'],
                actualAppCompilerInputs=compiler['appInputs'], actualAppCompilerOutputs=compiler['appOutputs'],
                actualUiCompilerInputs=compiler['uiInputs'], actualUiCompilerOutputs=compiler['uiOutputs'],
                outputByteProof=data['outputByteProof'], outputs=outputs, uiOutputs=ui_outputs,
                inheritedOutputScope=outputs['scope'])
