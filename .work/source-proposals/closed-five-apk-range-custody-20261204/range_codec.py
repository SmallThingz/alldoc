"""Source-only lossless range codec; no CLI, file creation, ZIP inspection or retirement.

Caller pins the whole-member DATA proof and owns authenticated custody/lifecycle,
open FDs, durable recipe/map/intent, absent-only restoration and final publication.
Never publish yielded bytes until this generator terminates successfully.
"""
import hashlib
import os
from pathlib import Path
import stat

CHUNK = 65536

def require(ok, why):
    if not ok:
        raise ValueError(why)

def generation(fd, row):
    path = Path(row['path'])
    require(path.resolve(strict=True) == path, 'symlink/alias input path')
    opened, named = os.fstat(fd), path.lstat()
    fields = ('device', 'inode', 'mode', 'uid', 'gid', 'nlink', 'bytes', 'mtimeNs', 'ctimeNs')
    def values(s):
        return (s.st_dev, s.st_ino, s.st_mode, s.st_uid, s.st_gid, s.st_nlink,
                s.st_size, s.st_mtime_ns, s.st_ctime_ns)
    require(stat.S_ISREG(opened.st_mode) and stat.S_ISREG(named.st_mode) and opened.st_nlink == 1,
            'physical single-link regular input required')
    require(values(opened) == values(named) == tuple(row[k] for k in fields), 'FD/name generation differs')

def chunks(fd, offset, length):
    require(type(offset) is int and type(length) is int and offset >= 0 and length > 0, 'invalid range')
    require(offset + length <= os.fstat(fd).st_size, 'range outside input')
    while length:
        block = os.pread(fd, min(CHUNK, length), offset)
        require(bool(block), 'truncated range')
        yield block
        offset += len(block)
        length -= len(block)

def check_full_pin(fd, row):
    generation(fd, row)
    digest = hashlib.sha256()
    for block in chunks(fd, 0, row['bytes']):
        digest.update(block)
    require(digest.hexdigest() == row['sha256'], 'full input SHA differs')
    generation(fd, row)

def validate_recipe(recipe, proved_ranges):
    require(recipe['schema'] == 1 and recipe['format'] == 'ordered-byte-ranges-v1', 'unsupported recipe')
    target = recipe['candidate']
    require(type(target['bytes']) is int and target['bytes'] > 0, 'invalid target size')
    require(recipe['expectedRestoredBytes'] == target['bytes'] and
            recipe['expectedRestoredSha256'] == target['sha256'], 'target identity differs')
    # proved_ranges is the exact caller-pinned future DATA map, not guessed ZIP identity.
    proofs = set()
    for proof in proved_ranges:
        require(proof['wholeCompressedPayload'] is True and proof['rawByteEquality'] is True,
                'whole compressed range equality proof missing')
        require(proof['targetSha256'] == target['sha256'] and
                proof['keeperSha256'] == recipe['keeper']['sha256'], 'foreign proof cohort')
        proofs.add((proof['targetOffset'], proof['keeperOffset'], proof['bytes'], proof['sha256']))
    cursor = 0
    for piece in recipe['pieces']:
        kind, offset, length = piece['kind'], piece['offset'], piece['bytes']
        require(kind in ('keeper', 'literal') and type(offset) is int and type(length) is int and
                offset >= 0 and length > 0 and type(piece['outputOffset']) is int and
                piece['outputOffset'] == cursor, 'gap/overlap/order/invalid piece')
        require(offset + length <= recipe['keeper' if kind == 'keeper' else 'literalPool']['bytes'],
                'piece exceeds pinned input')
        if kind == 'keeper':
            require((cursor, offset, length, piece['sha256']) in proofs, 'unproved base payload range')
        cursor += length
        require(cursor <= target['bytes'], 'target overrun')
    require(cursor == target['bytes'], 'incomplete target coverage')

def restore_chunks(recipe, proved_ranges, keeper_fd, literal_fd, original_fd=None):
    """Keep caller FDs open. Compare original pre-unlink; after unlink validate exact restored SHA.

    This yields bytes only. It does not create/publish an output or authorize unlink.
    The caller must retain unpublished partial output if any final check fails.
    """
    validate_recipe(recipe, proved_ranges)
    check_full_pin(keeper_fd, recipe['keeper'])
    check_full_pin(literal_fd, recipe['literalPool'])
    if original_fd is not None:
        generation(original_fd, recipe['candidate'])
    whole = hashlib.sha256()
    cursor = 0
    for piece in recipe['pieces']:
        source = keeper_fd if piece['kind'] == 'keeper' else literal_fd
        digest = hashlib.sha256()
        for block in chunks(source, piece['offset'], piece['bytes']):
            if original_fd is not None:
                require(os.pread(original_fd, len(block), cursor) == block, 'original raw byte mismatch')
            digest.update(block); whole.update(block); cursor += len(block)
            yield block
        require(digest.hexdigest() == piece['sha256'], 'piece SHA differs')
    require(cursor == recipe['expectedRestoredBytes'] and
            whole.hexdigest() == recipe['expectedRestoredSha256'], 'whole restored size/SHA differs')
    check_full_pin(keeper_fd, recipe['keeper'])
    check_full_pin(literal_fd, recipe['literalPool'])
    if original_fd is not None:
        generation(original_fd, recipe['candidate'])
