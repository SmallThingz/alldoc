"""Exact operation inputs and protected-byte closure; no JVM entry in this module."""
import hashlib
import json
import os
from pathlib import Path
import runpy
import stat

HERE = Path(__file__).resolve().parent
ROOT = Path('/workspace/alldoc')

def require(ok, message):
    if not ok: raise RuntimeError(message)

def pin(path):
    path=Path(path)
    require(path.is_absolute() and path.resolve(strict=True)==path and path.is_file(),'Physical regular file required: '+str(path))
    with path.open('rb') as stream:
        a=os.fstat(stream.fileno());digest=hashlib.file_digest(stream,'sha256').hexdigest();z=os.fstat(stream.fileno())
    n=path.stat();keys=('st_dev','st_ino','st_size','st_mtime_ns','st_ctime_ns')
    require(all(getattr(a,k)==getattr(z,k)==getattr(n,k) for k in keys),'Changed while hashing: '+str(path))
    return dict(path=str(path),bytes=a.st_size,sha256=digest)

def verify(expected):
    actual=pin(expected['path'])
    require(actual=={k:expected[k] for k in ('path','bytes','sha256')},'Pin differs: '+expected['path'])
    return actual

def read(expected):
    verify(expected);p=Path(expected['path']);data=p.read_bytes()
    require(len(data)<=4194304 and len(data)==expected['bytes'] and hashlib.sha256(data).hexdigest()==expected['sha256'],'Exact JSON buffer required')
    return json.loads(data)

def emit(phase,name,value):
    target=phase/name;temp=phase/('.'+name+'.partial')
    require(not os.path.lexists(target) and not os.path.lexists(temp),'Receipt already present: '+name)
    with temp.open('xb') as stream:
        stream.write((json.dumps(value,indent=2,sort_keys=True)+'\n').encode());stream.flush();os.fsync(stream.fileno())
    os.rename(temp,target)
    fd=os.open(phase,os.O_RDONLY|os.O_DIRECTORY)
    try:os.fsync(fd)
    finally:os.close(fd)
    return pin(target)

def approval(args):
    source=read(dict(path=str(HERE/'SOURCE-PINS.json'),bytes=(HERE/'SOURCE-PINS.json').stat().st_size,sha256=args.source_sha256))
    council=read(dict(path=str(args.acceptance),bytes=args.acceptance.stat().st_size,sha256=args.acceptance_sha256))
    require(council['decision']=='ACCEPT' and council['scope']==source['scope'] and
            council['sourcePins']==pin(HERE/'SOURCE-PINS.json'),'Exact operational code council required')
    for name,expected in source['bundle'].items():
        verify(expected);require(council['sha256'][name]==expected['sha256'],'Council bundle mismatch: '+name)
    return read(source['bundle']['BINDINGS.json']),pin(args.acceptance)

def resource(args,b):
    record=dict(path=str(args.resource_admission),bytes=args.resource_admission.stat().st_size,sha256=args.resource_sha256)
    data=read(record)
    require(data['schema']==1 and data['mode']=='observe-current-cbaf-ui' and data['phase']==b['phase'] and
            data['bindings']==pin(HERE/'BINDINGS.json'),'Fresh phase/binding resource association')
    budgets=data['minimumAvailableBytes']
    require(set(budgets)=={'/workspace/alldoc','/dev/shm'} and
            all(type(v) is int and v>=0 for v in budgets.values()),'Exact Root+SHM integer resource keyset')
    require(data['allowForegroundAuxiliaryJavaExec'] is True,'Normal resource producer may use its256m/128m build-only auxiliary JVMs')
    observed={p:os.statvfs(p).f_bavail*os.statvfs(p).f_frsize for p in budgets}
    require(all(observed[p]>=budgets[p] for p in budgets),'Fresh scoped capacity does not meet operator ledger')
    return dict(record=record,admission=data,observedFreeBytes=observed)

def artifact_roles(reader,record):
    d=reader.receipt(record);require(d['rawRoleCount']==8 and len(d['rawRoles'])==8 and len(d['archivedRoles'])==2,'Current8raw+2archive roles')
    for row in d['rawRoles']:reader.raw(row)
    archived=reader.receipt(d['custodyMap'])['archivedRoles'];require(archived==d['archivedRoles'],'Archive map association')
    durable=reader.receipt(d['durableVerification']);manifest=reader.receipt(durable['manifest'])
    for role in archived:
        require(not os.path.lexists(role['originalPath']),'Archived old raw path must remain absent')
        reader.raw(role['base']);reader.raw(role['patch'])
        entries=[x for x in manifest['entries'] if x['original']['path']==role['originalPath']]
        trips=[x for x in durable['roundTrips'] if x['independentDurableRestore'] is True and
               x['sourceFrame']==role['patch'] and x['restored']['sha256']==role['originalSha256']]
        require(len(entries)==len(trips)==1 and trips[0]['rawBytesShaMatch'] is True and
                trips[0]['byteComparisonMatch'] is True and trips[0]['base']==role['base'], 'Unique exact durable archive/raw proof')
        require(entries[0]['patch']==role['patch'] and entries[0]['requiredLooseBase']==role['base'] and
                entries[0]['expectedRecoveredSha256']==role['originalSha256'] and
                entries[0]['expectedRecoveredBytes']==role['originalBytes'],'Archive manifest/base/raw association')
    for field in ('proofPins','canonicalBProofPins','currentCanonicalProofPins'):
        for row in d[field]:reader.raw(row)
    reader.raw(d['postcheck']);reader.raw(d['currentCanonicalClosure'])

def current_policy(reader,b,inherited):
    authority=reader.receipt(b['currentCanonicalAuthority'])
    adopted=reader.receipt(authority['adoptionResult']);released=reader.receipt(authority['adoptionRelease'])
    allowed=reader.receipt(authority['adoptionAllowlist']);council=reader.receipt(authority['adoptionCouncil'])
    reader.raw(authority['adoptionSource'])
    require(adopted['status']=='ADOPTED_EXACT_13_SOURCE_FILES' and adopted['exitCode']==0 and
            adopted['firstFailure'] is None and not adopted['closureFailures'] and adopted['protectedMatches'] is True and
            released['released'] is True and all(released['result'][k]==authority['adoptionResult'][k] for k in ('path','bytes','sha256')),
            'Actual closed canonical13 adoption required')
    require(allowed['source']==authority['adoptionSource'] and allowed['council']==authority['adoptionCouncil'] and
            council['decision']=='ACCEPT' and set(adopted['installed'])=={row['target'] for row in allowed['targets']} and
            len(adopted['installed'])==13,'Exact declared13 source/council association')
    # The old eight live canonical guards are historical after the declared13 adoption.
    # Guard the actual relevant13 scope, not unrelated mutable HOST38 authoring paths.
    canonical={}
    for row in allowed['targets']:
        name=row['target'];actual=adopted['installed'][name]
        require(actual['path']==str(ROOT/name) and all(actual[k]==row['postimage'][k] for k in ('bytes','sha256')),
                'Declared/current canonical postimage association')
        canonical[name]={k:actual[k] for k in ('path','bytes','sha256')}
    metadata=reader.receipt(canonical['third_party/native-ui/source.json'])
    require(metadata['source_projection']['tree']==adopted['projection']==authority['targetProjection'], 'Actual current target projection')
    target_hash=hashlib.sha256(json.dumps(metadata['files'],sort_keys=True,separators=(',',':')).encode()).hexdigest()
    return dict(inherited,observerSource=b['observerAdapter'],canonicalPostimages=canonical,
        sourceEligibility=dict(inherited['sourceEligibility'],currentCanonicalAuthority=b['currentCanonicalAuthority']),
        newUiCommit=metadata['upstream_commit'],newUiProjection=adopted['projection'],newGlobalMapSha256=target_hash,
        fullVirtualProjection=None)  # Current target full-map/producer remains unqualified; this operation is cbaf-only.

def snapshot(b):
    component=read(b['componentSource']);council=read(b['componentCouncil'])
    require(council['decision']=='ACCEPT' and council['sourcePins']==b['componentSource'],'Accepted frozen source component')
    for name,row in component['bundle'].items():verify(row);require(council['sha256'][name]==row['sha256'],'Component source map')
    verify(component['comparer']);module=runpy.run_path(component['comparer']['path'])
    reader=module['Reader']();inherited=reader.receipt(component['policy'])
    policy=reader.receipt(b['comparisonPolicy'])
    require(policy==current_policy(reader,b,inherited),'Only declared observer/current-canonical role successor allowed')
    prior=reader.receipt(b['priorAttemptClosure'])
    require(prior['phaseFrozenNoMoreOperatorWrites'] is True and prior['phaseFileCount']==13 and
            {str(p) for p in Path(b['priorPhase']).rglob('*') if p.is_file()}=={p['path'] for p in prior['phaseFiles']},
            'Frozen failed observer phase13 membership')
    for row in prior['phaseFiles']:reader.raw(row)
    data=reader.receipt(policy['recoveredClassdata']);reader.raw(policy['recoveredHelper'])
    helper=runpy.run_path(policy['recoveredHelper']['path'])
    view=helper['recovered_view'](data,reader.receipt,require);outputs=view['outputs']
    module['protected_classdata'](reader,outputs)
    java=reader.receipt(policy['oldJavaOutputs']);module['exact_members'](java['physicalPath'],outputs['appJavaFiles'])
    for name,row in outputs['appJavaFiles'].items():reader.raw(dict(row,path=str(Path(java['physicalPath'])/name)))
    scoped=reader.receipt(policy['oldScopedInputs']);require(len(scoped['files'])==1492,'Retained original source1492')
    for row in scoped['files']:reader.raw(row)
    for row in policy['canonicalPostimages'].values():reader.raw(row)
    for row in policy['sourceEligibility'].values():reader.raw(row)
    for row in policy['retainedCbafConsumer'].values():reader.raw(row)
    for row in b['protectedProductPins']+b['recipeInputs']:reader.raw(row)
    for path in b['watchPaths']:reader.raw(pin(path))
    artifact_roles(reader,b['artifactCustody'])
    native=reader.receipt(b['native24Custody']);final=reader.receipt(b['native24Final'])
    require(native['status']=='ACTUAL_EXACT_24_DERIVED_NATIVE_COPIES_RETIRED' and native['criticalBookends']['matches'] and
            final['custody']==b['native24Custody'],'Closed native24 transition')
    require(len(native['expectedAbsentLeaves'])==24 and all(not os.path.lexists(p) for p in native['expectedAbsentLeaves']),'Retired24 leaves must remain absent')
    for row in native['retainedAnchors'].values():reader.raw(row)
    for row in final['excludedOcr']:reader.raw(row)
    cache=reader.receipt(policy['cacheCustody']);reader.raw(policy['cacheFinalReadback'])
    # Cache and whole-output summaries are historical references, not immutable live trees.
    payloads={p:{k:row[k] for k in ('bytes','sha256')} for p,row in reader.seen.items()}
    return dict(files=len(payloads),canonicalSha256=module['digest'](payloads),
        ownedMain=dict(ui=len(outputs['uiFiles']),app=len(outputs['appFiles']),java=len(outputs['appJavaFiles'])),
        source1492=policy['oldScopedInputs'],rawAndArchiveRoles=dict(raw=8,archived=2,authority=b['artifactCustody']),
        cacheCustody=policy['cacheCustody'],cacheReference=cache['newAppOutputTreeBaseline'],
        currentCacheRootPresence={p:os.path.lexists(p) for p in cache['expectedAbsentRoots']},
        noWholeMutableAppOrUiTreeGuard=True,native24Custody=b['native24Custody'],
        currentCanonicalAuthority=b['currentCanonicalAuthority'],currentTargetProjection=b['currentTargetProjection'],
        observedCanonicalSource={key:policy['canonicalPostimages'][name]['sha256'] for key,name in
            [('pin','third_party/native-ui/source.json'),('notices','third_party/native-ui/assets/native-ui-notices.txt')]},
        observedPrivateConsumer='cbaf/072c/e23/private2caf/dc86')
