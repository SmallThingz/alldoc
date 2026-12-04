"""Unexecuted SOURCE. Exact old69 Kotlin raw2010 custody; Turing only."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import stat
import sys
import traceback
import zipfile

sys.dont_write_bytecode = True
B = Path('/dev/shm/alldoc-control8a-build-c64cc5a')
BASE = B / 'resource-root-recovery-20261204/old-pdf-r4-69-app-raw-jar-source-20261204'
SRC = BASE / 'operator-source-20261204'
OUT = B / 'old-pdf-r4-69-app-raw-operator-20261204-01'
KEEP = Path('/workspace/alldoc/.work/qualification/old-pdf-r4-69-app-raw-custody-20261204-01')
RAW = B / 'primary-pdf-r4-app-output-20261204-01/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes'
JAR = B / 'primary-pdf-r4-app-output-20261204-01/intermediates/compile_app_classes_jar/debug/bundleDebugClassesToCompileJar/classes.jar'
HELPER = B / 'app-build/source-proposals/old9aac-unsigned2-reference-20261204/r2/operate.py'
PROFILE = HELPER.parent / 'PROTOCOL.json'
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
SCOPE = 'old-pdf-r4-69-app-raw-2010-retirement'
POOL = 131072
RESERVE = 262144
DIR_COST = 8192


def need(value, message):
    if not value:
        raise RuntimeError(message)


def identity(s):
    return dict(dev=s.st_dev, inode=s.st_ino, bytes=s.st_size, allocatedBytes=s.st_blocks * 512,
                mode=stat.S_IMODE(s.st_mode), uid=s.st_uid, gid=s.st_gid, nlink=s.st_nlink,
                mtimeNs=s.st_mtime_ns, ctimeNs=s.st_ctime_ns)


def pin(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Physical file required')
    with os.fdopen(os.open(p, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as f:
        s = os.fstat(f.fileno())
        need(stat.S_ISREG(s.st_mode), 'Regular file required')
        digest = hashlib.file_digest(f, 'sha256').hexdigest()
        need(identity(s) == identity(os.fstat(f.fileno())) == identity(p.lstat()), 'File changed during hash')
    return dict(path=str(p), bytes=s.st_size, sha256=digest)


def authenticate_lock(fd):
    before = os.fstat(fd)
    need(LOCK.resolve(strict=True) == LOCK, 'Nonphysical lock')
    named, after = LOCK.lstat(), os.fstat(fd)
    need(all(stat.S_ISREG(s.st_mode) and s.st_nlink == 1 and (s.st_dev, s.st_ino) == (26, 952175)
             for s in (before, named, after)), 'Wrong shared lock generation')
    need(identity(before) == identity(named) == identity(after), 'Lock live-name/FD differs')
    return dict(path=str(LOCK), identity=identity(named))


def main(args):
    need(not OUT.exists() and not KEEP.exists(), 'Original turn exists; no replay')
    need(pin(HELPER)['sha256'] == 'da8835de71dcfb02ac7a6078cab438cf60a1ba179d525dbfaf86b199f995257a', 'Readonly helper changed')
    H = runpy.run_path(str(HELPER))
    emit, verify, load = H['emit'], H['verify'], H['load']
    need(pin(PROFILE)['sha256'] == 'c3b03c984a84422daaa9971814e3e56a80a98ace18e2c83b8b90426088053136', 'Disk donor changed')
    seal = pin(SRC / 'PINS.json')
    need(seal['sha256'] == args.pins_sha256, 'Source seal differs')
    packet = load(SRC / 'PINS.json')
    for row in packet['files']:
        need(Path(row['path']).parent == SRC, 'Unexpected source member')
        verify(row)
    code = next(r for r in packet['files'] if Path(r['path']).name == 'operate.py')
    need(pin(__file__)['sha256'] == code['sha256'], 'Code differs from reviewed code')
    cp = verify(dict(path=args.council, bytes=Path(args.council).stat().st_size, sha256=args.council_sha256))
    council = load(args.council)
    need(council['decision'].startswith('ACCEPT') and council['scope'] == SCOPE and
         council['findings'] == [] and council['sourcePacketPins'] == seal, 'Exact independent CODE council required')
    ap = verify(dict(path=args.admission, bytes=Path(args.admission).stat().st_size, sha256=args.admission_sha256))
    data = load(args.admission)
    need(data['decision'] == 'ACCEPT' and data['scope'] == SCOPE and data['sourcePinsSha256'] == seal['sha256'], 'Fresh admission required')
    inputs = load(SRC / 'INPUTS.json')
    for key in ['baselinePins', 'baselineCouncil', 'modeMemberProof', 'savedMap', 'consumerTransition', 'freshClassData',
                'freshAppProof', 'freshTestInventory', 'freshSourcePins', 'memoryModule', 'memoryAuthority', 'patternOnly']:
        verify(inputs[key])
    need(inputs['baselinePins']['sha256'] == '990fb39f7b552829ac918531e1c46dcf308d0c68e84251a7517fe743cfbf11e6' and
         inputs['baselineCouncil']['sha256'] == '6a1840552f906f5bed1e05a370c97daababd4f2a01478b4f825783eec0c5f848' and
         inputs['consumerTransition']['sha256'] == 'd3109ee2e1ae7c9af390707d6cacca6269549695090fab2733fa0468839638d9', 'Exact source/transition required')
    transition = load(inputs['consumerTransition']['path'])
    conditions = transition['conditionEvaluation']
    need(transition['sealedSourcePacketPins'] == inputs['baselinePins'] and
         conditions['freshMatchingSuccessLimb'] is True and conditions['oldRawKeepThroughCurrent71BookendsSatisfied'] is True and
         conditions['namedConsumerSourceRolesReconciledBelow'] is True and conditions['old69PassSubstitutedForFreshToolbarSuccess'] is False,
         'Actual71 success and consumer transition required')
    proof = load(inputs['modeMemberProof']['path'])
    saved = load(inputs['savedMap']['path'])
    need(proof['savedClassMap'] == inputs['savedMap'] and inputs['modeMemberProof']['sha256'] ==
         'b98aa6893c9fd4294e327634b91e3fee65880711dcb52307c33175deaa3b8c8a', 'Original proof/saved-map association differs')
    rows = proof['rawFiles']
    need(proof['rawRoot'] == str(RAW) and len(rows) == 2010 and proof['classFiles'] == 2009 and proof['moduleFiles'] == 1 and
         len(proof['directories']) == 17 and proof['potentialShmAllocatedBytes'] == 18554880 and
         proof['retainedCompileJar'] == dict(path=str(JAR), bytes=15032645,
              sha256='431e74350990b12d941950bd4bbfc8a9bb2ffd92d544c998e29c32c756bf2dde'), 'Exact2010 scope required')
    need({r['relative']: dict(bytes=r['bytes'], sha256=r['sha256']) for r in rows} == saved['appFiles'], 'Saved-map bijection differs')
    need(inputs['memoryModule']['sha256'] == '5b0433445592e0ba63b9fa3bdd8d93a7a523e80a01a3e648ed709f99a3dc8c32', 'Shared memory code differs')
    memory_plan = runpy.run_path(inputs['memoryModule']['path'])['memory_plan']
    cd = load(inputs['freshClassData']['path'])
    for key in ['compileResult', 'compileTerminal', 'compileGuards', 'compileRelease', 'compileClosure', 'matchingClassContext', 'appProof', 'sourcePins']:
        verify(cd[key])
    result71, term71, release71 = [load(cd[k]['path']) for k in ['compileResult', 'compileTerminal', 'compileRelease']]
    context71 = load(cd['matchingClassContext']['path'])
    actual = transition['freshCurrent71Actual']['records']
    for key, row in dict(classdata=inputs['freshClassData'], result=cd['compileResult'], terminal=cd['compileTerminal'],
                         guards=cd['compileGuards'], release=cd['compileRelease'], closure=cd['compileClosure'],
                         context=cd['matchingClassContext'], appProof=cd['appProof']).items():
        need(actual[key] == row, 'Current71 receipt/actual transition association differs')
    need(result71['exitCode'] == result71['gradleExitCode'] == result71['driverExitCode'] == term71['exitCode'] == 0 and
         result71['selectedMethodCount'] == 71 and result71['apkProduced'] is False and result71['runtimeVerified'] is False and
         result71['terminal'] == cd['compileTerminal'] and result71['guardsAfter'] == cd['compileGuards'] and
         load(cd['compileGuards']['path'])['matches'] is True and release71['released'] is True and release71['result'] == cd['compileResult'] and
         context71['rootResult'] == cd['compileResult'] and context71['rootRelease'] == cd['compileRelease'], 'Actual fresh71 joins differ')
    need(cd['kind'] == 'CURRENT_CLOSED_MATCHING_CLASSDATA' and cd['appOriginMode'] == 'CURRENT_CLOSED_MATCHING_COMMAND' and
         result71['testClassInventory'] == inputs['freshTestInventory'] and
         result71['provisionalAppClassData'] == cd['appProof'] == inputs['freshAppProof'], 'Current71 product proof association differs')
    closure71 = load(cd['compileClosure']['path'])
    need(closure71['status'] == 'CURRENT_MATCHING_COMPILE_CLOSED_PHASE_FILES_CATALOGUED' and
         closure71['exitCode'] == 0 and closure71['phaseFileCount'] == len(closure71['phaseFiles']) == 43 and
         closure71['result'] == cd['compileResult'] and closure71['terminal'] == cd['compileTerminal'] and
         closure71['release'] == cd['compileRelease'] and closure71['matchingClassContext'] == cd['matchingClassContext'],
         'Closed actual71 phase catalogue differs')
    fresh_map = load(cd['appProof']['path'])
    need(fresh_map['appDestination'] != str(RAW) and fresh_map['actualAppCompileJar']['sha256'] ==
         '986b6fc1ffd50a562836132f12afbd69be56798be77a97d77872f88a9fd731a2', 'Fresh current APP role required')

    def profile_view():
        original = load(PROFILE)
        verify(inputs['profile'])
        verify(inputs['memoryAuthority'])
        authority = load(inputs['memoryAuthority']['path'])
        need(authority['decision'] == 'ACCEPT' and
             [r for r in authority['code'] if r['path'] == inputs['memoryModule']['path']] == [inputs['memoryModule']], 'Current memory/source authority differs')
        package = B / 'app-build/source-proposals/pdf-r4-app-test-apk-packager-20261204'
        fields = dict(bindings='BINDINGS.json', command='ORDINARY-COMMAND.json', source='SOURCE.json', pins='PINS.json')
        replacements = {}
        for field, name in fields.items():
            row = authority[field]
            need(row['path'] == str(package / name) and sum(r['path'] == row['path'] for r in original['protectedPins']) == 1, 'Exact four association paths required')
            replacements[row['path']] = verify(row)
        toolbar = context71['APP']['sourceIdentity']
        need(toolbar['toolbarCanonicalAdoption']['sha256'] == '79bdcc13dc37f9183be245e6d6ff207287c19bac9f01106692a407ccaa729d45',
             'Exact accepted toolbar canonical adoption required')
        verify(toolbar['toolbarCanonicalAdoption'])
        canonical = '/workspace/alldoc/app/src/main/java/app/smallthingz/alldoc/ui/NativeReaderPages.kt'
        old_canonical = [r for r in original['protectedPins'] if r['path'] == canonical]
        need(old_canonical == [dict(path=canonical, bytes=246492,
             sha256='c79ec9c7b0628e9e18cbefe5b04670f7d85290812f23ed6dd5ce7d9abbabb0da')], 'Exact prior canonical source preimage differs')
        posts = [r for r in toolbar['toolbarProductPosts'] if r['path'] == canonical]
        need(posts == [dict(path=canonical, bytes=246555,
             sha256='e9678bd016703f597f2a9191c3eb5cb9ad0705470ad736b013cfb6df911e19e1')], 'Actual71 canonical post association differs')
        replacements[canonical] = verify(posts[0])
        view = json.loads(json.dumps(original))
        view['protectedPins'] = [replacements.get(r['path'], r) for r in view['protectedPins']]
        matches = [spec for spec in view['treeProofs'] if spec['proof'] == inputs['savedMap']]
        need(len(matches) == 1 and matches[0]['maps'] == [['appDestination', 'appFiles'], ['appJavaDestination', 'appJavaFiles']], 'Exact selected Kotlin/kept Java role required')
        matches[0]['maps'] = [['appJavaDestination', 'appJavaFiles']]
        expected = json.loads(json.dumps(view))
        expected['protectedPins'] = original['protectedPins']
        next(spec for spec in expected['treeProofs'] if spec['proof'] == inputs['savedMap'])['maps'] = original['treeProofs'][0]['maps']
        need(expected == original, 'An unrelated donor key changed')
        return view

    def directories():
        state = []
        for row in proof['directories']:
            p = Path(row['path'])
            need(p.resolve(strict=True) == p, 'Directory alias')
            s, old = p.lstat(), row['identity']
            need(stat.S_ISDIR(s.st_mode) and all(identity(s)[k] == old[k] for k in ['dev', 'inode', 'mode', 'uid', 'gid', 'nlink']), 'KEEP directory changed')
            state.append(dict(path=str(p), dev=s.st_dev, inode=s.st_ino, mode=stat.S_IMODE(s.st_mode), uid=s.st_uid, gid=s.st_gid, nlink=s.st_nlink))
        return state

    def membership(after=False):
        found_dirs, files = set(), set()
        for folder, children, names in os.walk(RAW, followlinks=False):
            found_dirs.add(str(Path(folder)))
            for child in children:
                need(stat.S_ISDIR((Path(folder) / child).lstat().st_mode), 'Directory alias')
            files.update(str(Path(folder) / name) for name in names)
        need(found_dirs == {r['path'] for r in proof['directories']} and
             files == (set() if after else {r['path'] for r in rows}), 'Exact2010/17 membership differs')
        return directories()

    def validate_raw_jar():
        verify(proof['retainedCompileJar'])
        need(identity(JAR.lstat()) == proof['jarIdentity'], 'Kept Jar identity changed')
        membership()
        with os.fdopen(os.open(JAR, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as jf, zipfile.ZipFile(jf, 'r') as jar:
            need(identity(os.fstat(jf.fileno())) == proof['jarIdentity'], 'Jar FD differs')
            names = [z.filename for z in jar.infolist()]
            need(len(names) == len(set(names)), 'Duplicate Jar member')
            for row in rows:
                relative = Path(row['relative'])
                need(not relative.is_absolute() and '..' not in relative.parts and str(RAW / relative) == row['path'] and
                     row['jarMember'] == relative.as_posix(), 'Unsafe member map')
                p = Path(row['path'])
                need(p.resolve(strict=True) == p and identity(p.lstat()) == row['identity'], 'Raw identity changed')
                with os.fdopen(os.open(p, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as raw, jar.open(row['jarMember'], 'r') as member:
                    need(stat.S_ISREG(os.fstat(raw.fileno()).st_mode) and os.fstat(raw.fileno()).st_nlink == 1 and
                         identity(os.fstat(raw.fileno())) == row['identity'], 'Raw FD differs')
                    digest, length = hashlib.sha256(), 0
                    while True:
                        a, b = raw.read(65536), member.read(65536)
                        need(a == b, 'Full raw/Jar bytes differ: ' + row['relative'])
                        if not a:
                            break
                        digest.update(a)
                        length += len(a)
                    need(length == row['bytes'] and digest.hexdigest() == row['sha256'] and
                         identity(os.fstat(raw.fileno())) == identity(p.lstat()) == row['identity'], 'Raw/member SHA or identity differs')
            need(identity(os.fstat(jf.fileno())) == identity(JAR.lstat()) == proof['jarIdentity'], 'Jar changed during proof')
        return dict(files=2010, classes=2009, modules=1, wholeRawJarCmp=True, directories=17)

    def consumers():
        need(data['currentKnownConsumerReconciliationPassed'] is True and data['oldRawActiveReaderObserved'] is False,
             'Fresh actual known-use reconciliation required')
        checked = [verify(r) for r in data['currentKnownSourcePins']]
        supplied = {r['path'] for r in checked}
        for name in ['STATUS.json', 'BINDINGS.json', 'ORDINARY-COMMAND.json', 'PINS.json', 'SOURCE.json']:
            p = Path(inputs['newPackageRoot']) / name
            if p.exists():
                need(str(p) in supplied, 'Newly written current packaging source omitted from fresh review')
        return dict(transition=verify(inputs['consumerTransition']), currentKnownSourcePins=checked,
                    oldFrozenReadersRequireWholeRestore=True, universalAbsenceClaimed=False)

    def guards():
        auth = authenticate_lock(lock)
        verify(proof['retainedCompileJar'])
        need(identity(JAR.lstat()) == proof['jarIdentity'], 'Kept Jar431e identity changed')
        fresh = [H['snapshot_tree'](fresh_map[k], fresh_map[v]) for k, v in
                 [('appDestination', 'appFiles'), ('appJavaDestination', 'appJavaFiles')]]
        for output in load(inputs['freshTestInventory']['path'])['outputs']:
            fresh.append(H['snapshot_tree'](output['path'], {r['relativePath']: {k: r[k] for k in ['bytes', 'sha256']} for r in output['files']}))
        verify(fresh_map['actualAppCompileJar'])
        for role in cd['uiRoles'].values():
            verify(role)
        source_data = load(cd['sourcePins']['path'])
        fresh_sources = [verify(r) for r in source_data['kotlinSources'] + source_data['javaSources'] +
                         [source_data['manifest'], source_data['serviceRegistration']]]
        canonical_posts = [verify(r) for r in context71['APP']['sourceIdentity']['toolbarProductPosts']]
        return dict(lock=auth, oldJar=proof['retainedCompileJar'], productGuards=H['guards'](profile_view()),
                    current71Classes=fresh, current71Jar=pin(fresh_map['actualAppCompileJar']['path']),
                    current71Sources=fresh_sources, actualCanonicalToolbarPosts=canonical_posts,
                    closed71PhaseRecords=[verify(r) for r in closure71['phaseFiles']],
                    actual71Records=[verify(cd[k]) for k in ['compileResult', 'compileTerminal', 'compileGuards', 'compileRelease', 'compileClosure', 'matchingClassContext', 'appProof', 'sourcePins']],
                    source=[verify(r) for r in packet['files']], transition=verify(inputs['consumerTransition']))

    # Exact static Root byte custody; no binary/class archive, and no hidden 2010-row Root result duplication.
    records = []
    def retain(name, row):
        need(Path(name).name == name and name not in {n for n, _r in records}, 'Unique safe Root record name required')
        verify(row)
        records.append((name, row))
    for row in load(BASE / 'PINS.json')['files']:
        retain('baseline-' + Path(row['path']).name, row)
    retain('baseline-PINS.json', inputs['baselinePins'])
    retain('baseline-COUNCIL.json', inputs['baselineCouncil'])
    retain('saved-c2d9-map.json', inputs['savedMap'])
    retain('CURRENT71-CONSUMER-TRANSITION.json', inputs['consumerTransition'])
    retain('CURRENT71-CLASSDATA.json', inputs['freshClassData'])
    retain('CURRENT71-TEST-INVENTORY.json', inputs['freshTestInventory'])
    for key in ['compileResult', 'compileTerminal', 'compileGuards', 'compileRelease', 'compileClosure', 'matchingClassContext', 'appProof', 'sourcePins']:
        retain('CURRENT71-' + key + '.json', cd[key])
    for row in packet['files']:
        retain('source-' + Path(row['path']).name, row)
    retain('source-PINS.json', seal)
    retain('source-CODE-COUNCIL.json', cp)
    retain('actual-RESOURCE-ADMISSION.json', ap)
    rounded = lambda n: ((n + 4095) // 4096) * 4096
    static_blocks = sum(rounded(r['bytes']) for _n, r in records)
    required_root = static_blocks + POOL + RESERVE + DIR_COST
    need(type(data['rootAdditionalBytes']) is int and data['rootAdditionalBytes'] >= required_root and
         type(data['shmAdditionalBytes']) is int and data['shmAdditionalBytes'] >= 4194304 and
         type(data['additionalRssBytes']) is int and data['additionalRssBytes'] >= 268435456,
         'All actual Root custody/static/dynamic/dirs/reserve and metadata/RSS costs required')
    dynamic_used = 0
    def root_record(name, obj):
        nonlocal dynamic_used
        raw = (json.dumps(obj, sort_keys=True, indent=2) + '\n').encode()
        need(dynamic_used + rounded(len(raw)) <= POOL, 'Dynamic Root records cap exceeded')
        need(H['availability']()['freeBytes']['/workspace/alldoc'] >= rounded(len(raw)) + RESERVE, 'Actual Root record/reserve shortfall')
        row = emit(KEEP, name, obj)
        dynamic_used += rounded(len(raw))
        return row

    OUT.mkdir(mode=0o700)
    lock = os.open(LOCK, os.O_RDONLY | os.O_NOFOLLOW)
    locked, created, before, result_pin = False, False, None, None
    removed, errors, copies = [], [], []
    outcome = dict(status='PREFLIGHT_NOT_ADMITTED', exitCode=1, errors=errors)
    try:
        authenticate_lock(lock)
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = True
        authenticate_lock(lock)
        available = H['availability']()
        gross = sum(data[k] for k in ['rootAdditionalBytes', 'shmAdditionalBytes', 'additionalRssBytes'])
        maximum = int(available['memory.max'])
        need(maximum > 0, 'Actual finite positive memory maximum required')
        memory = memory_plan(dict(additionalMemoryBytesRequired=gross, memoryMaxBytes=maximum))
        mp = emit(OUT, 'MEMORY-PLAN.json', dict(witness=memory, fullDeclaredCost=gross))
        need(available['freeBytes']['/workspace/alldoc'] >= data['rootAdditionalBytes'] and
             available['freeBytes']['/dev/shm'] >= data['shmAdditionalBytes'], 'Full actual filesystem plan does not fit')
        need(memory['fits'] and memory['additionalMemoryBytesRequired'] == gross, 'Shared cache-aware full-cost plan does not fit')
        visible = H['visibility']([str(RAW)] + [r['path'] for r in rows])
        need(not visible['selectedFDOrMaps'] and not visible['visibleGradleKotlinPids'], 'Visible raw reader/compiler')
        current = consumers()
        validated = validate_raw_jar()
        dirs_before, before = directories(), guards()
        gb = emit(OUT, 'GUARDS-BEFORE.json', before)
        start = emit(OUT, 'START.json', dict(pid=os.getpid(), utc=H['now'](), source=seal, council=cp, admission=ap,
                     consumerTransition=inputs['consumerTransition'], memory=mp, available=available, visibility=visible,
                     currentConsumers=current, fullRawJarProof=validated, staticRootRounded=static_blocks,
                     dynamicRootCap=POOL, RootReserve=RESERVE, RootDirs=DIR_COST, RootRequired=required_root, guardsBefore=gb))
        print(json.dumps(dict(START=start, pid=os.getpid())), flush=True)
        KEEP.mkdir(mode=0o700)
        created = True
        H['fsync_dir'](KEEP.parent)
        remaining = static_blocks
        for name, row in records:
            need(H['availability']()['freeBytes']['/workspace/alldoc'] >= remaining + POOL + RESERVE,
                 'Remaining exact Root custody/records/reserve no longer fits')
            source = Path(row['path'])
            fd = os.open(KEEP / name, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
            with source.open('rb') as a, os.fdopen(fd, 'wb') as z:
                while block := a.read(1048576):
                    z.write(block)
                z.flush()
                os.fsync(z.fileno())
            H['fsync_dir'](KEEP)
            copied = pin(KEEP / name)
            need(copied['bytes'] == row['bytes'] and copied['sha256'] == row['sha256'], 'Root custody full SHA differs')
            with source.open('rb') as a, (KEEP / name).open('rb') as z:
                while block := a.read(1048576):
                    need(z.read(len(block)) == block, 'Independent Root custody byte comparison differs')
                need(z.read(1) == b'', 'Root custody extra bytes')
            verify(row)
            copies.append(dict(original=row, retained=copied, fullRawCmp=True))
            remaining -= rounded(row['bytes'])
        retention = root_record('RETENTION.json', dict(status='ALL_MODE_MEMBER_PROOF_SAVED_MAP_SOURCE_COUNCIL_CURRENT71_CUSTODY_VERIFIED',
                                 records=copies, keptJar=proof['retainedCompileJar'], all17DirsKeep=True,
                                 whole2010RestoreBeforeOldReader=True, oldJarCurrentlySHMNotRoot=True))
        validate_raw_jar()
        consumers()
        visible = H['visibility']([str(RAW)] + [r['path'] for r in rows])
        need(not visible['selectedFDOrMaps'] and not visible['visibleGradleKotlinPids'], 'Reader/compiler appeared')
        need(guards() == before and directories() == dirs_before, 'Pre-unlink protected bookends changed')
        intent_data = dict(status='EXACT2010_UNLINK_INTENT_AFTER_DURABLE_ROOT_CUSTODY', source=seal, rawRoot=str(RAW),
                           files=2010, proof=inputs['modeMemberProof'], retention=retention,
                           keptJar=proof['retainedCompileJar'], transition=inputs['consumerTransition'], all17DirsKeep=True)
        intent = emit(OUT, 'INTENT.json', intent_data)
        ri = root_record('INTENT.json', intent_data)
        need(ri['sha256'] == intent['sha256'], 'Root intent readback differs')
        free_before = H['availability']()
        for index, row in enumerate(rows):
            p = Path(row['path'])
            need(p.parent.resolve(strict=True) == p.parent, 'Candidate parent alias')
            parent = os.open(p.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                need(identity(os.stat(p.name, dir_fd=parent, follow_symlinks=False)) == row['identity'] and
                     identity(JAR.lstat()) == proof['jarIdentity'], 'Last candidate/Jar CAS differs')
                verify(dict(path=str(p), bytes=row['bytes'], sha256=row['sha256']))
                need(identity(os.stat(p.name, dir_fd=parent, follow_symlinks=False)) == row['identity'] and
                     identity(JAR.lstat()) == proof['jarIdentity'], 'Post-SHA candidate/Jar CAS differs')
                authenticate_lock(lock)
                os.unlink(p.name, dir_fd=parent)
                removed.append(index)  # Record successful removal BEFORE fsync; partial failures remain real.
                os.fsync(parent)
            finally:
                os.close(parent)
        need(membership(after=True) == dirs_before and guards() == before, 'Post-unlink product/keeper/17dir bookends changed')
        ga = emit(OUT, 'GUARDS-AFTER.json', dict(matches=True, state=before))
        outcome.update(status='EXACT2010_RAW_RETIRED_DATA_VERIFIED', exitCode=0, guardsMatch=True,
                       all17DirsKeep=True, guardsAfter=ga, retention=retention,
                       freeBeforeUnlinks=free_before, freeAfterUnlinks=H['availability']())
    except BaseException as error:
        outcome['status'] = 'FAILED_PARTIAL_IF_REMOVED_INDICES_LISTED'
        errors.append(repr(error))
        outcome['traceback'] = traceback.format_exc()
        if before is not None:
            try:
                outcome['guardsMatchAfterFailure'] = guards() == before
            except BaseException as other:
                outcome['afterFailureGuardError'] = repr(other)
    finally:
        if locked:
            try:
                outcome['lockGenerationAtClosure'] = authenticate_lock(lock)
            except BaseException as error:
                outcome['exitCode'] = 1
                errors.append('Closure lock: ' + repr(error))
        outcome.update(pid=os.getpid(), utc=H['now'](), removedIndices=removed,
                       actualFilesRemoved=len(removed), actualSHMAllocatedRetired=sum(rows[i]['identity']['allocatedBytes'] for i in removed),
                       observedAbsentIndices=[i for i, r in enumerate(rows) if not os.path.lexists(r['path'])],
                       noAutomaticRetryRestore=True, whole2010RestoreBeforeFrozenReader=True, noWholePackageFundingClaim=True)
        try:
            result_pin = emit(OUT, 'RESULT.json', outcome)
            if created:
                copied = root_record('RESULT.json', outcome)
                need(copied['sha256'] == result_pin['sha256'], 'Root result readback differs')
        except BaseException as error:
            outcome['exitCode'] = 1
            errors.append('Root custody publication: ' + repr(error))
            emit(OUT, 'CUSTODY-FAILURE.json', dict(errors=errors, removedIndices=removed, result=result_pin))
        finally:
            if locked:
                try:
                    outcome['lockGenerationBeforeRelease'] = authenticate_lock(lock)
                except BaseException as error:
                    outcome['exitCode'] = 1
                    errors.append('Pre-release lock: ' + repr(error))
                fcntl.flock(lock, fcntl.LOCK_UN)
            os.close(lock)
        release = emit(OUT, 'LOCK-RELEASED.json', dict(released=locked, pid=os.getpid(), utc=H['now'](), result=result_pin,
                       authenticatedNamedGeneration=outcome.get('lockGenerationBeforeRelease'), exitCode=outcome['exitCode'], errors=errors))
        if created:
            try:
                copied = root_record('LOCK-RELEASED.json', load(OUT / 'LOCK-RELEASED.json'))
                need(copied['sha256'] == release['sha256'], 'Root release readback differs')
            except BaseException as error:
                outcome['exitCode'] = 1
                errors.append('Post-release Root custody: ' + repr(error))
                emit(OUT, 'POST-RELEASE-CUSTODY-FAILURE.json', dict(errors=errors, removedIndices=removed, release=release))
        emit(OUT, 'TERMINAL-STATUS.json', dict(status='CLOSED0' if outcome['exitCode'] == 0 else 'FAILED_NO_REPLAY',
             exitCode=outcome['exitCode'], errors=errors, result=result_pin, release=release, removedIndices=removed))
        print(json.dumps(dict(RESULT=result_pin, RELEASE=release, exitCode=outcome['exitCode'], errors=errors)), flush=True)
    return outcome['exitCode']


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    for name in ['pins-sha256', 'council', 'council-sha256', 'admission', 'admission-sha256']:
        parser.add_argument('--' + name, required=True)
    raise SystemExit(main(parser.parse_args()))
