"""Current ordinary K2 provenance adapter. No import-time IO or execution."""
import os
from pathlib import Path


def ordinary_argv(role, binding, manifest, accepted, actual, app_binding, need):
    """Allow only private phase paths and the exact bound current APP directory."""
    wanted=list(accepted['compilerArgv']); old_phase=Path(accepted['cwd'])
    phase=Path(actual['cwd']); root=Path(binding['classesRoot'])
    need(phase.is_absolute() and root==phase/'classes', 'Ordinary physical classes root differs')
    need(actual['executionKind']==binding['executionKind'], 'Actual argv execution kind differs')
    source_key='acceptedCommand' if role=='APP' else 'acceptedSourceCommand'
    council_key='sourceCouncil' if role=='APP' else 'featureSourceCouncil'
    need(actual[source_key]==binding['sourceCommand'] and
         actual[council_key]==binding['featureSourceCouncil'], 'Actual/source command provenance differs')
    for flag,value in (('-jvm-target','17'),('-module-name',manifest['normalModuleName'])):
        need(wanted.count(flag)==1 and wanted[wanted.index(flag)+1]==value, 'K2 target/module option differs')
    need(manifest['compilerVersion']=='2.4.21' and manifest['compilerMainClass']=='org.jetbrains.kotlin.cli.jvm.K2JVMCompiler'
         and manifest['compilerPlugins']==[] and wanted[0]==manifest['javaExecutable']['path'],
         'Exact Kotlin compiler/runtime/plugin roles differ')
    need(wanted.count('-cp')==1 and wanted[wanted.index('-cp')+1]==os.pathsep.join(
         row['path'] for row in manifest['orderedCompilerBootstrapClasspath']), 'Compiler bootstrap classpath differs')
    need(manifest['compilerMainClass'] in wanted and wanted.count('-classpath')==1 and
         wanted[wanted.index('-classpath')+1]==os.pathsep.join(manifest['orderedCompileClasspath']),
         'Recorded ordinary compile classpath differs')
    need(wanted.count('-d')==1 and wanted[wanted.index('-d')+1]==str(old_phase/'classes'), 'Accepted output option differs')
    for index,value in enumerate(wanted):
        for prefix,tail in (('-Djava.io.tmpdir=','tmp'),('-Duser.home=','home'),('-XX:ErrorFile=','hs_err_pid%p.log')):
            if value==prefix+str(old_phase/tail):wanted[index]=prefix+str(phase/tail)
    wanted[wanted.index('-d')+1]=str(root)
    if role=='TEST':
        expected_app=manifest['appProducer']['classesRoot']; current_app=app_binding['classesRoot']
        cp=list(manifest['orderedCompileClasspath'])
        need(cp and cp[0]==expected_app and cp.count(expected_app)==1, 'Recorded TEST APP classpath role differs')
        cp[0]=current_app;wanted[wanted.index('-classpath')+1]=os.pathsep.join(cp)
        old_friends=manifest['orderedFriends']
        need(old_friends==[expected_app,manifest['newUiJar']['path']], 'Recorded APP/raw UI friend order differs')
        flag='-Xfriend-paths='+','.join(old_friends)
        need(wanted.count(flag)==1, 'Exact TEST friend option required')
        wanted[wanted.index(flag)]='-Xfriend-paths='+','.join([current_app,manifest['newUiJar']['path']])
        sources=manifest['reusedTestJavaSources']+manifest['kotlinSources']
        need(actual['fullAppBinding']==binding['fullAppBinding'], 'Actual TEST argv binds foreign APP')
    else:
        need(manifest['normalFriends']==[] and not any(x.startswith('-Xfriend-paths=') for x in wanted),
             'APP compiler has an unexpected friend')
        sources=manifest['canonicalKotlinSources']+[manifest['generatedBuildConfigJava']]
    need(accepted['compilerArgv'][-len(sources):]==[row['path'] for row in sources], 'Whole source contributor order differs')
    need(actual['argv']==wanted, 'Actual command differs beyond exact ordinary path/APP rebasing')
    changes=[dict(index=i,accepted=a,actual=z) for i,(a,z) in enumerate(zip(accepted['compilerArgv'],wanted,strict=True)) if a!=z]
    need(actual['privatePathChangesOnly' if role=='APP' else 'pathChangesOnly']==changes,
         'Literal actual command change ledger differs')
    need(actual['ordinaryEnvironmentOverrides']==dict(HOME=str(phase/'home'),TMPDIR=str(phase/'tmp'),LANG='C.UTF-8',LC_ALL='C.UTF-8'),
         'Actual ordinary private environment differs')
    # This is the observed clean command contract, not a new JVM memory policy.
    need(actual['inheritedJavaOptionNames']==[], 'Unrecorded effective JVM options cannot prove this exact command')
    need(actual['noWrapperPassClaim' if role=='APP' else 'wrapperPassClaim'] is (role=='APP'),
         'Actual ordinary command mislabeled as a wrapper pass')
    return wanted


def test_counts(manifest, command, need, identity, generated_source):
    """Counts and owner sets derive from full Source, never from a cohort default."""
    kotlin=manifest['kotlinSources'];java=manifest['reusedTestJavaSources']
    selection=manifest['selection'];selected=selection['selectedMethods'];declared=selection['declarations']
    by_path={row['path']:identity(row) for row in kotlin};physical=set();owners=set()
    need(len(by_path)==len(kotlin) and selected and len(selected)==len(set(selected)), 'Duplicate/empty TEST sources or selectors')
    for row in declared:
        selector=row['selector'];owner,sep,method=selector.partition('#')
        need(owner and sep and method and '#' not in method and selector not in physical and
             by_path.get(row['source']['path'])==identity(row['source']) and type(row['line']) is int and row['line']>0 and
             row['selected'] is (selector in selected), 'Physical TEST declaration/source/selection differs')
        physical.add(selector);owners.add(owner.replace('.','/')+'.class')
    need(set(selected)<=physical, 'Selected method absent from full physical Source declarations')
    selected_ui=sum(s.startswith('smallthingz.ui.') for s in selected)
    # Physical-source count excludes only the explicitly recorded generated Java contributor.
    generated=sum(identity(row)==identity(generated_source) for row in java)
    need(generated==1, 'Explicit generated Java profile must name one recorded contributor')
    counts=dict(kotlinSourceCount=len(kotlin),javaContributors=len(java),k2ContributorCount=len(kotlin)+len(java),
                sourceFileCount=len(kotlin)+len(java)-generated,selected=len(selected),selectedAPP=len(selected)-selected_ui,
                selectedUI=selected_ui,physicalTestDeclarations=len(physical),unselected=len(physical-set(selected)))
    need(command['k2Contributors']==counts['k2ContributorCount'] and command['counts']==dict(
         sourceFiles=counts['sourceFileCount'],kotlinFiles=len(kotlin),javaFiles=len(java)-generated,
         sourceBytes=sum(row['bytes'] for row in kotlin)+sum(row['bytes'] for row in java if identity(row)!=identity(generated_source)),physicalTestDeclarations=len(physical),
         unselected=counts['unselected'],selected=len(selected),selectedAPP=counts['selectedAPP'],selectedUI=selected_ui),
         'Source-derived counts differ from reviewed TEST command')
    return counts,selected,declared,owners


def qualify(c,item,role,producer,actual_sources,*,read,need,identity,safe_name):
    need(role in ('APP','TEST'), 'Ordinary K2 role required')
    b=read(producer['binding']);kind='ORDINARY_FULL_CANONICAL_K2_'+role
    need(b['kind']==kind+'_ACTUAL_BINDING' and b['executionKind']==kind and
         b['ordinaryRecipeWrapperOrBudgetPass'] is False, 'Current ordinary binding only; no historical/wrapper alias')
    closure=read(b['originalClosure']);tool=read(b['actualToolCollection'])
    start=read(b['actualStart']);process=read(b['actualProcess']);result=read(b['result'])
    terminal=read(b['terminal']);release=read(b['release']);manifest=read(b['sourceInputs'])
    accepted=read(b['sourceCommand']);actual=read(b['actualCommand']);seal=read(b['sourcePins']);council=read(b['featureSourceCouncil'])
    council_field='sourceCouncil' if role=='APP' else 'featureSourceCouncil'
    for key,closed_key in (('actualToolCollection','toolResult'),('actualCommand','actualCommand'),('actualStart','start'),('actualProcess','process'),
        ('sourcePins','sourcePins'),('sourceInputs','sourceInputs'),('sourceSnapshot','sourceSnapshot'),('sourceCommand','sourceCommand'),
        ('featureSourceCouncil',council_field),('result','result'),('terminal','terminal'),('release','release')):
        need(b[key]==closure[closed_key], 'Ordinary binding/closure physical pin differs: '+key)
    need(closure['status']=='ORIGINAL_'+kind+'_CLOSED0' and closure['executionKind']==kind and closure['errors']==[]
         and result['status']==kind+'_COMPILED' and result['executionKind']==kind and result['errors']==[],
         'Original ordinary compile did not close successfully')
    execution=closure['originalExecution'];op=execution['operatorPid'];compiler=execution['compilerPid']
    need(type(op) is int and op>0 and type(compiler) is int and compiler>0 and op!=compiler and
         execution['bothProcessesAbsent'] is True and execution['observedExitCode']==0 and
         b['compilerExitCode']==b['actualToolExitCode']==closure['compilerExitCode']==closure['actualToolExitCode']==0,
         'Original actual tool/compiler exit or identity differs')
    need(tool['status']=='ORIGINAL_ORDINARY_K2_'+role+'_TOOL_CLOSED0' and tool['exitCode']==0 and
         tool['originalChunkId']==execution['initialToolChunk'] and tool['originalSessionId']==execution['sessionId'] and
         tool['finalCollectChunkId']==execution['finalCollectChunk'] and type(execution['sessionId']) is int and execution['sessionId']>0,
         'Original collected tool attempt differs')
    for record in (tool,result,terminal,release,process):
        need(record['operatorPid']==op and record['compilerPid']==compiler, 'Original operator/compiler PID join differs')
    need(start['operatorPid']==op and process['actualCommand' if role=='TEST' else 'command']==b['actualCommand'],
         'Original START/PROCESS identity differs')
    for record in (terminal,release,tool):need(record['result']==b['result'], 'Result/terminal/release/collection join differs')
    need(tool['terminal']==b['terminal'] and tool['release']==b['release'] and terminal['release']==b['release'] and
         terminal['status']=='CLOSED0' and terminal['exitCode']==terminal['compilerExitCode']==release['compilerExitCode']==result['compilerExitCode']==0 and
         terminal['errors']==[] and terminal['lockReleased'] is True and terminal['fdClosed'] is True and
         release['released'] is True and release['fdClosed'] is True and closure['released'] is True and closure['fdClosed'] is True,
         'Ordinary compiler/terminal/actual release differs')
    for key in ('sourcePins','sourceInputs','sourceSnapshot'):
        need(start[key]==result[key]==b[key], 'Actual Source identity differs: '+key)
    need(start[council_field]==result[council_field]==b['featureSourceCouncil'] and
         result['start' if role=='APP' else 'actualStart']==b['actualStart'] and result['actualCommand']==b['actualCommand'] and
         start['command' if role=='APP' else 'actualCommand']==b['actualCommand'], 'Actual command/Source council join differs')
    need(council['decision'] in ('ACCEPT','ACCEPT_SOURCE_ONLY') and council['command']==b['sourceCommand'] and
         council['intake']==b['sourceInputs'] and council['sourceManifest']==b['sourcePins'] and
         council['sourceSnapshot']==b['sourceSnapshot'] and b['sourceInputs'] in seal['files'] and b['sourceCommand'] in seal['files'],
         'Feature Source provenance differs; it is not a wrapper execution/finance pass')
    for key in ('wrapperPassClaim','normalGradleProducer','testsExecuted','apkProduced','runtimeQualified'):
        need(result[key] is False, 'Ordinary compilation falsely grants downstream credit: '+key)
    need(closure['historicalFrozenWrapperPassClaim'] is False and closure['normalGradleProducer'] is False,
         'Ordinary outside closure falsely grants wrapper/Gradle credit')
    need(b['sourceAndDependencyBookendsMatch'] is True and result['sourceAndDependencyBookendsMatch'] is True and
         closure['sourceAndDependencyBookendsMatch'] is True and len(start['sourceAndDependencyBookends'])==closure['bookendCount'],
         'Ordinary Source/dependency bookends did not match')
    snapshot=read(b['sourceSnapshot']);generation=manifest['openOomAdoption']
    need(generation['snapshot']==b['sourceSnapshot'] and snapshot['adoption']==generation['result'] and
         snapshot['adoptionTerminal']==generation['terminal'] and snapshot['adoptionRelease']==generation['release'],
         'Actual adopted Source generation differs; no AAPT/resource producer claim')
    app_binding=None
    if role=='APP':
        sources=manifest['canonicalKotlinSources'];java_sources=[manifest['generatedBuildConfigJava']]
        need(snapshot['appSources']==sources and b['sourceCount']==result['sourceCount']==closure['sourceCount']==len(sources) and
             b['sourceBytes']==result['sourceBytes']==closure['sourceBytes']==sum(row['bytes'] for row in sources), 'Ordinary APP whole Source differs')
        java_root=Path(manifest['javaOnlyClassesRoot']);java_files=manifest['javaOnlyClasses']
        need(manifest['generatedBuildConfigValues']['DEBUG'] is True and manifest['generatedBuildConfigValues']['READER_TIMING'] is True,
             'Current QA generated Java Source profile differs')
        selected=declared=None;owners=set(manifest['expectedOutputOwners'])
    else:
        need(producer['appBinding']==b['fullAppBinding']==c['roles']['APP']['producer']['binding'] and
             result['fullAppBinding']==closure['fullAppBinding']==start['fullAppBinding']==process['fullAppBinding']==b['fullAppBinding'],
             'Ordinary TEST binds a foreign APP operation')
        app_binding=read(b['fullAppBinding']);app_manifest=read(app_binding['sourceInputs'])
        need(app_binding['classesRoot']==c['roles']['APP']['destination'] and app_binding['outputFiles']==c['roles']['APP']['files'] and
             manifest['reusedAppJavaOnlyClasses']==app_manifest['javaOnlyClasses'], 'TEST APP directory/Java roles differ')
        sources=manifest['kotlinSources'];java_sources=manifest['reusedTestJavaSources']
        need(snapshot['testKotlinSources']==sources and snapshot['testJavaSources']==java_sources,
             'Current TEST Source generation differs')
        need(b['selectionAuthority']==dict(record=b['sourceInputs'],pointer='/selection') and
             b['sourceRowsAuthority']==dict(record=b['sourceInputs'],kotlinPointer='/kotlinSources',javaPointer='/reusedTestJavaSources'),
             'TEST selection/source authorities differ')
        java_profile=read(manifest['testJavaProfile'])
        counts,selected,declared,owners=test_counts(manifest,accepted,need,identity,java_profile['file'])
        need(b['counts']==result['counts']==closure['counts']==counts and
             all(b[key]==result[key]==counts[key] for key in ('kotlinSourceCount','javaContributors','k2ContributorCount','sourceFileCount')),
             'Actual ordinary TEST Source-derived counts differ')
        java_root=Path(manifest['reusedTestJavaOnlyClassesRoot']);java_files=manifest['reusedTestJavaOnlyClasses']
        need(result['actualJavaProducer'] is False and closure['actualJavaProducer'] is False, 'Reused Java is not a new Javac producer')
    contributing=sources if role=='APP' else sources+java_sources
    need(item['sourceRows']==contributing and {x['path']:identity(x) for x in actual_sources}=={x['path']:identity(x) for x in contributing},
         'Cohort whole contributor rows differ from actual ordinary Source')
    bookends={row['path']:identity(row) for row in start['sourceAndDependencyBookends']}
    need(all(bookends.get(row['path'])==identity(row) for row in sources+java_sources), 'Source contributor absent from actual bookends')
    need({Path(row['path']).relative_to(java_root).as_posix():identity(row) for row in java_files}==
         {safe_name(name):identity(row) for name,row in item['javaFiles'].items()}, 'Current Java read-only class role differs')
    need(b['qualifiedUiJar']==result['qualifiedUiJar']==closure['qualifiedUiJar']==c['outputRoles']['actualUiCompileJar']==
         manifest['uiCompileJar' if role=='APP' else 'newUiJar'], 'Ordinary compile UI role differs')
    ordinary_argv(role,b,manifest,accepted,actual,app_binding,need)
    output=result['output'];files=item['files'];root=Path(item['destination']);module=manifest['expectedModule']
    need(result['moduleName']==closure['moduleName']==manifest['normalModuleName'],
         'Actual ordinary module name differs from compiler Source')
    need(root.is_absolute() and str(root)==b['classesRoot']==output['classesRoot']==closure['classesRoot'] and
         files==b['outputFiles']==output['files'] and len(files)==output['count']==closure['outputFileInventory']['count'] and
         closure['outputFileInventory']['record']==b['result'] and closure['outputFileInventory']['jsonPointer']=='/output/files' and
         output['module']==b['module']==closure['module']==item['module']['file']==files[module] and item['module']['name']==module,
         'Actual complete module/directory inventory differs')
    need(output['classFiles']==closure['classFiles']==sum(n.endswith('.class') for n in files) and
         output['logicalBytes']==closure['outputLogicalBytes']==sum(x['bytes'] for x in files.values()) and
         owners|set(manifest['expectedOutputOwners' if role=='APP' else 'expectedOwners']) <= files.keys() and
         all((name.endswith('.class') or name==module) and row['bytes']>0 and str(root/safe_name(name))==row['path']
             for name,row in files.items()) and not(files.keys()&item['javaFiles'].keys()), 'Whole class owners/file paths differ')
    # Class bodies are verified by the enclosing maintained qualifier. This walk
    # checks only that the current directory has no unlisted/aliased member.
    observed=set()
    for path in root.rglob('*'):
        need(not path.is_symlink(), 'Aliased current ordinary output')
        if path.is_file():observed.add(path.relative_to(root).as_posix())
    need(observed==set(files), 'Current complete ordinary directory membership differs')
    return manifest,selected,declared
