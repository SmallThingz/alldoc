#!/usr/bin/env python3
"""Exact R7 worktree adoption/owned rollback; stdlib only, no Git or build actions."""
import argparse
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import os
from pathlib import Path
import stat
import sys

ROOT = Path('/workspace/alldoc')
HERE = ROOT / '.work/source-proposals/shared-ui-cbafb22-20261204/adoption-operation'
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
RUN = HERE / 'transaction-01'
SCOPE = 'r7-guarded-canonical-adoption-operation'
PUBLIC = 'third_party/native-ui/public-updates/cbafb22/'
TARGETS = (
    'scripts/bootstrap-native-ui.py', 'scripts/native-ui-attribution.py',
    'scripts/native-ui-notices.py', 'scripts/test_bootstrap_native_ui.py',
    'scripts/update-native-ui-pin.py', 'third_party/native-ui/assets/native-ui-notices.txt',
    PUBLIC + 'source-layer.json',
    PUBLIC + 'src/main/kotlin/smallthingz/ui/components/NativeAnchoredDropdown.kt',
    PUBLIC + 'src/main/kotlin/smallthingz/ui/components/NativeBackPreview.kt',
    PUBLIC + 'src/main/kotlin/smallthingz/ui/components/NativeDropdown.kt',
    PUBLIC + 'src/main/kotlin/smallthingz/ui/components/NativeModalOverlay.kt',
    PUBLIC + 'src/main/res/values/native_component_ids.xml', 'third_party/native-ui/source.json')
PROTECTED = ('.git/HEAD', '.git/index', 'README.md', 'docs/STATE.md', 'docs/UI_REFERENCE.md',
    'app/src/main/assets/diagrams/viz-global.js', 'native/render/QUALIFICATION.md',
    'app/src/main/java/app/smallthingz/alldoc/ui/ReaderUiTrace.kt')
IDENTITY = ('path', 'bytes', 'sha256', 'blob', 'mode', 'device', 'inode', 'links', 'mtimeNs', 'ctimeNs')
OWNED = ('bytes', 'sha256', 'blob', 'mode', 'device', 'inode', 'links', 'mtimeNs')


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def utc():
    return datetime.now(timezone.utc).isoformat()


def chain(path):
    path = Path(path)
    require(path.is_absolute() and '..' not in path.parts, 'absolute normalized path required')
    for parent in reversed(path.parents):
        require(stat.S_ISDIR(parent.lstat().st_mode) and not parent.is_symlink(), 'aliased parent: ' + str(parent))


def read_file(path):
    path = Path(path)
    chain(path)
    first = path.lstat()
    require(stat.S_ISREG(first.st_mode) and first.st_nlink == 1 and first.st_size <= 4 * 1024**2,
            'regular single-link bounded file required: ' + str(path))
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        opened = os.fstat(fd)
        require((opened.st_dev, opened.st_ino) == (first.st_dev, first.st_ino), 'input replaced')
        chunks, count = [], 0
        while True:
            block = os.read(fd, 65536)
            if not block:
                break
            count += len(block)
            require(count <= first.st_size, 'input grew')
            chunks.append(block)
        last = os.fstat(fd)
    finally:
        os.close(fd)
    named = path.lstat()
    keys = ('st_dev', 'st_ino', 'st_mode', 'st_nlink', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    require(count == first.st_size and all(getattr(first, k) == getattr(last, k) == getattr(named, k) for k in keys),
            'input changed during read: ' + str(path))
    data = b''.join(chunks)
    row = dict(path=str(path), bytes=len(data), sha256=hashlib.sha256(data).hexdigest(),
        blob=hashlib.sha1(b'blob ' + str(len(data)).encode() + b'\0' + data).hexdigest(),
        mode=stat.S_IMODE(first.st_mode), device=first.st_dev, inode=first.st_ino,
        links=first.st_nlink, mtimeNs=first.st_mtime_ns, ctimeNs=first.st_ctime_ns)
    return row, data


def matches(actual, expected, keys):
    return all(actual[k] == expected[k] for k in keys)


def verify(row, exact=False):
    actual, data = read_file(row['path'])
    keys = IDENTITY if exact else ('path', 'bytes', 'sha256', 'blob')
    require(matches(actual, row, keys), 'guard differs: ' + row['path'])
    return actual, data


def state(name):
    path = ROOT / name
    if not os.path.lexists(path):
        return dict(path=str(path), absent=True)
    return read_file(path)[0]


def before_matches(name, expected):
    actual = state(name)
    return actual == expected if expected.get('absent') else not actual.get('absent') and matches(actual, expected, IDENTITY)


def content_matches(actual, expected):
    return not actual.get('absent') and matches(actual, expected, ('bytes', 'sha256', 'blob', 'mode', 'links'))


def sync_dir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def write_new(path, data, mode=0o600):
    chain(path)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, mode)
    try:
        os.fchmod(fd, mode)
        view = memoryview(data)
        while view:
            view = view[os.write(fd, view):]
        os.fsync(fd)
    finally:
        os.close(fd)
    sync_dir(path.parent)
    return read_file(path)[0]


def emit(path, value):
    data = (json.dumps(value, indent=2, sort_keys=True) + '\n').encode()
    temporary = path.with_name(path.name + '.tmp')
    require(not os.path.lexists(path), 'receipt already exists: ' + str(path))
    write_new(temporary, data)
    os.replace(temporary, path)
    sync_dir(path.parent)
    return read_file(path)[0]


def journal(event, **fields):
    path = RUN / 'JOURNAL.jsonl'
    data = (json.dumps(dict(utc=utc(), event=event, **fields), sort_keys=True) + '\n').encode()
    fd = os.open(path, os.O_WRONLY | os.O_APPEND | os.O_NOFOLLOW)
    try:
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, 'journal identity')
        view = memoryview(data)
        while view:
            view = view[os.write(fd, view):]
        os.fsync(fd)
    finally:
        os.close(fd)


def approval(args):
    require(Path(__file__).absolute() == HERE / 'adopt.py' and HERE.resolve() == HERE, 'operation location')
    source_row, source_data = read_file(HERE / 'SOURCE-PINS.json')
    source = json.loads(source_data)
    receipt_row, receipt_data = read_file(args.acceptance)
    require(receipt_row['sha256'] == args.acceptance_sha256, 'acceptance SHA differs')
    receipt = json.loads(receipt_data)
    require(source['state'] == 'SEALED_PRIVATE_OPERATION_UNEXECUTED' and receipt['decision'] == 'ACCEPT'
            and receipt['scope'] == SCOPE, 'exact operation source council required')
    expected = dict(source['bundle'], **{'SOURCE-PINS.json': source_row})
    for name, row in expected.items():
        actual, _ = verify(row)
        require(receipt['sha256'].get(name) == actual['sha256'], 'council bundle differs: ' + name)
    guards = json.loads((HERE / 'GUARDS.json').read_text())
    require(guards['root'] == str(ROOT) and guards['lock'] == str(LOCK)
            and set(guards['targets']) == set(TARGETS) and set(guards['protected']) == set(PROTECTED)
            and not set(TARGETS) & set(PROTECTED), 'exact operation scope')
    return guards, dict(source=source_row, council=receipt_row)


def check_inputs(g):
    seal = json.loads(verify(g['evidence']['candidateSeal'])[1])
    require(set(seal['canonicalChanges']) == set(TARGETS), 'candidate target set differs')
    for name in TARGETS:
        expected, bound = seal['canonicalChanges'][name], g['targets'][name]
        require(all(expected['after'][k] == bound['candidate'][k] for k in ('path', 'bytes', 'sha256', 'blob')),
                'candidate/seal join differs: ' + name)
        require(bool(expected['before'].get('absent')) == bool(bound['before'].get('absent')),
                'preimage absence join differs: ' + name)
        if not bound['before'].get('absent'):
            require(all(expected['before'][k] == bound['before'][k] for k in ('path', 'bytes', 'sha256', 'blob')),
                    'preimage/seal join differs: ' + name)
    for row in g['protected'].values():
        verify(row, exact=True)
    for row in g['evidence'].values():
        verify(row)
    for row in g['targets'].values():
        verify(row['candidate'], exact=True)
    result = json.loads(verify(g['evidence']['hostResult'])[1])
    terminal = json.loads(verify(g['evidence']['hostTerminal'])[1])
    cleanup = json.loads(verify(g['evidence']['hostCleanup'])[1])
    readback = json.loads(verify(g['evidence']['hostReadback'])[1])
    require(result['status'] == 'HOST37_PASS' and result['exitCode'] == 0 and result['sourceUnchanged'] is True
            and result['counts'] == dict(testsRun=37, failures=0, errors=0, skipped=0)
            and terminal['exitCode'] == 0 and terminal['discovered'] == 37
            and cleanup['exists'] is False and cleanup['removedOwnedEmptyRoot'] is True
            and readback['status'] == 'READBACK_CONFIRMED_HOST37_PASS', 'HOST37 eligibility differs')


def directory_row(path):
    info = path.lstat()
    require(stat.S_ISDIR(info.st_mode) and not path.is_symlink(), 'real directory required')
    return dict(path=str(path), device=info.st_dev, inode=info.st_ino, mode=stat.S_IMODE(info.st_mode))


def parents(g, create=False):
    for relative, expected in g['existingParents'].items():
        require(expected['device'] == g['rootDevice'], 'parent on different filesystem')
        require(directory_row(ROOT / relative) == expected, 'parent directory differs: ' + relative)
    for relative in g['newParents']:
        path = ROOT / relative
        if not create:
            require(not os.path.lexists(path), 'new parent unexpectedly exists: ' + relative)
            continue
        require(not os.path.lexists(path), 'new parent appeared: ' + relative)
        chain(path)
        journal('DIRECTORY_INTENT', path=str(path))
        path.mkdir(mode=0o755)
        sync_dir(path.parent)
        journal('DIRECTORY_CREATED', identity=directory_row(path))


def prepare(g, authority):
    require(not os.path.lexists(RUN), 'attempt already exists; preserve/reconcile it')
    for name, row in g['targets'].items():
        require(before_matches(name, row['before']), 'preimage differs: ' + name)
    parents(g)
    RUN.mkdir(mode=0o700)
    sync_dir(HERE)
    for name in ('staged', 'backups', 'restore'):
        (RUN / name).mkdir(mode=0o700)
    write_new(RUN / 'JOURNAL.jsonl', b'')
    emit(RUN / 'START.json', dict(utc=utc(), pid=os.getpid(), authority=authority, scope=SCOPE))
    ready = dict(authority=authority, files={})
    for index, name in enumerate(TARGETS):
        spec = g['targets'][name]
        _, data = verify(spec['candidate'], exact=True)
        staged = write_new(RUN / 'staged' / str(index), data, spec['installMode'])
        require(staged['device'] == g['rootDevice'], 'staging must share target filesystem')
        if not spec['before'].get('absent'):
            require(staged['inode'] != spec['before']['inode'], 'canonical replacement must use a new inode')
        backup = None
        if not spec['before'].get('absent'):
            _, old = verify(spec['before'], exact=True)
            backup = write_new(RUN / 'backups' / str(index), old, spec['installMode'])
        ready['files'][name] = dict(before=spec['before'], staged=staged, backup=backup)
    ready_pin = emit(RUN / 'READY.json', ready)
    journal('PREPARED', files=len(ready['files']), ready=ready_pin)
    return ready


def created_directories():
    result = []
    for line in read_file(RUN / 'JOURNAL.jsonl')[1].splitlines():
        try:
            value = json.loads(line)
        except (ValueError, UnicodeDecodeError):
            continue  # A crash can leave a partial last event; never infer ownership from it.
        if value.get('event') == 'DIRECTORY_CREATED':
            result.append(value['identity'])
    return result


def read_ready():
    prepared = []
    for line in read_file(RUN / 'JOURNAL.jsonl')[1].splitlines():
        try:
            event = json.loads(line)
        except (ValueError, UnicodeDecodeError):
            continue
        if event.get('event') == 'PREPARED':
            prepared.append(event)
    require(len(prepared) == 1, 'one durable preparation record required')
    ready = json.loads(verify(prepared[0]['ready'])[1])
    require(set(ready['files']) == set(TARGETS), 'rollback target set differs')
    for index, name in enumerate(TARGETS):
        row = ready['files'][name]
        require(row['staged']['path'] == str(RUN / 'staged' / str(index)), 'staged rollback path differs')
        if row['backup'] is not None:
            require(row['backup']['path'] == str(RUN / 'backups' / str(index)), 'backup rollback path differs')
    return ready


def rollback(g, ready):
    outcomes = []
    for index, name in reversed(list(enumerate(TARGETS))):
        row = ready['files'][name]
        try:
            current = state(name)
            owned = not current.get('absent') and matches(current, row['staged'], OWNED)
            if owned:
                journal('ROLLBACK_INTENT', target=name, current=current)
                if row['before'].get('absent'):
                    require(matches(state(name), current, IDENTITY), 'rollback target changed')
                    (ROOT / name).unlink()
                else:
                    _, data = verify(row['backup'])
                    restore = RUN / 'restore' / str(index)
                    require(not os.path.lexists(restore), 'restore artifact exists; preserve/reconcile')
                    write_new(restore, data, g['targets'][name]['installMode'])
                    require(matches(state(name), current, IDENTITY), 'rollback target changed')
                    os.replace(restore, ROOT / name)
                sync_dir((ROOT / name).parent)
                restored = state(name)
                require(restored.get('absent') if row['before'].get('absent') else content_matches(restored, row['before']),
                        'rollback preimage verification failed')
                journal('ROLLED_BACK', target=name, after=restored)
                outcomes.append(dict(target=name, status='RESTORED_OWN_POSTIMAGE'))
            elif (bool(current.get('absent')) if row['before'].get('absent')
                  else content_matches(current, row['before'])):
                outcomes.append(dict(target=name, status='PREIMAGE_ALREADY_PRESENT'))
            else:
                outcomes.append(dict(target=name, status='CONCURRENT_OR_UNOWNED_STATE_PRESERVED', current=current))
        except BaseException as error:
            outcomes.append(dict(target=name, status='ROLLBACK_FAILURE_PRESERVED', error=repr(error)))
    for identity in reversed(created_directories()):
        path = Path(identity['path'])
        try:
            require(path.relative_to(ROOT).as_posix() in g['newParents'], 'directory outside new-parent list')
            if path.exists() and directory_row(path) == identity and not any(path.iterdir()):
                path.rmdir()
                sync_dir(path.parent)
                journal('EMPTY_OWN_DIRECTORY_REMOVED', path=str(path))
        except BaseException as error:
            outcomes.append(dict(path=str(path), status='DIRECTORY_PRESERVED', error=repr(error)))
    return outcomes


def apply(g, authority):
    ready = None
    result = dict(status='FAILED_BEFORE_CANONICAL_WRITES', authority=authority, startedUtc=utc())
    try:
        ready = prepare(g, authority)
        check_inputs(g)
        parents(g, create=True)
        for name in TARGETS:
            check_inputs(g)
            row = ready['files'][name]
            require(before_matches(name, row['before']), 'target changed before install: ' + name)
            verify(row['staged'], exact=True)
            journal('INSTALL_INTENT', target=name, staged=row['staged'], before=row['before'])
            os.replace(row['staged']['path'], ROOT / name)
            sync_dir((ROOT / name).parent)
            actual = state(name)
            require(matches(actual, row['staged'], OWNED), 'installed identity differs: ' + name)
            journal('INSTALLED', target=name, after=actual)
        check_inputs(g)
        after = {name: state(name) for name in TARGETS}
        require(all(not after[name].get('absent') and matches(after[name], ready['files'][name]['staged'], OWNED)
                    for name in TARGETS), 'final installed postimages differ')
        result.update(status='ADOPTED_EXACT_13_WORKTREE_FILES', after=after)
    except BaseException as error:
        result['firstFailure'] = type(error).__name__ + ': ' + str(error)
        if ready is not None:
            result['rollback'] = rollback(g, ready)
            result['status'] = 'FAILED_WITH_OWNED_ROLLBACK_ATTEMPTED'
    finally:
        result['completedUtc'] = utc()
        result['protectedAfter'] = {}
        for name, expected in g['protected'].items():
            try:
                actual = read_file(expected['path'])[0]
                result['protectedAfter'][name] = dict(actual=actual, matches=matches(actual, expected, IDENTITY))
            except BaseException as error:
                result['protectedAfter'][name] = dict(matches=False, error=repr(error))
        result['protectedBookendsMatch'] = all(row['matches'] for row in result['protectedAfter'].values())
        if not result['protectedBookendsMatch']:
            result.setdefault('firstFailure', 'Final protected bookend mismatch; no protected file was rewritten')
            result['status'] = 'FAILED_FINAL_PROTECTED_BOOKEND'
        if RUN.exists():
            try:
                emit(RUN / 'RESULT-APPLY.json', result)
            except BaseException as receipt_error:
                result['receiptFailure'] = repr(receipt_error)
                print(json.dumps(result, sort_keys=True), file=sys.stderr)
                raise
    return result


def main(args):
    guards, authority = approval(args)
    fd = os.open(LOCK, os.O_RDONLY | os.O_NOFOLLOW)
    acquired = False
    try:
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and (info.st_dev, info.st_ino) ==
                (guards['lockIdentity']['device'], guards['lockIdentity']['inode']), 'shared lock identity differs')
        named = LOCK.lstat()
        require((named.st_dev, named.st_ino) == (info.st_dev, info.st_ino), 'shared lock name changed')
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        acquired = True
        named = LOCK.lstat()
        require((named.st_dev, named.st_ino) == (info.st_dev, info.st_ino), 'shared lock name changed after admission')
        try:
            check_inputs(guards)
            if args.apply:
                result = apply(guards, authority)
            else:
                require(RUN.is_dir() and RUN.resolve() == RUN and not (RUN / 'RESULT-ROLLBACK.json').exists(),
                        'rollback attempt unavailable')
                ready = read_ready()
                require(ready['authority']['source'] == authority['source'], 'rollback source authority differs')
                require(all(ready['files'][name]['before'] == guards['targets'][name]['before'] for name in TARGETS),
                        'rollback preimage authority differs')
                outcomes = rollback(guards, ready)
                complete = all(row['status'] in ('RESTORED_OWN_POSTIMAGE', 'PREIMAGE_ALREADY_PRESENT') for row in outcomes)
                bookend_error = None
                try:
                    check_inputs(guards)
                except BaseException as error:
                    bookend_error = repr(error)
                result = dict(status='EXPLICIT_OWNED_ROLLBACK_COMPLETE' if complete else 'EXPLICIT_ROLLBACK_CONFLICT_PRESERVED',
                              utc=utc(), authority=authority, rollback=outcomes)
                if bookend_error is not None:
                    result.update(status='EXPLICIT_ROLLBACK_GUARD_FAILURE', firstFailure=bookend_error)
                emit(RUN / 'RESULT-ROLLBACK.json', result)
            print(json.dumps(result, sort_keys=True))
            return 0 if result['status'] in ('ADOPTED_EXACT_13_WORKTREE_FILES', 'EXPLICIT_OWNED_ROLLBACK_COMPLETE') else 1
        finally:
            fcntl.flock(fd, fcntl.LOCK_UN)
    finally:
        os.close(fd)
        if acquired and RUN.is_dir():
            emit(RUN / ('LOCK-RELEASED-APPLY.json' if args.apply else 'LOCK-RELEASED-ROLLBACK.json'),
                 dict(utc=utc(), pid=os.getpid(), released=True, lock=str(LOCK), authority=authority))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument('--apply', action='store_true')
    action.add_argument('--rollback', action='store_true')
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    args = parser.parse_args()
    try:
        sys.exit(main(args))
    except BaseException as error:
        if isinstance(error, SystemExit):
            raise
        print(json.dumps(dict(status='REFUSED_OR_RECEIPT_FAILURE', error=repr(error), utc=utc())), file=sys.stderr)
        sys.exit(1)
