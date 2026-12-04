"""Fail-closed configured-context comparison. Never runs Gradle or grants a task skip.

Future admitted callers may use compare() with actual typed records. Missing final
CLI/setup semantics are preserved as unknown; matching captured fields is not reuse.
"""
import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import stat

PUBLIC_OPTIONS = (
    'getAllWarningsAsErrors', 'getApiVersion', 'getExtraWarnings', 'getFreeCompilerArgs',
    'getJavaParameters', 'getJvmDefault', 'getJvmTarget', 'getLanguageVersion',
    'getModuleName', 'getNoJdk', 'getOptIn', 'getProgressiveMode', 'getSuppressWarnings', 'getVerbose')
DECORATION = ('getAsDynamicObject', 'getModelIdentityDisplayName', 'getTaskThatOwnsThisObject')
ROOT_ROLES = ('stage', 'uiSource', 'appOutput', 'uiOutput')
SOURCE_CONTEXTS = ('OBSERVE_CURRENT_CBAF_CONTEXT', 'OBSERVE_NEW_0C_FULL_SOURCE_CONTEXT')
BEAN_PATH_FIELDS = ('getDestination', 'getKotlinHome', 'getJdkHome')
BEAN_PATH_LIST_FIELDS = ('getClasspath', 'getFriendPaths', 'getJavaSourceRoots', 'getModulePath')
UNKNOWN = 'UNKNOWN_ZERO_RESULT_ZERO_RELEASE_PARTIAL_GUARDS_AFTER'

def require(ok, message):
    if not ok:
        raise ValueError(message)

class Reader:
    """Read exact receipt/payload pins and retain identity for a later fresh bookend."""
    def __init__(self):
        self.seen = {}

    def raw(self, expected):
        require(set(expected) >= {'path', 'bytes', 'sha256'}, 'Typed file pin required')
        p = Path(expected['path']); a = p.lstat()
        require(p.is_absolute() and stat.S_ISREG(a.st_mode), 'Physical regular file required: '+str(p))
        fd = os.open(p, os.O_RDONLY | os.O_NOFOLLOW)
        try:
            opened = os.fstat(fd); chunks = []
            while True:
                data = os.read(fd, 262144)
                if not data: break
                chunks.append(data)
            z = os.fstat(fd)
        finally:
            os.close(fd)
        n = p.lstat(); keys = ('st_dev','st_ino','st_size','st_mode','st_mtime_ns','st_ctime_ns')
        require(all(getattr(a,k)==getattr(opened,k)==getattr(z,k)==getattr(n,k) for k in keys), 'Read changed: '+str(p))
        data = b''.join(chunks)
        require(len(data)==expected['bytes'] and hashlib.sha256(data).hexdigest()==expected['sha256'], 'Pin differs: '+str(p))
        identity = dict((key,expected[key]) for key in ('path','bytes','sha256'))
        identity.update(device=a.st_dev, inode=a.st_ino, mode=stat.S_IMODE(a.st_mode),
                        mtimeNs=a.st_mtime_ns, ctimeNs=a.st_ctime_ns)
        if str(p) in self.seen: require(self.seen[str(p)]==identity, 'Repeated read differs')
        self.seen[str(p)] = identity
        return data

    def receipt(self, pin):
        return json.loads(self.raw(pin))

    def close_bookend(self):
        before = dict(self.seen)
        for expected in list(before.values()): self.raw(expected)
        require(self.seen==before, 'Fresh byte/identity bookend differs')
        return dict(files=len(before), canonicalSha256=digest(before), matches=True)

def digest(value):
    return hashlib.sha256(json.dumps(value,sort_keys=True,separators=(',',':')).encode()).hexdigest()

class Paths:
    """Only typed path fields enter here. No substring rewrite of flags or bean values."""
    def __init__(self, old, new):
        require(set(new)==set(ROOT_ROLES), 'Exactly four explicitly bound roots required')
        self.old, self.new = old, new
        require(len(set(new.values()))==4, 'Root mapping must be one-to-one')
        for value in list(old.values())+list(new.values()):
            require(isinstance(value,str) and value.startswith('/') and str(Path(value))==value and '..' not in Path(value).parts,
                    'Normalized absolute root required')

    def old_path(self, value):
        if value is None: return None
        require(isinstance(value,str) and value.startswith('/'), 'Typed absolute path required')
        for role in sorted(ROOT_ROLES,key=lambda key:len(self.new[key]),reverse=True):
            prefix = self.new[role]
            if value==prefix or value.startswith(prefix+'/'):
                return self.old[role]+value[len(prefix):]
        return value  # Stable SDK/cache/retained artifact paths must already match exactly.

    def new_path(self, value):
        for role in sorted(ROOT_ROLES,key=lambda key:len(self.old[key]),reverse=True):
            prefix = self.old[role]
            if value==prefix or value.startswith(prefix+'/'):
                return self.new[role]+value[len(prefix):]
        return value

def file_row(value, paths):
    require(isinstance(value,dict) and 'path' in value, 'Typed task file row required')
    result = dict(value)
    for key in ('path','physicalPath'):
        if key in result: result[key] = paths.old_path(result[key])
    # Directory members have relative paths and exact bytes/SHA; never rewritten.
    return result

def verify_task_files(current, reader):
    def verify_row(value):
        require(value['exists'] is True, 'Consumed input is absent')
        require(str(Path(value['path']).resolve(strict=True))==value['physicalPath'], 'Logical/physical input alias differs')
        if value['directory']:
            base=Path(value['physicalPath']);members=set()
            for p in base.rglob('*'):
                require(not p.is_symlink(), 'Aliased consumed input member')
                if p.is_file():members.add(p.relative_to(base).as_posix())
            require(members==set(row['relativePath'] for row in value['files']), 'Consumed directory membership differs')
            for row in value['files']:
                require(not row['relativePath'].startswith('/') and '..' not in Path(row['relativePath']).parts,'Safe input member')
                reader.raw(dict(path=str(base/row['relativePath']),bytes=row['bytes'],sha256=row['sha256']))
        else:
            reader.raw(dict(path=value['physicalPath'],bytes=value['bytes'],sha256=value['sha256']))
    for key in ('kotlinSources','javaSources','orderedTaskLibraries','orderedExistingCompilerDependencies','compilerPluginClasspath'):
        require(isinstance(current[key],list),'Input file list unavailable')
        for row in current[key]:verify_row(row)
    for row in current['resourceSourceRoots']:
        if row['exists']:verify_row(row)

def android_config(value, paths=None):
    require(set(value)=={'namespace','compileSdk','minSdk','targetSdk','abis','buildDirectory','sourceSets'}, 'Explicit Android configuration fields')
    result = dict(value)
    result['buildDirectory'] = {key:value['buildDirectory'][key] for key in ('path','physicalPath')}
    result['sourceSets'] = [dict(row) for row in value['sourceSets']]
    if paths:
        result['buildDirectory'] = {key:paths.old_path(p) for key,p in result['buildDirectory'].items()}
        result['sourceSets'] = [dict(row, java=[paths.old_path(p) for p in row['java']],
            res=[paths.old_path(p) for p in row['res']],manifest=paths.old_path(row['manifest'])) for row in result['sourceSets']]
    return result

def opaque(value, location=''):
    if isinstance(value,dict):
        if 'unavailable' in value or 'unserializedType' in value:
            return [dict(selector=location,value=value)]
        return [item for key,child in value.items() for item in opaque(child,location+'/'+key)]
    if isinstance(value,list):
        return [item for index,child in enumerate(value) for item in opaque(child,location+'/'+str(index))]
    return []

def setup_bean(value, paths):
    result = dict(value)
    for key in BEAN_PATH_FIELDS:
        if key in result and result[key] is not None: result[key] = paths.old_path(result[key])
    for key in BEAN_PATH_LIST_FIELDS:
        if key not in result or result[key] is None: continue
        item = result[key]
        require(isinstance(item,(str,list)), 'Unknown typed path representation: '+key)
        result[key] = [paths.old_path(p) for p in item] if isinstance(item,list) else ':'.join(paths.old_path(p) for p in item.split(':'))
    return result

def setup_list(value, paths):
    require(isinstance(value,list) and all(isinstance(x,str) for x in value),'String setup argument list required')
    result = list(value)
    # The recorded list has a separate -d destination token. No global replacement.
    for index,token in enumerate(value):
        if token=='-d':
            require(index+1<len(value),'Missing setup destination')
            result[index+1]=paths.old_path(value[index+1])
    return result

def unknown_path_options(bean, options, arguments):
    result=[]
    def strings(value,selector):
        if isinstance(value,str):yield selector,value
        elif isinstance(value,dict):
            for key,child in value.items():yield from strings(child,selector+'/'+key)
        elif isinstance(value,list):
            for index,child in enumerate(value):yield from strings(child,selector+'/'+str(index))
    for key,value in bean.items():
        if key in BEAN_PATH_FIELDS+BEAN_PATH_LIST_FIELDS: continue
        for selector,text in strings(value,'bean/'+key):
            if re.search(r'(^|[=,:;\s])/',text):result.append(selector)
    for key,value in options.items():
        for selector,text in strings(value,'publicOptions/'+key):
            if re.search(r'(^|[=,:;\s])/',text):result.append(selector)
    for index,value in enumerate(arguments):
        if index and arguments[index-1]=='-d':continue
        if re.search(r'(^|[=,:;\s])/',value):result.append('setupList/'+str(index))
    return result

def exact_members(base, expected):
    base=Path(base);actual=set()
    require(base.is_dir() and str(base.resolve(strict=True))==str(base),'Physical owned MAIN class directory')
    for p in base.rglob('*'):
        require(not p.is_symlink(),'No aliased owned class subtree')
        if p.is_file():actual.add(p.relative_to(base).as_posix())
    require(actual==set(expected),'Exact owned MAIN class/module membership differs')

def full_source(reader, policy, live):
    pin=live['newFullSourceReceipt'];receipt=reader.receipt(pin)
    source=Path(live['newRoots']['uiSource'])
    require(str(source.resolve(strict=True))==str(source) and source.is_dir(), 'Physical new source directory')
    require(pin['path']==str(source/'VERIFIED_BUILD_INPUTS.json') and receipt['sourceDirectory']==str(source), 'Full receipt/source directory association')
    manifest=reader.receipt(policy['canonicalPostimages']['third_party/native-ui/source.json'])
    layer=reader.receipt(policy['canonicalPostimages']['third_party/native-ui/public-updates/cbafb22/source-layer.json'])
    historical=sorted(name for name,v in manifest['attribution']['files'].items() if v['origin']=='historical-b632')
    current=sorted(set(manifest['attribution']['files'])-set(historical))
    expected=dict(state='VERIFIED_BUILD_INPUTS',buildInputs=1387,attributionInputs=26,allSourceFiles=1441,
        distinctPinnedInputs=len(set(manifest['files'])|set(manifest['notice_sources'])),
        baseCommit='88484a3e5e65c53e693f870ac7452d5ff2d2831c',baseTree='aae849eb4292b878a3728f019b0f8a4772af8c3a',
        publishedCommit=policy['newUiCommit'],publishedTree='46dda1b115350d6d0709c6ae3874a520d87bda97',
        publicUpdateManifestSha256=policy['canonicalPostimages']['third_party/native-ui/public-updates/cbafb22/source-layer.json']['sha256'],
        publishedUpdatePaths=[row['path'] for row in layer['files']],
        sourceProjectionTree=policy['newUiProjection'],sourceProjectionTreeVerified=True,sourceProjectionCommit=None,
        sourcePinSha256=policy['canonicalPostimages']['third_party/native-ui/source.json']['sha256'],
        codePatchSha256='7b6b79f5991154cc132db416206d3af6a06e12835e47526fe18bbd380a19eace',changedCodePaths=69,
        historicalAttributionCommit='b6320a24b117922edf992293c37207d23f2371d1',historicalAttributionPaths=23,
        historicalAttributionFiles=historical,currentPublicAttributionFiles=current,
        attributionHelperSha256=policy['canonicalPostimages']['scripts/native-ui-attribution.py']['sha256'],
        attributionOrigins=manifest['attribution'],metadataFile='VERIFIED_BUILD_INPUTS.json',gitMetadataCopied=False,buildOrRuntimeQualification=False,
        aggregateDestinationCapBytes=33554432,resourceLimitsChanged=False)
    require(len(historical)==23 and len(current)==3 and len(manifest['notice_sources'])==26,'Exact23+3 legal identity')
    require(all(type(receipt.get(key)) is type(value) and digest(receipt.get(key))==digest(value)
                for key,value in expected.items()),'Existing full VERIFIED_BUILD_INPUTS contract differs')
    require(receipt['sourceAllocatedBytesBeforeReceipt']+receipt['retainedAllocatedBytes']<=receipt['aggregateDestinationCapBytes'], 'Receipt source-cap accounting')
    require(len(manifest['files'])==1387 and digest(manifest['files'])==policy['newGlobalMapSha256'], 'Exact1387 global pin map')
    packed=reader.raw(policy['fullVirtualProjection'])
    require(len(packed)<=1048576,'Bounded projection DATA input')
    import io
    with gzip.GzipFile(fileobj=io.BytesIO(packed)) as stream:decoded=stream.read(1048577)
    require(len(decoded)<=1048576,'Bounded complete projection DATA')
    inventory=json.loads(decoded)
    require(inventory['projectionTree']==policy['newUiProjection'] and len(inventory['files'])==1441,'Pinned complete full-map authority')
    actual=set()
    for p in source.rglob('*'):
        require(not p.is_symlink(),'Full source has aliased entries')
        if p.is_file():actual.add(p.relative_to(source).as_posix())
    require(actual==set(inventory['files'])|{'VERIFIED_BUILD_INPUTS.json'},'Exact1441 full source membership plus receipt')
    for name,entry in inventory['files'].items():
        require(not name.startswith('/') and '..' not in Path(name).parts,'Safe full source member')
        p=source/name;s=p.lstat();require(stat.S_ISREG(s.st_mode) and s.st_nlink==1,'Single-link full source member')
        data=reader.raw(dict(path=str(p),bytes=entry['bytes'],sha256=entry['sha256']))
        require(hashlib.sha1(b'blob '+str(len(data)).encode()+b'\0'+data).hexdigest()==entry['blob'],'Full source Git blob differs')
        require(bool(s.st_mode & 0o111)==(entry['mode']=='100755'),'Full source Git executable mode differs')
    return dict(state=receipt['state'],sourceDirectory=str(source),sourceReceipt=pin,fullFiles=1441,buildInputs=1387,legalInputs=26)

def compare_task(old, new, paths):
    require(new['schema']==1 and new['moment']=='AT_DEPENDENCY_COMPLETE_BEFORE_COMPILER_BODY' and
            new['observationKind']=='CONFIGURED_CONTEXT_NOT_COMPILATION_NOT_REUSE', 'Wrong lifecycle observation')
    require(new['scope']==old['scope']=='CURRENT_TASK_SETUP_ARGUMENTS_PRE_SOURCES_CONTRIBUTOR_NOT_FINAL_KOTLIN_CLI', 'Setup scope differs')
    require(set(new['publicOptionProviders'])==set(PUBLIC_OPTIONS),'Exact14 public option providers required')
    expected = {key:old['compilerOptionsGetters'][key] for key in PUBLIC_OPTIONS}
    pairs = {'publicOptionProviders':(expected,new['publicOptionProviders'])}
    for key in ('task','taskType','incremental','compilerExecutionStrategy','nullableLegacyClasspath',
                'nullableLegacyFriendPaths','preSourceEffectiveFreeCompilerArgs','jvmDefaultStable'):
        pairs[key]=(old[key],new[key])  # Free flags and nulls remain exact; never inferred defaults.
    pairs['destination']=(old['destination'],paths.old_path(new['destination']))
    for key in ('kotlinSources','javaSources','orderedTaskLibraries','orderedExistingCompilerDependencies','compilerPluginClasspath'):
        require(isinstance(old[key],list) and isinstance(new[key],list),'Unobserved list: '+key)
        pairs[key]=(old[key],[file_row(row,paths) for row in new[key]])
    pairs['androidConfiguration']=(android_config(old['android']),android_config(new['android'],paths))
    pairs['currentSetupArgumentBean']=(old['currentSetupArgumentBean'],setup_bean(new['currentSetupArgumentBean'],paths))
    pairs['currentSetupArgumentList']=(old['currentSetupArgumentList'],setup_list(new['currentSetupArgumentList'],paths))
    differences=[key for key,(a,b) in pairs.items() if a!=b]
    unknowns=opaque(old['currentSetupArgumentBean'],'oldSetup')+opaque(new['currentSetupArgumentBean'],'newSetup')
    unknowns+=opaque(new['publicOptionProviders'],'publicOptions')
    return dict(task=new['task'],capturedFieldsMatch=not differences,differences=differences,
        comparedFields={key:dict(oldSha256=digest(a),newSha256=digest(b)) for key,(a,b) in pairs.items()},
        opaqueSetupFacts=unknowns,
        unknownPathBearingOptions=unknown_path_options(new['currentSetupArgumentBean'],new['publicOptionProviders'],new['currentSetupArgumentList']),
        oldDecorationHistoricalOnly={key:old['compilerOptionsGetters'][key] for key in DECORATION},
        finalCliObserved=False,temporalBuildDirectorySnapshotUsedAsCurrentGuard=False)

def protected_classdata(reader, outputs):
    for key in ('actualUiCompileJar','actualAppCompileJar','actualUiModuleMetadata','actualUiOwnR','actualAppOwnR','actualAppRuntimeR'):
        reader.raw(outputs[key])
    for key,destination in (('uiFiles',outputs['uiDestination']),('appFiles',outputs['appDestination'])):
        base=Path(destination);exact_members(base,outputs[key])
        for name,pin in outputs[key].items():
            require(not name.startswith('/') and '..' not in Path(name).parts,'Safe relative class path')
            reader.raw(dict(pin,path=str(base/name)))
    for pin in outputs['native4']:reader.raw(pin)
    # No whole mutable APP/UI output directory or KGP incremental-state requirement.

def compare(policy, live, reader):
    require(policy['schema']==live['schema']==1 and live['mode']=='COMPARE_CAPTURED_CONTEXT_NOT_ADMIT_REUSE','Typed policy/live scope')
    require(live['policy']==policy['selfPin'],'Exact policy association')
    require(live['sourceContext'] in SOURCE_CONTEXTS,'Explicit observed source-context authority required')
    require(set(live['newRoots'])==set(ROOT_ROLES),'Finite roots required')
    paths=Paths(policy['oldRoots'],live['newRoots'])
    for pin in policy['canonicalPostimages'].values():reader.raw(pin)
    for pin in policy['sourceEligibility'].values():reader.raw(pin)
    data=reader.receipt(policy['recoveredClassdata'])
    reader.raw(policy['recoveredHelper'])
    helper=runpy.run_path(policy['recoveredHelper']['path'])
    view=helper['recovered_view'](data,reader.receipt,require)
    protected_classdata(reader,view['outputs'])
    java=reader.receipt(policy['oldJavaOutputs'])
    require({x['relativePath']:{k:x[k] for k in ('bytes','sha256')} for x in java['files']}==view['outputs']['appJavaFiles'], 'Old actual Java output map differs')
    exact_members(java['physicalPath'],view['outputs']['appJavaFiles'])
    for name,pin in view['outputs']['appJavaFiles'].items():reader.raw(dict(pin,path=str(Path(java['physicalPath'])/name)))
    scoped=reader.receipt(policy['oldScopedInputs'])
    require(len(scoped['files'])==1492,'Preserved old stage1492')
    for pin in scoped['files']:reader.raw(pin)
    custody=reader.receipt(policy['cacheCustody']);final=reader.receipt(policy['cacheFinalReadback'])
    require(custody['status']=='ACTUAL_EXACT_NEW_DERIVED_CACHE_RETIRED' and
        final['all139LeavesAnd8DirectoriesAbsent'] and custody['criticalByteAndIdentityBookends']['matches'], 'Closed cache authority differs')
    cache_now=[path for path in custody['expectedAbsentRoots'] if os.path.lexists(path)]
    # New TEST/aux files may legitimately grow elsewhere; never compare APP2410 as a perpetual tree.
    gaps=['FINAL_EFFECTIVE_CLI_NOT_CAPTURED_IN_OLD_OR_NEW_PUBLIC_PRE_SOURCES_SETUP',
          'BUILD_PLUGIN_IMPLEMENTATION_IDENTITY_NOT_CAPTURED_IN_OLD_RECORD_BEYOND_PINNED_SCRIPTS_AND_TASK_TYPE',
          'NO_TYPED_RUNTIME_AAR_CLASSES_OR_AGP_RUNTIME_R_D8_INPUT_MAPPING',
          'NO_REVIEWED_PRODUCER_SKIP_OR_PACKAGING_ADAPTER']
    if cache_now:gaps.append('CACHE_STATE_REGENERATED_REQUIRES_NEW_TYPED_TRANSITION_NOT_OLD_ABSENCE_ASSUMPTION')
    new_source=None
    if live['sourceContext']=='OBSERVE_CURRENT_CBAF_CONTEXT':
        require(live['newRoots']==policy['oldRoots'] and live['newFullSourceReceipt'] is None,
                'Retained cbaf observation must keep the old private roots and cannot claim a new0c receipt')
        for pin in policy['retainedCbafConsumer'].values():reader.raw(pin)
        observed_ui_commit=data['compiledCohort']['uiCommit']
    else:
        observed_ui_commit=None
        if live['newFullSourceReceipt'] is None:gaps.append('NEW_0C_FULL_SOURCE_RECEIPT_UNBOUND_FOR_NEW_SOURCE_ROUTE')
        else:
            new_source=full_source(reader,policy,live)
            observed_ui_commit=policy['newUiCommit']
    comparisons={};unobserved=[]
    for role in ('UI','APP'):
        old=reader.receipt(policy['oldAudits'][role]);observation=live['observations'].get(role)
        if observation is None:unobserved.append(role);continue
        graph=reader.receipt(observation['graph']);current=reader.receipt(observation['context'])
        invocation=reader.receipt(observation['liveInputs'])
        require(invocation['observerSource']==policy['observerSource'], 'Exact observer source required')
        require(invocation['policy']==live['policy'],'Observer/policy association differs')
        reader.raw(invocation['observerSource'])
        require(graph['moment']=='GRAPH_READY_BEFORE_DEPENDENCY_TASKS' and graph['fullInputs']=='DEFERRED' and
            graph['sourceContext']==current['sourceContext']==invocation['sourceContext']==live['sourceContext'] and
            graph['task']==current['task']==old['task']==invocation['selectedTask'] and
            graph['stage']==live['newRoots']['stage']==invocation['stage'] and graph['tasks']==invocation['allowedTaskPaths'], 'Declarative graph/current task join')
        attribution=observation.get('executionAttribution')
        if attribution is None:gaps.append(role+':ACTUAL_OBSERVER_EXECUTION_ATTRIBUTION_UNBOUND')
        else:
            actual=reader.receipt(attribution)
            require(actual['scope']=='DEPENDENCY_COMPLETE_OBSERVER_STOP_BEFORE_COMPILER' and
                actual['exitCode']==1 and actual['observerSource']==policy['observerSource'] and
                actual['liveInputs']==observation['liveInputs'] and actual['graph']==observation['graph'] and
                actual['context']==observation['context'] and actual['compilerTaskSucceeded'] is False,
                'Observer stop attribution cannot be a Gradle/compile success')
        verify_task_files(current,reader)
        comparisons[role]=compare_task(old,current,paths)
        if role=='UI':
            source_map={}
            for directory in current['resourceSourceRoots']:
                for item in directory.get('files',[]):
                    physical=Path(directory['physicalPath'])/item['relativePath']
                    rel=physical.relative_to(Path(live['newRoots']['uiSource'])).as_posix()
                    require(rel not in source_map,'Duplicate configured resource')
                    source_map[rel]={key:item[key] for key in ('bytes','sha256')}
            require(source_map==policy['staticUiResourceMap315'],'Exact actual configured315 resources required')
    for item in policy['configurationInputs']:
        if item.get('absent'):
            require(not os.path.lexists(paths.new_path(item['path'])),'Configured absence changed')
        else:reader.raw(dict(item,path=paths.new_path(item['path'])))
    if unobserved:gaps.append('UNOBSERVED_TASKS:'+','.join(unobserved))
    for role,item in comparisons.items():
        if item['differences']:gaps.append(role+':CAPTURED_CONTEXT_MISMATCH')
        if item['opaqueSetupFacts']:gaps.append(role+':OPAQUE_SETUP_VALUES_NOT_SEMANTIC_EQUALITY')
        if item['unknownPathBearingOptions']:gaps.append(role+':UNKNOWN_PATH_BEARING_OPTION')
    return dict(status='CONFIGURED_REUSE_NOT_QUALIFIED',kind='CAPTURED_CONTEXT_PROVENANCE_ONLY',
        comparisons=comparisons,requiredFurtherProof=gaps,oldProducer=view['state'],oldQualification=view['qualification'],
        newFullSourceValidation=new_source,
        observedSourceContext=live['sourceContext'],observedUiCommit=observed_ui_commit,
        target0cFullReceiptUnobserved=live['newFullSourceReceipt'] is None,
        target0cFullReceiptRequiredForRetainedCbafObservation=False,
        oldUiCommit=data['compiledCohort']['uiCommit'],newCanonicalUiCommit=policy['newUiCommit'],
        actualOldUiCompileJar=view['outputs']['actualUiCompileJar'],actualOldAppCompileJar=view['outputs']['actualAppCompileJar'],
        cacheAuthority=policy['cacheCustody'],cacheBaselineIsHistoricalReferenceNotCurrentWholeTree=True,
        runtimeDexInputQualified=False,producerRelabeled=False,reuseAdmitted=False,skipAdmitted=False,executionAdmitted=False,
        fallback='REFUSE automatic compiler/packaging. If reuse proof cannot close, request a separately admitted ordinary compilation with its real dependency/resource budget.',
        freshProtectedBookend=reader.close_bookend())

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--policy',required=True);parser.add_argument('--live-inputs',required=True)
    parser.add_argument('--result',required=True)
    args=parser.parse_args();reader=Reader()
    policy_path=Path(args.policy);raw=policy_path.read_bytes()
    pin=dict(path=str(policy_path),bytes=len(raw),sha256=hashlib.sha256(raw).hexdigest())
    policy=reader.receipt(pin);policy['selfPin']=pin
    live=json.loads(Path(args.live_inputs).read_bytes())
    result=compare(policy,live,reader)
    p=Path(args.result)
    with p.open('x') as stream:
        json.dump(result,stream,indent=2,sort_keys=True);stream.write('\n');stream.flush();os.fsync(stream.fileno())
    return 2  # A provenance result is not reuse admission or compiler success.

if __name__=='__main__':
    raise SystemExit(main())
