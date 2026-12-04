"""Fixed two-APP COPY/VERIFY source. Inert on import; no CLI or retirement.

The caller owns admission, named EXNB, source/consumer/custody councils and raw
records. archive_session keeps original/base/pool descriptors open until exit.
Every original must still be present at exit. Any later retirement needs a
separate reviewed procedure, fresh whole proof and descriptors held throughout.
"""
from contextlib import ExitStack, contextmanager
import hashlib
import json
import os
from pathlib import Path
import stat
import types

BASE = '/dev/shm/alldoc-prod-a78-fullpair-signed01/target-signed.apk'
TARGETS = {
    '59a': ('/dev/shm/alldoc-prod-59a-fullpair-signed01/target-signed.apk',
            'c5123b077dd1a77515fca40937891254b649c9d8ea954f125597233118bfecec'),
    '680': ('/dev/shm/alldoc-prod-680-fullpair-signed01/target-signed.apk',
            'cd4c29d75166b72840d5d1e37dd2d002ff37b63883289545618807728a2bbd28'),
}
BASE_SHA = 'ff782fe886a52dd7d56e487517fa456757a1d0f297d81998654e7d5277bdc28d'
MEASUREMENT_PIN = dict(
    path='/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/closed-five-apk-range-custody-20261204/range-measurement-actual01.json',
    bytes=931840, sha256='927d66c3d28cffd096b74767a0359f62c22439148c819c2c43bc2d1485c4bbd6')
CODEC_PIN = dict(
    path='/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/closed-five-apk-range-custody-20261204/range_codec.py',
    bytes=5179, sha256='a823820105f92dcacff4982ea2d302def6e3f8ce8f14d8f9fd8801c4dd595dc7')
DESTINATION = Path('/workspace/alldoc/.work/qualification/closed-two-app-range-retained-20261204-01')
CHUNK = 65536
JSON_LIMIT = 1048576
POOL_LIMIT = 3995127


def require(ok, why):
    if not ok:
        raise ValueError(why)


def read_pin(pin, limit=2097152):
    p = Path(pin['path'])
    require(p.is_absolute() and p.resolve(strict=True) == p, 'pinned path alias')
    with p.open('rb') as stream:
        before = os.fstat(stream.fileno())
        require(stat.S_ISREG(before.st_mode) and before.st_size <= limit, 'pinned input type/limit')
        raw = stream.read(limit + 1)
        after = os.fstat(stream.fileno())
    named = p.lstat()
    sig = lambda s: (s.st_dev, s.st_ino, s.st_size, s.st_mtime_ns, s.st_ctime_ns)
    require(sig(before) == sig(after) == sig(named), 'pinned input changed')
    require(len(raw) == pin['bytes'] and hashlib.sha256(raw).hexdigest() == pin['sha256'],
            'pinned input bytes/SHA differ')
    return raw


def open_read(path):
    return os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NOATIME)


def write_all(fd, data):
    view = memoryview(data)
    while view:
        n = os.write(fd, view)
        require(n > 0, 'short output write')
        view = view[n:]


def file_row(path, fd, sha):
    s = os.fstat(fd)
    return dict(path=str(path), device=s.st_dev, inode=s.st_ino, mode=s.st_mode,
                uid=s.st_uid, gid=s.st_gid, nlink=s.st_nlink, bytes=s.st_size,
                allocatedBytes=s.st_blocks * 512, mtimeNs=s.st_mtime_ns,
                ctimeNs=s.st_ctime_ns, sha256=sha)


def sync_dir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def create_bytes(path, raw, limit):
    require(len(raw) <= limit, 'output exceeds priced bound')
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    try:
        write_all(fd, raw)
        os.fchmod(fd, 0o400)
        os.fsync(fd)
    finally:
        os.close(fd)
    pin = dict(path=str(path), bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())
    require(read_pin(pin) == raw, 'JSON reopen differs')
    return pin


def create_json(path, value):
    raw = (json.dumps(value, sort_keys=True, indent=2) + '\n').encode()
    return create_bytes(path, raw, JSON_LIMIT)


def validate_roles(ledger, verdict, ledger_pin, report_pin, selected):
    require(ledger['measurement'] == verdict['measurement'] == report_pin, 'role DATA join differs')
    require(verdict['decision'] == 'ACCEPT_TWO_APP_RANGE_COPY_VERIFICATION' and
            verdict['scope'] == 'closed-two-app-range-custody' and
            verdict['roleLedger'] == ledger_pin and verdict['allowUnlink'] is False,
            'exact consumer copy/verify verdict missing')
    require(ledger['selectedPairs'] == verdict['selectedPairs'] == selected, 'role subset differs')
    require(ledger['baseKeep'] is True, 'permanent base not protected')
    for pair in selected:
        row = ledger['roles'][pair]
        require((row['path'], row['sha256']) == TARGETS[pair], 'role target differs')
        require(row['current'] is False and row['rollback'] is False and
                row['unknownRole'] is False and row['activeConsumer'] is False and
                row['historicalConsumersRequireWholeOldPathRestore'] is True and
                row['supersedingRoleEvidence'] is not None,
                'current/rollback/unknown/active or unsupported role: KEEP')


def selected_rows(report, selected):
    require(report['base']['path'] == BASE and report['base']['sha256'] == BASE_SHA, 'wrong base')
    require(type(selected) is list and 0 < len(selected) <= 2 and
            selected == sorted(set(selected)) and all(p in TARGETS for p in selected), 'wrong subset')
    rows = []
    for pair in selected:
        found = [r for r in report['results'] if r['target']['path'] == TARGETS[pair][0]]
        require(len(found) == 1 and found[0]['target']['sha256'] == TARGETS[pair][1], 'wrong target')
        require(found[0]['keeper'] == report['base'], 'row keeper differs')
        rows.append((pair, found[0]))
    return rows


def construct_archive(codec, base, rows, base_fd, target_fds, destination):
    """Production construction core; tests use tiny exact synthetic rows/FDs.

    No ZIP parsing. Each literal complement is copied once (no speculative
    cross-target dedup). Root cost is bounded by the measured complement sum.
    Full signed-byte reconstruction is streamed, not repacked or resigned.
    """
    require(not destination.exists(), 'exclusive archive destination already exists')
    require(destination.parent.resolve(strict=True) == destination.parent, 'archive parent alias')
    os.mkdir(destination, 0o700)
    sync_dir(destination.parent)
    pool_path = destination / 'literals.bin'
    pool_fd = os.open(pool_path, os.O_RDWR | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    drafts, pool_hash, pool_size = [], hashlib.sha256(), 0
    try:
        codec.check_full_pin(base_fd, base)
        for pair, row in rows:
            target = row['target']
            codec.generation(target_fds[pair], target)
            proofs = row['matchingRanges']
            by_target = {p['targetOffset']: p for p in proofs}
            require(len(by_target) == len(proofs), 'duplicate target proof offset')
            pieces, cursor, used = [], 0, set()
            for part in row['coverage']:
                length = part['bytes']
                require(type(length) is int and length > 0 and part['outputOffset'] == cursor and
                        cursor + length <= target['bytes'], 'coverage gap/overlap/bounds')
                if part['kind'] == 'keeper':
                    proof = by_target[cursor]
                    require(proof['bytes'] == length, 'coverage/proof length differs')
                    pieces.append(dict(kind='keeper', offset=proof['keeperOffset'], bytes=length,
                                       outputOffset=cursor, sha256=proof['sha256']))
                    used.add(cursor)
                else:
                    require(part['kind'] == 'literal', 'unknown piece kind')
                    offset, h = pool_size, hashlib.sha256()
                    for block in codec.chunks(target_fds[pair], cursor, length):
                        require(pool_size + len(block) <= POOL_LIMIT, 'literal pool bound exceeded')
                        write_all(pool_fd, block)
                        h.update(block)
                        pool_hash.update(block)
                        pool_size += len(block)
                    pieces.append(dict(kind='literal', offset=offset, bytes=length,
                                       outputOffset=cursor, sha256=h.hexdigest()))
                cursor += length
            require(cursor == target['bytes'] and used == set(by_target), 'incomplete coverage/proofs')
            drafts.append((pair, row, pieces))
        os.fchmod(pool_fd, 0o400)
        os.fsync(pool_fd)
        pool = file_row(pool_path, pool_fd, pool_hash.hexdigest())
    finally:
        os.close(pool_fd)
    # All subsequent pool reads use this reopened, pinned, readonly descriptor.
    pool_fd = open_read(pool_path)
    try:
        codec.check_full_pin(pool_fd, pool)
        recipes = []
        for pair, row, pieces in drafts:
            recipe = dict(schema=1, format='ordered-byte-ranges-v1', candidate=row['target'],
                          keeper=base, literalPool=pool, pieces=pieces,
                          expectedRestoredBytes=row['target']['bytes'],
                          expectedRestoredSha256=row['target']['sha256'])
            recipe_pin = create_json(destination / (pair + '-recipe.json'), recipe)
            # Decode the reopened serialized recipe, and exhaust the real codec.
            reopened = json.loads(read_pin(recipe_pin))
            count = 0
            for block in codec.restore_chunks(reopened, row['matchingRanges'], base_fd,
                                              pool_fd, target_fds[pair]):
                count += len(block)
            require(count == row['target']['bytes'], 'full reconstruction not exhausted')
            recipes.append(dict(pair=pair, recipe=recipe_pin, original=row['target'],
                                fullStreamShaAndOriginalRawCompare=True))
        sync_dir(destination)
        codec.check_full_pin(base_fd, base)
        codec.check_full_pin(pool_fd, pool)
        for pair, row in rows:
            codec.generation(target_fds[pair], row['target'])
        return dict(pool=pool, recipes=recipes, fullReconstructionVerified=True,
                    originalsKeep=True, unlinkPerformed=False, shmFreedBytes=0)
    finally:
        os.close(pool_fd)


@contextmanager
def archive_session(report_pin, codec_pin, selected, ledger_pin, consumer_verdict_pin, builder_pin):
    """Future reviewed operator call; all actual role/admission cells unbound now.

    COPY/VERIFY ONLY. A successful return authorizes no deletion or gain credit.
    The operator must preserve its own raw command/result/terminal/release and
    Source bookends, then obtain actual custody/consumer review before retirement.
    """
    require(report_pin == MEASUREMENT_PIN and codec_pin == CODEC_PIN, 'unreviewed DATA/codec source')
    require(builder_pin['path'] == str(Path(__file__).resolve()), 'builder source association differs')
    raw_report = read_pin(report_pin)
    raw_codec = read_pin(codec_pin, 65536)
    raw_builder = read_pin(builder_pin, 65536)
    raw_ledger = read_pin(ledger_pin, 131072)
    raw_verdict = read_pin(consumer_verdict_pin, 131072)
    report, ledger, verdict = map(json.loads, (raw_report, raw_ledger, raw_verdict))
    validate_roles(ledger, verdict, ledger_pin, report_pin, selected)
    require(verdict['builderSource'] == builder_pin, 'consumer verdict builder source differs')
    evidence = [(pair, ledger['roles'][pair]['supersedingRoleEvidence']) for pair in selected]
    raw_evidence = [(pair, pin, read_pin(pin, 131072)) for pair, pin in evidence]
    rows = selected_rows(report, selected)
    codec = types.ModuleType('pinned_range_codec')
    exec(compile(raw_codec, codec_pin['path'], 'exec'), codec.__dict__)
    with ExitStack() as stack:
        base_fd = open_read(BASE)
        stack.callback(os.close, base_fd)
        target_fds = {}
        for pair, row in rows:
            fd = open_read(row['target']['path'])
            stack.callback(os.close, fd)
            target_fds[pair] = fd
        summary = construct_archive(codec, report['base'], rows, base_fd, target_fds, DESTINATION)
        custody_inputs = {}
        for name, pin, raw, limit in [
                ('MEASUREMENT.json', report_pin, raw_report, JSON_LIMIT),
                ('range_codec.py.data', codec_pin, raw_codec, 65536),
                ('builder.py.data', builder_pin, raw_builder, 65536),
                ('ROLE-LEDGER.json', ledger_pin, raw_ledger, 131072),
                ('CONSUMER-VERDICT.json', consumer_verdict_pin, raw_verdict, 131072)]:
            custody_inputs[name] = dict(original=pin,
                retained=create_bytes(DESTINATION / name, raw, limit))
        for pair, pin, raw in raw_evidence:
            custody_inputs[pair + '-role-evidence.json'] = dict(original=pin,
                retained=create_bytes(DESTINATION / (pair + '-role-evidence.json'), raw, 131072))
        summary.update(measurement=report_pin, codec=codec_pin, roleLedger=ledger_pin,
                       consumerVerdict=consumer_verdict_pin, selectedPairs=selected,
                       custodyInputs=custody_inputs,
                       restoreContract='Whole exact original SHM path, bytes, mode, UID/GID before historical readers; absent-only exclusive restore, no Root execution or input rebind')
        summary_pin = create_json(DESTINATION / 'COPY-VERIFY-MANIFEST.json', summary)
        sync_dir(DESTINATION)
        sync_dir(DESTINATION.parent)
        # Base and literal physical descriptors stay live over caller durability
        # and actual-result publication. No output is safe to use before here.
        pool_fd = open_read(summary['pool']['path'])
        stack.callback(os.close, pool_fd)
        codec.check_full_pin(pool_fd, summary['pool'])
        yield dict(manifest=summary_pin, summary=summary)
        codec.check_full_pin(base_fd, report['base'])
        codec.check_full_pin(pool_fd, summary['pool'])
        for pair, row in rows:
            codec.generation(target_fds[pair], row['target'])
        # Pin rechecks include same-buffer JSON reads; no source receipt rewrite.
        for pin in (report_pin, codec_pin, ledger_pin, consumer_verdict_pin, builder_pin, summary_pin):
            read_pin(pin)
        for _, pin in evidence:
            read_pin(pin, 131072)
