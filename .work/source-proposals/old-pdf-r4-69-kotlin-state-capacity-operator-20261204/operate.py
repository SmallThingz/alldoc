"""Finite old69 derived KGP-state retirement. Turing is the sole future operator."""
import argparse
import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import stat
import sys
import traceback

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent


def need(ok, message):
    if not ok:
        raise RuntimeError(message)


def utc():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def identity(s):
    return dict(dev=s.st_dev, inode=s.st_ino, bytes=s.st_size,
                allocatedBytes=s.st_blocks * 512, mode=stat.S_IMODE(s.st_mode),
                uid=s.st_uid, gid=s.st_gid, nlink=s.st_nlink,
                mtimeNs=s.st_mtime_ns, ctimeNs=s.st_ctime_ns)


def pin(path):
    p = Path(path)
    need(p.resolve(strict=True) == p, 'Physical file required')
    with os.fdopen(os.open(p, os.O_RDONLY | os.O_NOFOLLOW), 'rb') as f:
        before = os.fstat(f.fileno())
        need(stat.S_ISREG(before.st_mode), 'Regular file required')
        sha = hashlib.file_digest(f, 'sha256').hexdigest()
        need(identity(before) == identity(os.fstat(f.fileno())) == identity(p.lstat()),
             'File changed during full read')
    return dict(path=str(p), bytes=before.st_size, sha256=sha)


def read(row):
    actual = pin(row['path'])
    need(actual == row, 'Exact pin differs: ' + row['path'])
    raw = Path(row['path']).read_bytes()
    need(len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256']
         and pin(row['path']) == actual, 'JSON changed during parse')
    return json.loads(raw)


def initialize(args):
    source_pin = pin(HERE / 'PINS.json')
    need(source_pin['sha256'] == args.source_sha256, 'Exact frozen packet required')
    source = read(source_pin)
    need(source['sourceRoot'] == str(HERE), 'Literal source root differs')
    for row in source['files']:
        need(pin(row['path']) == row, 'Frozen source leaf differs')
    b = read(source['bindings'])
    council_pin = pin(args.council)
    need(council_pin['sha256'] == args.council_sha256, 'Council SHA differs')
    council = read(council_pin)
    need(council['decision'] == 'ACCEPT' and council['scope'] == b['scope']
         and council['findings'] == [] and council['sourcePacketPins'] == source_pin,
         'Exact independent CODE/source council required')
    for row in b['definitions'].values():
        need(pin(row['path']) == row, 'Maintained definitions changed')
    authority = read(b['memoryAuthority'])
    need(authority['decision'] == 'ACCEPT' and
         [r for r in authority['code'] if r['path'] == b['definitions']['memory']['path']]
         == [b['definitions']['memory']], 'Shared memory algorithm association differs')
    # Pinned maintained definitions only. Their __main__ bodies are never invoked.
    M = runpy.run_path(b['definitions']['mapping']['path'])
    memory = runpy.run_path(b['definitions']['memory']['path'])
    return source, source_pin, b, council_pin, M, memory


def tree_check(root, manifest, remaining=None, full=True):
    need(root.resolve(strict=True) == root, 'Physical state root required')
    specs = {r['relative']: r for r in manifest['directories']}
    expected = {r['relative']: r for r in manifest['files']}
    if remaining is not None:
        expected = {k: v for k, v in expected.items() if k in remaining}
    files, directories = set(), set()
    for folder, children, names in os.walk(root, followlinks=False):
        p = Path(folder)
        rel = p.relative_to(root).as_posix()
        need(rel in specs and p.resolve(strict=True) == p, 'Unexpected/aliased state directory')
        s, old = p.lstat(), specs[rel]['identity']
        need(stat.S_ISDIR(s.st_mode) and all(identity(s)[k] == old[k]
             for k in ('dev', 'inode', 'mode', 'uid', 'gid', 'nlink')),
             'KEEP directory identity changed')
        directories.add(rel)
        for child in children:
            need(stat.S_ISDIR((p / child).lstat().st_mode), 'Directory alias refused')
        for name in names:
            q = p / name
            relfile = q.relative_to(root).as_posix()
            need(relfile in expected, 'Extra state leaf')
            row = expected[relfile]
            s = q.lstat()
            need(stat.S_ISREG(s.st_mode) and s.st_uid == s.st_gid == 1000
                 and s.st_nlink == 1 and identity(s) == row['identity'], 'State identity changed')
            if full:
                need(pin(q)['sha256'] == row['sha256'] and identity(q.lstat()) == row['identity'],
                     'Whole state SHA/identity changed')
            files.add(relfile)
    need(files == set(expected) and directories == set(specs) and len(directories) == 10,
         'Exact state membership changed')
    return dict(files=len(files), directories=10, allDirectoriesKept=True)


def class_tree(M, root, rows):
    root = Path(root)
    M['directory'](root)
    actual = set()
    for p in root.rglob('*'):
        need(not p.is_symlink(), 'Class tree alias')
        if p.is_file():
            rel = p.relative_to(root).as_posix()
            need(rel in rows, 'Unexpected class/module file')
            M['verify'](dict(path=str(p), **rows[rel]))
            actual.add(rel)
        else:
            need(p.is_dir(), 'Unexpected class tree type')
    need(actual == set(rows), 'Class/module membership differs')
    return dict(path=str(root), files=len(rows),
                mapSha256=hashlib.sha256(json.dumps(rows, sort_keys=True).encode()).hexdigest())


def guards(M, b, admission, frozen_rows):
    frozen = [M['verify'](row) for row in frozen_rows]
    plan = read(b['protection'])
    pins = [M['verify'](r) for r in plan['pins'] + plan['actualStorageRecords'] +
            plan['retainedStoragePins'] + b['currentConsumerPins'] + b['recoveryPins'] +
            admission['preservationPins']]
    app, tests, ui = (M['read'](plan[k]) for k in ('appProof', 'testFiles', 'uiProof'))
    trees = [class_tree(M, app['appDestination'], app['appFiles']),
             class_tree(M, app['appJavaDestination'], app['appJavaFiles']),
             class_tree(M, ui['uiDestination'], ui['uiFiles'])]
    for output in tests['outputs']:
        rows = {r['relativePath']: dict(bytes=r['bytes'], sha256=r['sha256']) for r in output['files']}
        trees.append(class_tree(M, output['path'], rows))
    old_root = Path(plan['old2010Root'])
    M['directory'](old_root)
    descendants = list(old_root.rglob('*'))
    need(all(p.is_dir() and not p.is_symlink() for p in descendants)
         and len(descendants) + 1 == plan['old2010DirectoriesKeep'], 'Actual old2010 absence changed')
    need(all(not os.path.lexists(p) for p in plan['mustRemainAbsent']),
         'Archived signed1382/inventory raw name reappeared')
    old_dirs = [M['directory'](p) for p in sorted([old_root] + descendants)]
    return dict(frozen=frozen, pins=pins, trees=trees, watch=[M['pin'](p) for p in plan['watchAtEntry']],
                old2010Files=0, old2010Directories=old_dirs,
                archivedRawNamesAbsent=plan['mustRemainAbsent'])


def check_consumers(M, b, a):
    rows = a['currentConsumers']
    need(isinstance(rows, list) and {r['path'] for r in b['currentConsumerPins']} <=
         {r['path'] for r in rows}, 'Named current consumers omitted')
    observed = []
    for row in rows:
        observed.append(M['verify'](row))
        need(b['candidateRoot'].encode() not in Path(row['path']).read_bytes(),
             'Named consumer requires selected state; reconcile exact reader first')
    return observed


def admit(M, memory, b, source_pin, args, phase, result):
    ap = M['pin'](args.admission)
    need(ap['sha256'] == args.admission_sha256, 'Admission SHA differs')
    a = M['read'](ap)
    need(a['decision'] == 'ACCEPT' and a['scope'] == b['scope'] and
         a['sourcePinsSha256'] == source_pin['sha256'] and a['phase'] == str(phase)
         and a['consumersReleased'] is True and a['allLiveOutputsCharged'] is True,
         'Fresh source-bound phase/reader admission required')
    now = datetime.datetime.now(datetime.timezone.utc)
    issued, expires = (datetime.datetime.fromisoformat(a[k]) for k in ('issuedAt', 'expiresAt'))
    need(issued.tzinfo and expires.tzinfo and issued <= now < expires
         and 0 < (expires-issued).total_seconds() <= 300, 'Fresh finite admission required')
    for k in ('additionalBytesRequired', 'reserveBytes'):
        need(set(a[k]) == {'/workspace/alldoc', '/dev/shm'} and
             all(type(v) is int and v >= 0 for v in a[k].values()), 'Typed two-FS ledger required')
    need(a['recordMaxBytes'] == b['recordMaxBytes'] and
         a['directoryMaxBytes'] == b['directoryMaxBytes'] and
         a['closureReserveBytes'] == b['closureReserveBytes'], 'Reviewed record/dir caps differ')
    for area, fs in (('root', '/workspace/alldoc'), ('shm', '/dev/shm')):
        need(a['additionalBytesRequired'][fs] >= b['recordMaxBytes'][area] +
             b['directoryMaxBytes'][area] and a['reserveBytes'][fs] >= b['reserveBytes'][fs],
             'Complete growth/reserve omitted')
    need(type(a['rssBudgetBytes']) is int and a['rssBudgetBytes'] >= b['rssBudgetBytes']
         and type(a['memoryMaxBytes']) is int and a['memoryMaxBytes'] > 0,
         'Full RSS/actual cgroup maximum required')
    full = a['rssBudgetBytes'] + sum(a['additionalBytesRequired'].values()) + sum(a['reserveBytes'].values())
    need(type(a['additionalMemoryBytesRequired']) is int and a['additionalMemoryBytesRequired'] == full,
         'Full unchanged RSS plus both FS growth/reserves required')
    free = M['free_bytes']()
    need(all(free[fs] >= a['additionalBytesRequired'][fs] + a['reserveBytes'][fs] for fs in free),
         'Fresh two-FS plan does not fit')
    witness = memory['memory_plan'](a)
    result['memoryAdmission'] = witness
    M['emit'](phase, 'MEMORY-PLAN.json', witness, 'shm', a)
    need(witness['fits'] is True and witness['additionalMemoryBytesRequired'] == full,
         'Shared cache-aware full memory plan refused')
    need(isinstance(a['preservationPins'], list), 'Named additional keeper list required')
    return a, ap, free


def main(args):
    source, sp, b, cp, M, memory = initialize(args)
    root, phase, keeper = (Path(b[k]) for k in ('candidateRoot', 'phase', 'keeper'))
    manifest = read(b['manifest'])
    need(manifest['root'] == str(root) and manifest['fileCount'] == 139 and
         manifest['logicalBytes'] == 7971813 and manifest['potentialShmFileAllocatedBytes'] == 8294400,
         'Exact literal old69 derived-state scope required')
    admission_pin = pin(args.admission)
    need(admission_pin['sha256'] == args.admission_sha256, 'Exact frozen admission required')
    frozen_rows = source['files'] + [sp, cp, admission_pin] + list(b['definitions'].values())
    need(not phase.exists() and not keeper.exists(), 'Never replay an existing turn')
    lock = open(b['lock'], 'rb')  # Never create/replace the shared lock.
    acquired = started = False
    removed = []
    result = dict(status='PREFLIGHT_REFUSAL', exitCode=1, errors=[],
                  actualSHMAllocatedRetired=0, actualFreedBytesClaimedBeforeClosure=0)
    a = None
    rp = None
    try:
        M['verify_shared_lock'](lock, b)
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        acquired = True
        M['verify_shared_lock'](lock, b)
        for row in frozen_rows:
            need(M['verify'](row) == row, 'Frozen source/definition/council/admission differs under EXNB')
        M['track_directory'](phase.parent)
        phase.mkdir(mode=0o700)
        M['fsync_dir'](phase.parent)
        M['track_directory'](phase, new=True)
        # Read the ledger before bounded emission, without a local memory-model fork.
        ledger_pin = M['pin'](args.admission)
        need(ledger_pin['sha256'] == args.admission_sha256, 'Admission changed')
        a = M['read'](ledger_pin)
        a, ap, free = admit(M, memory, b, sp, args, phase, result)
        need(ap == admission_pin, 'Admission differs from the frozen under-lock row')
        visibility = M['process_visibility'](str(root))
        need(not visibility['observed'] and not visibility['activeOwnJvms'], 'Visible reader/compiler; defer')
        consumers = check_consumers(M, b, a)
        tree_check(root, manifest)
        before = guards(M, b, a, frozen_rows)
        M['emit'](phase, 'GUARDS-BEFORE.json', before, 'shm', a)
        start = M['emit'](phase, 'START.json', dict(utc=utc(), pid=os.getpid(), source=sp,
            council=cp, admission=ap, visibility=visibility, consumers=consumers, available=free,
            selectedFiles=139, directoriesKeep=10, potentialShmBytes=8294400), 'shm', a)
        started = True
        print(json.dumps(dict(START=start, pid=os.getpid())), flush=True)
        M['track_directory'](keeper.parent)
        M['track_directory'](keeper, new=True)
        keeper.mkdir(mode=0o700)
        M['fsync_dir'](keeper.parent)  # Publish the keeper name durably before any unlink.
        retained = []
        for row in frozen_rows:
            prefix = 'source-' if Path(row['path']).parent == HERE else 'external-'
            destination = keeper / (prefix + Path(row['path']).name)
            if any(x['retained']['path'] == str(destination) for x in retained):
                need([x['original'] for x in retained if x['retained']['path'] == str(destination)] == [row],
                     'Custody name collision')
                continue
            M['verify'](row)
            copied = M['copy_record'](row['path'], destination, a)
            need(copied['original'] == row and copied['retained']['path'] == str(destination)
                 and all(copied['retained'][k] == row[k] for k in ('bytes', 'sha256')),
                 'Root custody does not match the expected frozen source row')
            retained.append(copied)
        intent = dict(utc=utc(), source=sp, council=cp, admission=ap, retained=retained,
            manifest=b['manifest'], regeneration=b['regeneration'], exactLeafCount=139,
            all10DirectoriesKeep=True, rawCacheByteKeeper=False, noUTDOrByteRegenerationGuarantee=True)
        M['emit'](keeper, 'INTENT.json', intent, 'root', a)
        M['emit'](phase, 'INTENT.json', intent, 'shm', a)
        M['directory_costs'](b, a)
        tree_check(root, manifest)
        need(guards(M, b, a, frozen_rows) == before, 'Pre-unlink critical bookends differ')
        check_consumers(M, b, a)
        visibility = M['process_visibility'](str(root))
        need(not visibility['observed'] and not visibility['activeOwnJvms'], 'New reader/compiler')
        M['verify_shared_lock'](lock, b)
        witness = memory['memory_plan'](a)
        M['emit'](phase, 'MEMORY-BEFORE-UNLINK.json', witness, 'shm', a)
        need(witness['fits'] is True, 'Fresh pre-unlink full memory plan refused')
        need(all(M['free_bytes']()[fs] >= a['reserveBytes'][fs] for fs in a['reserveBytes']),
             'Reserved closure headroom lost')
        free_before = M['free_bytes']()
        for index, row in enumerate(manifest['files']):
            M['verify_shared_lock'](lock, b)
            p = root / row['relative']
            need(p.parent.resolve(strict=True) == p.parent, 'Selected parent alias')
            parent = os.open(p.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                s = os.stat(p.name, dir_fd=parent, follow_symlinks=False)
                need(stat.S_ISREG(s.st_mode) and identity(s) == row['identity'], 'Last leaf identity differs')
                with os.fdopen(os.open(p.name, os.O_RDONLY | os.O_NOFOLLOW, dir_fd=parent), 'rb') as f:
                    need(identity(os.fstat(f.fileno())) == row['identity'], 'Last opened FD differs')
                    need(hashlib.file_digest(f, 'sha256').hexdigest() == row['sha256'], 'Last whole SHA differs')
                    need(identity(os.fstat(f.fileno())) == identity(os.stat(p.name, dir_fd=parent,
                         follow_symlinks=False)) == row['identity'], 'Last FD/name generation differs')
                os.unlink(p.name, dir_fd=parent)
                removed.append(index)  # Successful mutation is recorded BEFORE parent fsync can fail.
                os.fsync(parent)
            finally:
                os.close(parent)
        after_tree = tree_check(root, manifest, remaining=set())
        M['verify_shared_lock'](lock, b)
        after = guards(M, b, a, frozen_rows)
        need(after == before, 'Critical source/product/keeper bookends differ')
        M['emit'](phase, 'GUARDS-AFTER.json', dict(state=after, matches=True), 'shm', a)
        need(len(removed) == 139, 'Incomplete exact retirement')
        result.update(status='EXACT_OLD69_KGP_STATE_139_RETIRED_DATA_VERIFIED', exitCode=0,
            guardsMatch=True, afterTree=after_tree, freeBeforeUnlinks=free_before,
            freeAfterUnlinks=M['free_bytes'](), actualSHMAllocatedRetired=8294400)
    except BaseException as exc:
        result['exitCode'] = 1
        result['errors'].append(repr(exc))
        result['traceback'] = traceback.format_exc()
    finally:
        result.update(utc=utc(), pid=os.getpid(), removedIndices=removed,
            actualRemovedLeaves=len(removed),
            actualObservedAbsent=[i for i, r in enumerate(manifest['files']) if not os.path.lexists(root/r['relative'])],
            actualUnlinkedAllocation=sum(manifest['files'][i]['identity']['allocatedBytes'] for i in removed),
            rawCacheByteKeeper=False, ordinaryKGPRegenerationMayRecompileAndRegrow=True,
            whole2010RestoreContractUnchanged=True, noAutomaticRetry=True, wholeAPKFundingClaim=False)
        closure_errors = []
        release_pin = None
        try:
            if acquired:
                M['verify_shared_lock'](lock, b)
            if phase.exists() and a is not None:
                custody = dict(status=result['status'], removedIndices=removed, manifest=b['manifest'],
                    regeneration=b['regeneration'], preserveJar431e=True, all10DirectoriesKeep=True,
                    rawCacheByteKeeper=False, fullByteCacheRegenerationClaim=False,
                    futureRecompileRegrowthMustBeBudgeted=True, noAutomaticRetry=True)
                M['emit'](phase, 'CUSTODY.json', custody, 'shm', a, closing=True)
                if keeper.exists():
                    M['emit'](keeper, 'CUSTODY.json', custody, 'root', a, closing=True)
                rp = M['emit'](phase, 'RESULT.json', result, 'shm', a, closing=True)
                if keeper.exists():
                    M['emit'](keeper, 'RESULT.json', result, 'root', a, closing=True)
                M['directory_costs'](b, a)
        except BaseException as exc:
            closure_errors.append(repr(exc))
        finally:
            try:
                if acquired:
                    M['verify_shared_lock'](lock, b)
                    fcntl.flock(lock, fcntl.LOCK_UN)
            except BaseException as exc:
                closure_errors.append(repr(exc))
            finally:
                try:
                    lock.close()
                except BaseException as exc:
                    closure_errors.append(repr(exc))
        release = dict(utc=utc(), pid=os.getpid(), released=acquired and lock.closed,
                       result=rp, bodyExitCode=result['exitCode'], closureErrors=list(closure_errors))
        if phase.exists() and a is not None:
            try:
                release_pin = M['emit'](phase, 'LOCK-RELEASED.json', release, 'shm', a, closing=True)
                if keeper.exists():
                    M['emit'](keeper, 'LOCK-RELEASED.json', release, 'root', a, closing=True)
            except BaseException as exc:
                closure_errors.append(repr(exc))
            # Root gets a body-close record, never a premature final CLOSED0.
            # The sole final terminal is emitted last in SHM, after all Root writes.
            if keeper.exists():
                try:
                    M['emit'](keeper, 'BODY-CLOSURE.json', dict(utc=utc(), result=rp,
                        release=release_pin, bodyExitCode=result['exitCode'],
                        finalStatusControlledByShmTerminalAndProcess=True,
                        closureErrors=list(closure_errors)), 'root', a, closing=True)
                    M['directory_costs'](b, a)
                except BaseException as exc:
                    closure_errors.append(repr(exc))
            terminal = dict(utc=utc(), pid=os.getpid(), result=rp, release=release_pin,
                exitCode=1 if closure_errors or result['exitCode'] else 0,
                status='CLOSED1' if closure_errors or result['exitCode'] else 'CLOSED0',
                bodyStatus=result['status'], removedIndices=removed, closureErrors=list(closure_errors),
                actualUnlinkedAllocation=result['actualUnlinkedAllocation'], noAutomaticRetry=True)
            try:
                M['emit'](phase, 'TERMINAL.json', terminal, 'shm', a, closing=True)
            except BaseException as exc:
                closure_errors.append(repr(exc))
        print(json.dumps(dict(result=rp, release=release_pin, bodyStatus=result['status'],
                             removed=len(removed), closureErrors=closure_errors)), flush=True)
    return 1 if closure_errors or result['exitCode'] else 0


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    for name in ('source-sha256', 'council', 'council-sha256', 'admission', 'admission-sha256'):
        parser.add_argument('--' + name, required=True)
    raise SystemExit(main(parser.parse_args()))
