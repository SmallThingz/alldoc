"""Source-only contract controls for independent review before any authorized test run."""
import ast
import hashlib
import json
import stat
from pathlib import Path
from types import SimpleNamespace


def _definitions(file, names, expected, scope):
    source = Path(__file__).with_name(file).read_bytes()
    definitions = {n.name: n for n in ast.parse(source).body if isinstance(n, ast.FunctionDef)}
    module = ast.Module(body=[definitions[name] for name in names], type_ignores=[])
    actual = hashlib.sha256(ast.dump(module, include_attributes=False).encode()).hexdigest()
    if actual != expected:
        raise ValueError('Production AST pin differs: ' + file)
    exec(compile(module, file, 'exec'), scope)
    return SimpleNamespace(**{k:scope[k] for k in names})


def _predicates(read=None):
    recipe = _definitions('sdk_recipes.py', ['need', 'require_last_consumer'], '5988e86ab7f15b87def25cbab17e12250b479f8526b3f3d51d57acecfb9d8b04', {})
    recipe.KIND = 'INDEPENDENT_STAGED_SDK_QA_DEBUG'
    recipe.read = read
    scope = dict(r=recipe, Path=Path, os=SimpleNamespace(pathsep=':', getuid=lambda:71), stat=stat, json=json)
    return _definitions('derived_lifecycle.py',
                        ['_require_closed', '_edge', '_output', '_input_rows', '_aligned_row',
                         '_paths', '_protected', '_require_unreserved', '_stage_names', '_generation',
                         '_require_captured', '_record',
                         '_require_consumer'], 'fac265453e3fb6e2d781f2c16e3b313b452a292449f19a132cd9677e6a9e3c14', scope)


def _reject(fn, *args):
    try:
        fn(*args)
    except ValueError:
        return
    raise AssertionError('Accepted changed metadata: ' + fn.__name__)


def _pin(path, document):
    raw = json.dumps(document, sort_keys=True).encode()
    return dict(path=path, bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())


def test_constructible_current_consumer():
    p = _predicates()
    code = {key:_pin('/code/'+key, 'reviewed '+key) for key in ('driver', 'recipes', 'lifecycle')}
    stage = 'RETIRE_ALIGNED_APP'
    names = p._stage_names(dict(stage=stage), stage)[1]
    receipts = {name:{k:_pin('/'+name+'/'+k, [name,k]) for k in ('terminal', 'result', 'release', 'collection')}
                for name in names}
    for receipt in receipts.values():
        receipt['mapping'] = {k:'/'+k for k in ('stage', 'driverPid', 'driverExitCode', 'bindings',
                                                'command', 'terminalParentPid')}
    origin, inspection = [receipts['SIGN_APP']], receipts['INSPECT_UNSIGNED']
    targets = [_pin('/own/app-aligned.apk', 'aligned')]
    b = dict(kind='INDEPENDENT_STAGED_SDK_QA_DEBUG', stage=stage, cohort=_pin('/cohort','same'),
             phase='/retire', sourceFiles=code, predecessors=receipts)
    bp = _pin('/B', b)
    argv = ['--bindings', bp['path'], '--bindings-sha256', bp['sha256'], '--stage', stage,
            '--command', '/command', '--consumer-closure', '/consumer']
    command = _pin('/command', dict(argv=argv))
    consumer = dict(kind='OWN_SUCCESSFUL_DERIVED_ROLE_LAST_CONSUMER_RECORD',
                    bindings=bp, command=command, operatorPid=71, stage=stage, targets=targets,
                    producerClosures=origin, inspectionClosure=inspection, code=code,
                    knownExternalRawReaders=[], wholeKnownReaderSetReconciled=True,
                    futureRawReadPolicy='NEW_PRODUCER_REQUIRED_NO_SILENT_MISSING_PIN')
    assert _pin('/consumer', consumer)['path'] == argv[-1]
    args = (bp, command, 71, stage, targets, origin, inspection, code)
    p._require_consumer(consumer, *args)
    for delta in [dict(operatorPid=72), dict(stage='RETIRE_ALIGNED_TEST'),
                  dict(bindings=_pin('/B', dict(b, phase='/different-same-cohort-phase'))),
                  dict(command=_pin('/command', dict(argv=argv+['foreign']))),
                  dict(code=dict(code, driver='foreign')), dict(kind='CANDIDATE'),
                  dict(targets=[]), dict(producerClosures=[]), dict(inspectionClosure='other-pair'),
                  dict(knownExternalRawReaders=['later-raw-reader']), dict(wholeKnownReaderSetReconciled=False),
                  dict(futureRawReadPolicy='ALLOW_LATER_READ'), dict(unrecognizedReaderException=True)]:
        _reject(p._require_consumer, dict(consumer, **delta), *args)


def test_exact_closed_and_lineage():
    p = _predicates()
    common = dict(kind='INDEPENDENT_STAGED_SDK_QA_DEBUG', stage='D8_TEST', cohort='current')
    b = dict(common, sourceFiles='reviewed')
    result = dict(common, status='DIRECT_SDK_STAGE_CLOSED0', errors=[], exitCode=0, guardsMatch=True)
    chain = dict(PROGRAM_TEST='T', PROGRAM_APP='A', APP='A.apk')
    context = dict(b, predecessorReceipts=chain)
    launch = dict(b, predecessors=chain)
    args = (b, 'D8_TEST')
    p._require_closed(*args, result, context, launch)
    for delta in (dict(status='CANDIDATE'), dict(status='DIRECT_SDK_STAGE_FAILED'), dict(exitCode=1),
                  dict(exitCode=False), dict(errors=['POSTGUARD_FAILED']), dict(guardsMatch=False)):
        _reject(p._require_closed, *args, dict(result, **delta), context, launch)
    for delta in (dict(sourceFiles='other'), dict(kind='foreign'), dict(cohort='foreign'),
                  dict(predecessorReceipts=dict(chain, PROGRAM_APP='other programme'))):
        _reject(p._require_closed, *args, result, dict(context, **delta), launch)
    p._edge(context, 'PROGRAM_APP', chain)
    _reject(p._edge, context, 'PROGRAM_APP', dict(chain, PROGRAM_APP='same-cohort-other-closure'))
    for stage in ('UNKNOWN', 'RETIRE_ALIGNED_UI', 'PROGRAM_PLAN_TEST', 'RETIRE_NATIVE'):
        _reject(p._stage_names, dict(stage=stage), stage)


def test_named_program_dex_and_sign():
    p = _predicates()
    jar = _pin('/prog/program.jar', 'jar')
    dexfile = _pin('/d8/dex/classes.dex', 'dex')
    files = {'classes.dex': dexfile}
    program = dict(role='APP', derivedOutputPhase='/prog', program=dict(file=jar),
                   retirementGenerations={jar['path']: 'jar generation'})
    dex = dict(role='APP', derivedOutputPhase='/d8', program=program['program'], dexFiles=files,
               retirementGenerations={dexfile['path']: 'dex generation'})
    unsigned = _pin('/assembly/app-unsigned.apk', 'unsigned')
    apk = dict(file=unsigned, entries={'classes.dex': {k:dexfile[k] for k in ('bytes', 'sha256')}})
    assembly = dict(role='APP', program=program['program'], looseDexFiles=files, unsigned=apk)
    launches = (dict(phase='/prog'), dict(phase='/d8'))
    assert p._input_rows('APP', program, dex, assembly, unsigned, launches)[0] == [jar, dexfile]
    _reject(p._input_rows, 'APP', program, dex, assembly, _pin('/other.apk', 'other'), launches)
    _reject(p._input_rows, 'APP', program, dex, dict(assembly, unsigned=dict(apk, entries={})), unsigned, launches)
    for name in ('classes3.dex', '../classes.dex', 'unknown.bin'):
        foreign = {name: dexfile}
        _reject(p._input_rows, 'APP', program, dict(dex, dexFiles=foreign),
                dict(assembly, looseDexFiles=foreign), unsigned, launches)
    _reject(p._output, program, dict(phase='/another'), 'APP', 'program.jar', jar)
    cert = '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
    signed = _pin('/sign/app-signed.apk', 'signed')
    aligned = _pin('/sign/app-aligned.apk', 'aligned')
    carry = dict(unsigned=unsigned, signed=signed, aligned=aligned, allZipEntries=apk['entries'],
                 v2=True, v3=True, certificateSha256=cert)
    sign = dict(role='APP', derivedOutputPhase='/sign', signedRoles={'APP':signed},
                fullZipPayloadCarry={'APP':carry}, retirementGenerations={aligned['path']:'generation'})
    launch = dict(phase='/sign', signing=dict(certificateSha256=cert))
    assert p._aligned_row('APP', sign, launch, unsigned, apk) == (aligned, 'generation')
    for delta in (dict(certificateSha256='foreign'), dict(v3=False), dict(allZipEntries={}),
                  dict(unsigned=_pin('/other.apk', 'paired elsewhere')), dict(aligned=signed)):
        _reject(p._aligned_row, 'APP', dict(sign, fullZipPayloadCarry={'APP':dict(carry, **delta)}),
                launch, unsigned, apk)


def test_protected_paths_without_file_access():
    data = dict(snapshot={}, compilerB={'argv':['-classpath','/dependency.jar:/compiled']},
                manifest={'compilerInputs':['/source.kt']}, result={}, java={'sourceRows':[{'path':'/java'}]},
                project={'compiledTreeMembers':{'A.class':{'path':'/class'}}}, resources={}, graph={}, delta={},
                bound={'closure':'closure'}, closure={'sourceInputs':'manifest','result':'result','sourceCode':'/app-code'})
    app = dict(producer=dict(kind='ORIGINAL_POST_ADOPTION_FULL_APP_KOTLIN_DIRECTORY', appBinding='bound'),
               javaAssociation='java')
    mapped = dict(producer=dict(bindings='compilerB', inputManifest='manifest', result='result'), javaAssociation='java')
    cohort = dict(sourceSnapshot='snapshot', roles=dict(APP=app, UI=mapped, TEST=mapped),
                  outputRoles=dict(actualAppRuntimeR={'path':'/R.jar'}))
    empty = dict(guards=[], native4=[{'file':{'path':'/native'}}], tools=dict(java={'path':'/tool'}),
                 sourceFiles=dict(driver={'path':'/code'}), signing=dict(keystorePath='/key'),
                 rollback={'path':'/rollback'}, program=dict(projects=[]), resources={},
                 runtime=dict(APP=dict(externalJoin=dict(path='/graph', sha256='G')),
                              TEST=dict(externalDelta=dict(path='/delta', sha256='D'))))
    def read(pin):
        return data[Path(pin['path']).name if isinstance(pin, dict) else pin]
    p = _predicates(read)
    predecessor = dict(empty, sourceFiles=dict(driver={'path':'/predcode'}),
                       program=dict(projects=[dict(currentSourceAssociation=dict(path='/project', sha256='P'))]))
    paths = {Path(x) for x in p._protected(empty, cohort, [predecessor])}
    for path in ('/dependency.jar', '/compiled/program.jar', '/source.kt', '/app-code', '/class', '/java',
                 '/R.jar', '/native', '/code', '/predcode', '/tool', '/key', '/rollback'):
        target = Path(path)
        _reject(p._require_unreserved, {target, *target.parents}, paths, set(), set())
    p._require_unreserved({Path('/own/program.jar')}, paths, {(1,99)}, {(1,98)})
    _reject(p._require_unreserved, {Path('/alias/program.jar')}, paths, {(1,99)}, {(1,99)})


def test_same_generation_and_single_link():
    p = _predicates()
    fields = dict(st_mode=stat.S_IFREG | 0o600, st_uid=71, st_gid=71, st_nlink=1, st_size=8,
                  st_dev=1, st_ino=10, st_mtime_ns=3, st_ctime_ns=5)
    before = p._generation(SimpleNamespace(**fields))
    for delta in (dict(st_nlink=2), dict(st_uid=70), dict(st_mode=stat.S_IFLNK | 0o777),
                  dict(st_mode=stat.S_IFREG | 0o666)):
        _reject(p._generation, SimpleNamespace(**dict(fields, **delta)))
    moved = dict(before, ctimeNs=6)
    p._require_captured(before, moved, moved)
    _reject(p._require_captured, before, moved, dict(moved, inode=11))
    _reject(p._require_captured, before, dict(moved, inode=11), dict(moved, inode=11))


def test_short_or_unsynced_journal_never_acknowledged():
    p = _predicates()
    synced = []
    sink = SimpleNamespace(write=lambda raw: len(raw)-1, fileno=lambda: 7)
    for event in ('BEFORE_CAPTURE', 'BEFORE_UNLINK', 'UNLINK_COMPLETED'):
        _reject(p._record, sink, event, {'path':'/own'}, '/capture/0', synced.append)
    assert synced == []
    sink.write = len
    p._record(sink, 'BEFORE_CAPTURE', {}, '/capture/0', synced.append)
    assert synced == [7]
    def fail(_):
        raise OSError('simulated post-write fsync failure')
    try:
        p._record(sink, 'UNLINK_COMPLETED', {}, '/capture/0', fail)
    except OSError:
        return
    raise AssertionError('Journal fsync failure suppressed')


def test_bound_test_protected_metadata_shape():
    pin=lambda name: dict(path='/meta/'+name,bytes=1,sha256='a'*64)
    producer=dict(kind='ORIGINAL_POST_ADOPTION_FULL_TEST_KOTLIN_DIRECTORY',closure=pin('closure'),
                  inputManifest=pin('inputs'),start=pin('start'),collection=pin('collection'),appBinding=pin('app'))
    cohort=dict(sourceSnapshot=pin('snapshot'),roles=dict(TEST=dict(producer=producer,javaAssociation=pin('java'))))
    metadata={'/meta/snapshot':dict(sourceRows=[dict(path='/canonical/Test.kt')]),
              '/meta/closure':dict(result=pin('result'),sourceInputs=pin('inputs')),
              '/meta/inputs':dict(classesRoot='/protected/test/classes',compilerArgv=['-classpath','/protected/api.jar']),
              '/meta/start':dict(driver='/protected/compiler.py'),'/meta/collection':dict(original='tool'),
              '/meta/app':dict(classesRoot='/protected/app/classes'),
              '/meta/result':dict(output=dict(files={'a.class':dict(path='/protected/test/classes/a.class')})),
              '/meta/java':dict(sourceRows=[dict(path='/canonical/Support.java')])}
    p=_predicates(read=lambda row:metadata[row['path']])
    paths=set(p._protected({},cohort,[]))
    assert {'/canonical/Test.kt','/canonical/Support.java','/protected/test/classes',
            '/protected/app/classes','/protected/api.jar','/protected/compiler.py'} <= paths


if __name__ == '__main__':
    test_bound_test_protected_metadata_shape()
    test_constructible_current_consumer()
    test_exact_closed_and_lineage()
    test_named_program_dex_and_sign()
    test_protected_paths_without_file_access()
    test_same_generation_and_single_link()
    test_short_or_unsynced_journal_never_acknowledged()
