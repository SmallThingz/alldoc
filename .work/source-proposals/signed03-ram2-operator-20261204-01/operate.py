import datetime, fcntl, hashlib, json, os, stat, sys, time, traceback
from pathlib import Path

sys.dont_write_bytecode = True
B = Path('/dev/shm/alldoc-control8a-build-c64cc5a')
OUT = Path(__file__).resolve().parent
SRC = B/'resource-root-recovery-20261204/signed03-ram2-source-20261204'
REPO = Path('/workspace/alldoc')
KEEP = REPO/'.work/qualification/signed03-ram2-retirement-custody-20261204-01'
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
ADOPT = REPO/'.work/coordination/production-20261204/SIGNED03-RAM2-RESTORE-CONTRACT-ADOPTION.json'
PDF = REPO/'.work/coordination/production-20261204/PDF-RTL-R4-CANONICAL-ADOPTION.json'
FIXTURE = REPO/'.work/coordination/production-20261204/FIXTURE-TEARDOWN-CANONICAL-ADOPTION.json'
EXPECTED = {
    SRC/'PROTOCOL.json': 'fb1870a67e23f2802d2512405b34b9e5336f6fd0563de2d9f36df7a60cccb993',
    SRC/'VISIBILITY-ADDENDUM-01.json': 'eff388764b5b8273723f4e59e98d71b337c76d77807e7c26c81625a5aaa45987',
    SRC/'review/COUNCIL-NEWTON.json': '3575e1a54ec2232a5ba523fc7dc8447536103f8a2ed61ccc340df84ff51dbc06',
    SRC/'review/COUNCIL-NEWTON-ADDENDUM-01.json': '6f4ec0f3b1eb81871eb1efa96a3a50abd838b0c9a262a9ca771969a5bc3cd10e',
    ADOPT: '36716587ff5f26cf082599ef4a2f894a693f2d260393d77445173b05630f509b',
    PDF: 'f829d99e42eb36b9dbbe26b7e281ecfb7da7510232e6fb557b1444dc6555fa02',
    FIXTURE: '002520ddeccead5ad2e55b3ea19e725837fadf35e2891d677683fdef0036e645',
    B/'signed03-current-consumer-visibility-turing-20261204-01/CLOSED-CONSUMER-STATUS-JOIN.json': '1326c85723740e42236d187e06800362c986024f78f3de2f2ff74ba2b9801cd1',
}
REMOVED = []

def need(ok, message):
    if not ok:
        raise RuntimeError(message)

def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()

def load(path):
    return json.loads(Path(path).read_bytes())

def sig(s):
    return (s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns,
            stat.S_IMODE(s.st_mode), s.st_uid, s.st_gid, s.st_nlink, s.st_blocks * 512)

def pin(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Physical file required: ' + str(p))
    fd = os.open(p, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd, 'rb') as f:
        s = os.fstat(f.fileno())
        need(stat.S_ISREG(s.st_mode), 'Regular file required: ' + str(p))
        h = hashlib.file_digest(f, 'sha256').hexdigest()
        need(sig(s) == sig(os.fstat(f.fileno())) == sig(p.lstat()), 'Changed during hash: ' + str(p))
    return dict(path=str(p), bytes=s.st_size, sha256=h)

def verify(row):
    actual = pin(row['path'])
    need(actual == {k: row[k] for k in ('path', 'bytes', 'sha256')}, 'Pin differs: ' + row['path'])
    return actual

def emit(parent, name, data):
    raw = (json.dumps(data, indent=2, sort_keys=True) + '\n').encode()
    p = parent/name
    fd = os.open(p, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'wb') as f:
        f.write(raw)
        f.flush()
        os.fsync(f.fileno())
    fd = os.open(parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    os.fsync(fd)
    os.close(fd)
    return pin(p)

def directory(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Directory alias: ' + str(p))
    s = p.lstat()
    need(stat.S_ISDIR(s.st_mode) and s.st_uid == 1000, 'Physical owned directory required')
    return dict(path=str(p), device=s.st_dev, inode=s.st_ino,
                uid=s.st_uid, gid=s.st_gid, mode=stat.S_IMODE(s.st_mode))

def availability():
    d = {'freeBytes': {p: os.statvfs(p).f_bavail * os.statvfs(p).f_frsize
                       for p in ['/workspace/alldoc', '/dev/shm']}}
    for name in ['memory.current', 'memory.max']:
        p = Path('/sys/fs/cgroup')/name
        if p.exists():
            d[name] = p.read_text().strip()
    return d

def visibility(paths):
    seen, jvms, unreadable = [], [], 0
    for proc in Path('/proc').iterdir():
        if not proc.name.isdigit() or int(proc.name) == os.getpid():
            continue
        try:
            argv = (proc/'cmdline').read_bytes().decode(errors='replace').split('\0')
            if argv and Path(argv[0]).name == 'java' and any(
                    word in a for a in argv for word in ['org.gradle.', 'GradleDaemon', 'KotlinCompileDaemon', 'kotlin.daemon']):
                jvms.append(int(proc.name))
            for entry in (proc/'fd').iterdir():
                try:
                    target = os.readlink(entry).removesuffix(' (deleted)')
                except OSError:
                    continue
                if target in paths:
                    seen.append(dict(pid=int(proc.name), kind='fd', path=target))
            for line in (proc/'maps').read_text().splitlines():
                if any(p in line for p in paths):
                    seen.append(dict(pid=int(proc.name), kind='map', line=line))
        except (OSError, ProcessLookupError):
            unreadable += 1
    return dict(utc=now(), selectedFDOrMaps=seen, visibleGradleKotlinPids=jvms,
                unreadableProcesses=unreadable, universalAbsenceClaimed=False)

def exact_raw(row):
    p = Path(row['path'])
    directory(p.parent)
    s = p.lstat()
    need(stat.S_ISREG(s.st_mode), 'Candidate must be regular')
    expected = (row['device'], row['inode'], row['bytes'], row['mtimeNs'], row['ctimeNs'],
                row['mode'], row['uid'], row['gid'], row['links'], row['allocatedBytes'])
    need(sig(s) == expected and s.st_nlink == 1 and s.st_uid == 1000, 'Exact candidate identity differs: ' + str(p))
    verify(row)
    need(sig(p.lstat()) == expected, 'Candidate changed after SHA')
    return expected

def snapshot_tree(root, expected=None):
    root = Path(root)
    dirs, rows, physical = [], {}, {}
    for folder, children, files in os.walk(root, followlinks=False):
        dirs.append(directory(folder))
        for child in children:
            directory(Path(folder)/child)
        for name in files:
            p = Path(folder)/name
            r = pin(p)
            rel = str(p.relative_to(root))
            rows[rel] = {k:r[k] for k in ['bytes', 'sha256']}
            physical[rel] = sig(p.lstat())
    if expected is not None:
        need(rows == expected, 'Qualified class bytes/membership differ: ' + str(root))
    def digest(obj):
        return hashlib.sha256(json.dumps(obj, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
    return dict(path=str(root), files=len(rows), canonicalSha256=digest(rows),
                physicalIdentitySha256=digest(physical), directories=dirs)

def copy_record(path, name=None):
    p = Path(path)
    before = pin(p)
    dest = KEEP/(name or p.name)
    fd = os.open(dest, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with p.open('rb') as src, os.fdopen(fd, 'wb') as dst:
        while block := src.read(1048576):
            dst.write(block)
        dst.flush()
        os.fsync(dst.fileno())
    after = pin(dest)
    need((before['bytes'], before['sha256']) == (after['bytes'], after['sha256']), 'Durable record readback differs')
    dfd = os.open(KEEP, os.O_RDONLY | os.O_DIRECTORY)
    os.fsync(dfd)
    os.close(dfd)
    return dict(source=before, retained=after)

def run():
    need(not (OUT/'START.json').exists() and not KEEP.exists(), 'Existing attempt must never be replayed')
    for p, h in EXPECTED.items():
        need(pin(p)['sha256'] == h, 'Reviewed authority changed: ' + str(p))
    protocol = load(SRC/'PROTOCOL.json')
    council = load(SRC/'review/COUNCIL-NEWTON.json')
    need(council['decision'] == 'ACCEPT' and council['contractAccepted'] is True and not council['findings'], 'Exact source council required')
    need(load(ADOPT)['adoptedContract'] == protocol['explicitRestoreBeforeReadContract'], 'Adopted contract mismatch')
    candidates = protocol['candidates']
    paths = [c['rawIdentity']['path'] for c in candidates]
    parent = B/'primary-r7-9aac-test39-signed-20261204-01'
    need(paths == [str(parent/'target-signed.apk'), str(parent/'tests-signed.apk')], 'Only exact two literal candidates allowed')
    need(sum(c['rawIdentity']['allocatedBytes'] for c in candidates) == 36855808, 'Exact allocation mismatch')
    old02 = B/'app-only-primary-0fe-current-20261204-01/.work/qualification/fresh-0fe-all59-test-compile-only-20261204-02'
    need(not old02.exists(), 'Superseded old-ABI02 phase exists; reconcile original operation')
    protected = {}
    def add(row):
        if row['path'] not in paths:
            clean = {k:row[k] for k in ('path','bytes','sha256')}
            need(row['path'] not in protected or protected[row['path']] == clean, 'Conflicting protected pin: ' + row['path'])
            protected[row['path']] = clean
    previous = load(B/'old-class-jar-operator-20261204-01/GUARDS-BEFORE.json')
    for r in previous['pins'] + previous['current0fe']['protectedPins']:
        add(r)
    for r in council['checkedMetadataPins']:
        add(r)
    for p in EXPECTED:
        add(pin(p))
    for p in [B/'old-class-jar-operator-20261204-01/CUSTODY.json', B/'old-class-jar-operator-20261204-01/LOCK-RELEASED.json',
              REPO/'.work/qualification/old-class-jar-recovery-custody-20261204-01/RETENTION.json',
              B/'sdk03-signed39-intake-sourceprep-20261204-01/execution-actual01/RESULT.json',
              B/'sdk03-signed39-intake-sourceprep-20261204-01/static-actual01/FIXTURE-ADMISSION.json']:
        add(pin(p))
    for authority in [PDF, FIXTURE]:
        for target in load(authority)['targets']:
            r = target['postimage']
            protected[r['path']] = {k:r[k] for k in ['path','bytes','sha256']}
    proofpaths = [B/'app-only-primary-0fe-current-20261204-01/.work/qualification/primary-0fe-ui-app-02/OUTPUT-BYTE-PROOF.json',
                  REPO/'.work/source-proposals/r7-primary-ui-app-consumer-prep-20261204/post-enospc-proof-20261204/execution/proof-01/OUTPUT-BYTE-PROOF.json']
    trees = []
    for p in proofpaths:
        pr = load(p)
        for rootkey, mapkey in [('appDestination','appFiles'), ('uiDestination','uiFiles')]:
            trees.append((pr[rootkey], pr[mapkey]))
        java = str(Path(pr['appDestination']).parents[3]/'javac/debug/compileDebugJavaWithJavac/classes')
        trees.append((java, pr['appJavaFiles']))
    scoped = load(B/'app-only-primary-0fe-current-20261204-01/SCOPED-INPUTS.json')
    for row in scoped['files']:
        add(row)
    fixed_folders = [parent, B/'sdk03-pair-custody-20261204-01',
        REPO/'.work/qualification/sdk03-pair-signed-reference-retained-20261204-01',
        REPO/'.work/qualification/old-class-jar-recovery-custody-20261204-01',
        B/'fresh-0fe-all59-compile-only-operator-20261204-01',
        B/'app-only-primary-0fe-current-20261204-01/.work/qualification/fresh-0fe-all59-test-compile-only-20261204-01']
    folder_layout = {}
    for folder in fixed_folders:
        directory(folder)
        folder_layout[str(folder)] = sorted(str(p.relative_to(folder)) for p in folder.rglob('*'))
        for p in folder.rglob('*'):
            if p.is_dir():
                directory(p)
            elif str(p) not in paths:
                add(pin(p))
    for p in [REPO/'.git/HEAD', REPO/'.git/index', REPO/'.git/packed-refs']:
        if p.exists():
            add(pin(p))
    for p in (REPO/'.git/refs').rglob('*'):
        if p.is_file():
            add(pin(p))
    toolchain = REPO/'.tmp/native-rust-public-1.99.1/toolchain/bin/rustc'
    if toolchain.exists():
        add(pin(toolchain))
    for variant in ['debug/generateDebugGlobalSynthetics', 'debugAndroidTest/generateDebugAndroidTestGlobalSynthetics']:
        add(dict(path=str(B/'primary-r7-9aac9002-app-output-20261204/intermediates/global_synthetics_dex'/variant/'classes.dex'),
                 bytes=104840, sha256='783102c9c2a13db908ad376ac228665fb444764dc7159bdf41ed137e9bab00d4'))
    pinned = list(protected.values())
    def bookends():
        return dict(pins=[verify(r) for r in pinned], currentClassTrees=[snapshot_tree(root, rows) for root,rows in trees])
    result = dict(status='FIXED_TWO_PREFLIGHT_REFUSED', exitCode=1, errors=[], actualFreedBytes=0)
    before = None
    retained = []
    rp = None
    start_time = time.monotonic()
    lockfd = os.open(LOCK, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        ls = os.fstat(lockfd)
        need(stat.S_ISREG(ls.st_mode) and (ls.st_dev,ls.st_ino)==(26,952175), 'Existing EXNB file identity changed')
        fcntl.flock(lockfd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BaseException:
        os.close(lockfd)
        raise
    try:
        available = availability()
        need(available['freeBytes']['/workspace/alldoc'] >= 1048576 and available['freeBytes']['/dev/shm'] >= 2097152,
             'Compact operation records do not fit actual two-filesystem availability')
        v = visibility(paths)
        need(not v['selectedFDOrMaps'] and not v['visibleGradleKotlinPids'], 'Visible selected reader or active Gradle/Kotlin job')
        states = [exact_raw(c['rawIdentity']) for c in candidates]
        parent_state = directory(parent)
        start = emit(OUT, 'START.json', dict(status='FIXED_TWO_EXNB_ADMITTED', utc=now(), pid=os.getpid(), parentPid=os.getppid(),
            resource=available, reservedRootMetadataBytes=1048576, reservedSHMMetadataBytes=2097152,
            scope='ONLY_FIXED_TWO_FILESYSTEM_OPERATOR_NOT_BUILD_ADMISSION', visibility=v,
            operator=pin(__file__), contractAdoption=pin(ADOPT), council=pin(SRC/'review/COUNCIL-NEWTON.json'),
            supersededOldABI02Unentered=True))
        print(json.dumps(dict(START=start,pid=os.getpid())), flush=True)
        before = bookends()
        gb = emit(OUT, 'GUARDS-BEFORE.json', before)
        KEEP.mkdir(mode=0o700)
        for p in list(EXPECTED) + [Path(__file__)]:
            retained.append(copy_record(p))
        retention = emit(KEEP, 'RETENTION.json', dict(records=retained, contract=protocol['explicitRestoreBeforeReadContract'],
            immutableKeeperEvidence=protocol['retainedRecoveryEvidence'], noPayloadArchiveOrCodecExecuted=True))
        v = visibility(paths)
        need(not v['selectedFDOrMaps'] and not v['visibleGradleKotlinPids'], 'Reader/JVM appeared before intent')
        intent = emit(OUT, 'INTENT.json', dict(status='FSYNCED_EXACT_TWO_LEAF_UNLINK_INTENT', start=start, candidates=candidates,
            parent=parent_state, guardsBefore=gb, retention=retention, visibility=v,
            restoreBeforeEveryFutureCloudPayloadRead=True, allDirectoriesAndOtherLeavesKeep=True))
        copy_record(OUT/'INTENT.json')
        free_before = availability()
        for c, expected in zip(candidates, states):
            row = c['rawIdentity']
            need(exact_raw(row)==expected, 'Immediate candidate changed')
            v = visibility(paths)
            need(not v['selectedFDOrMaps'] and not v['visibleGradleKotlinPids'], 'New visible selected reader/JVM')
            p = Path(row['path'])
            pfd = os.open(parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                need(directory(parent)==parent_state, 'Parent identity changed')
                fd = os.open(p.name, os.O_RDONLY | os.O_NOFOLLOW, dir_fd=pfd)
                with os.fdopen(fd,'rb') as f:
                    need(sig(os.fstat(f.fileno()))==expected, 'Last raw FD identity changed')
                    need(hashlib.file_digest(f,'sha256').hexdigest()==row['sha256'], 'Last raw SHA changed')
                    need(sig(os.fstat(f.fileno()))==sig(os.stat(p.name,dir_fd=pfd,follow_symlinks=False))==expected, 'Last raw/name identity differs')
                os.unlink(p.name, dir_fd=pfd)
                os.fsync(pfd)
                REMOVED.append(row)
            finally:
                os.close(pfd)
        free_after_unlink = availability()
        need(all(not os.path.lexists(p) for p in paths), 'Selected path not absent')
        need(directory(parent)==parent_state, 'Parent directory not preserved')
        for folder, expected_names in folder_layout.items():
            actual = sorted(str(p.relative_to(folder)) for p in Path(folder).rglob('*'))
            removed_rel = {str(Path(p).relative_to(folder)) for p in paths if Path(p).is_relative_to(folder)}
            need(actual == [x for x in expected_names if x not in removed_rel], 'Unexpected folder transition: ' + folder)
        after = bookends()
        need(before==after, 'Critical protected bookends differ')
        ga = emit(OUT,'GUARDS-AFTER.json',dict(matches=True,state=after))
        custody = emit(OUT,'CUSTODY.json',dict(status='FIXED_SIGNED03_TWO_RAW_APKS_ABSENT_EXACT_RESTORE_REQUIRED',
            utc=now(), removed=REMOVED, immutableKeeperEvidence=protocol['retainedRecoveryEvidence'],
            contract=protocol['explicitRestoreBeforeReadContract'], fullRestoreBudget=protocol['fullRestorePeakNotJustNativeFloor'],
            adoption=pin(ADOPT), sourceCouncil=pin(SRC/'review/COUNCIL-NEWTON.json'), durableRetention=retention,
            guardsAfter=ga, allDirectoriesAndOtherLeavesKept=True, originalHistoryUnchanged=True,
            noInodeTimeContinuityClaim=True, retiredSHMAllocatedBytes=sum(r['allocatedBytes'] for r in REMOVED),
            retiredLogicalBytes=sum(r['bytes'] for r in REMOVED), immediateFreeBefore=free_before,
            immediateFreeAfter=free_after_unlink, noCodecOrBuildOrDeviceExecuted=True))
        result.update(status='FIXED_TWO_RETIREMENT_CLOSED0', exitCode=0, actualFreedBytes=36855808,
            retiredLogicalBytes=36852915, custody=custody, guardsMatch=True, protectedFileCount=len(pinned),
            protectedClassFileCount=sum(t['files'] for t in after['currentClassTrees']),
            allDirectoriesKept=True, rawPathsAbsent=paths, immediateFreeBefore=free_before,
            immediateFreeAfter=free_after_unlink, intent=intent)
    except BaseException as error:
        result['errors'].append(type(error).__name__+': '+str(error))
        result['traceback']=traceback.format_exc()
        result['actualRemovedLeaves']=REMOVED
        result['actualRemovedAllocatedBytes']=sum(r['allocatedBytes'] for r in REMOVED)
        if before is not None:
            try:
                result['guardsMatch']=bookends()==before
            except BaseException as guard_error:
                result['guardError']=repr(guard_error)
    finally:
        result.update(pid=os.getpid(), utc=now(), elapsedSeconds=time.monotonic()-start_time, availabilityAfter=availability())
        try:
            rp=emit(OUT,'RESULT.json',result)
            if KEEP.exists():
                for name in ['CUSTODY.json','RESULT.json']:
                    if (OUT/name).exists():
                        copy_record(OUT/name)
        finally:
            fcntl.flock(lockfd,fcntl.LOCK_UN)
            os.close(lockfd)
            release=emit(OUT,'LOCK-RELEASED.json',dict(released=True,utc=now(),pid=os.getpid(),result=rp,errors=result['errors']))
        if KEEP.exists():
            copy_record(OUT/'LOCK-RELEASED.json')
        print(json.dumps(dict(RESULT=rp,RELEASE=release,status=result['status'],errors=result['errors'])),flush=True)
    return result['exitCode']

if __name__=='__main__':
    sys.exit(run())
