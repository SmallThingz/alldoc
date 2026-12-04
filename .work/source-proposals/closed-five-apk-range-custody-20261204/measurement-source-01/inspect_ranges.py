"""Read-only raw ZIP payload measurement API. No CLI, extraction, pool or archive writer.

The later reviewed caller owns the fixed ten-input allowlist, Source pins, physical
FDs and actual funded two-FS/RSS admission before invoking any function here.
Existing whole-file SHA evidence is not recomputed by this measurement stage.
"""
import hashlib
import itertools
import os
import struct
import zipfile

from range_codec import generation, chunks, require

MAX_ENTRIES = 4096
MAX_NAMES_BYTES = 1048576
MAX_CENTRAL_BYTES = 8388608

def bounded_end_record(fd, size):
    tail = os.pread(fd, min(size, 65557), max(0,size-65557))
    candidates = []
    start = 0
    while True:
        offset = tail.find(b'PK\x05\x06',start)
        if offset < 0: break
        if offset+22 <= len(tail):
            fields = struct.unpack_from('<4s4H2IH',tail,offset)
            if offset+22+fields[-1] == len(tail): candidates.append(fields)
        start = offset+1
    require(len(candidates) == 1, 'missing/ambiguous end record; KEEP')
    sig,disk,central_disk,on_disk,total,central_bytes,central_offset,comment = candidates[0]
    require(disk == central_disk == 0 and on_disk == total and total < 65535 and
            total <= MAX_ENTRIES and central_bytes <= MAX_CENTRAL_BYTES and
            central_offset+central_bytes <= size, 'split/ZIP64/unbounded directory; KEEP')

def digest_range(fd, offset, length):
    digest = hashlib.sha256()
    if length:
        for block in chunks(fd, offset, length):
            digest.update(block)
    return digest.hexdigest()

def index_payloads(fd, row):
    generation(fd, row)
    bounded_end_record(fd,row['bytes'])  # Bound directory allocation before ZipFile constructs its index.
    entries = []
    # ZipFile reads only the container directory. It never opens/decompresses a member.
    with os.fdopen(os.dup(fd), 'rb') as stream, zipfile.ZipFile(stream) as archive:
        infos = sorted(archive.infolist(), key=lambda item: item.header_offset)
        require(len(infos) <= MAX_ENTRIES, 'entry count exceeds bounded DATA scope; KEEP')
        require(sum(len(item.filename.encode('utf-8')) for item in infos) <= MAX_NAMES_BYTES,
                'member names exceed bounded DATA scope; KEEP')
        require(len({item.filename for item in infos}) == len(infos), 'duplicate/ambiguous member name')
        require(0 <= archive.start_dir <= row['bytes'] and row['bytes']-archive.start_dir <= MAX_CENTRAL_BYTES,
                'central directory/trailer outside bounded DATA scope; KEEP')
        end = 0
        for item in infos:
            require(item.header_offset >= end and not item.flag_bits & 1, 'overlap/encryption unsupported; KEEP')
            header = os.pread(fd, 30, item.header_offset)
            require(len(header) == 30, 'truncated local header')
            sig, version, flags, method, tm, dt, crc, compressed, plain, name_len, extra_len = struct.unpack('<4s5H3I2H', header)
            require(sig == b'PK\x03\x04' and (flags,method) == (item.flag_bits,item.compress_type),
                    'local/central member disagreement')
            require(compressed != 0xffffffff and plain != 0xffffffff and
                    item.compress_size <= 0xffffffff and item.file_size <= 0xffffffff,
                    'ZIP64 outside initial bounded scope; KEEP')
            if not flags & 8:
                require((crc,compressed,plain) == (item.CRC,item.compress_size,item.file_size),
                        'local/central sizes or CRC differ')
            name = os.pread(fd, name_len, item.header_offset+30)
            require(len(name) == name_len and name.decode('utf-8' if flags & 2048 else 'cp437') == item.filename,
                    'local/central name differs')
            start = item.header_offset + 30 + name_len + extra_len
            end = start + item.compress_size
            require(start <= end <= archive.start_dir, 'payload exceeds directory boundary')
            entries.append(dict(name=item.filename, offset=start, bytes=item.compress_size,
                method=method, crc=item.CRC, uncompressedBytes=item.file_size,
                sha256=digest_range(fd,start,item.compress_size)))
    generation(fd,row)
    return dict(source=row,entries=entries,knownWholeShaReusedNotRehashed=True)

def raw_equal(target_fd, target, keeper_fd, keeper):
    if target['bytes'] != keeper['bytes'] or target['sha256'] != keeper['sha256'] or not target['bytes']:
        return False
    digest = hashlib.sha256()
    for left,right in itertools.zip_longest(chunks(target_fd,target['offset'],target['bytes']),
            chunks(keeper_fd,keeper['offset'],keeper['bytes'])):
        if left is None or right is None or left != right:
            return False
        digest.update(left)
    require(digest.hexdigest() == target['sha256'], 'range content changed after index')
    return True

def measure_target(target_fd, target_index, keeper_fd, keeper_index):
    target, keeper = target_index['source'], keeper_index['source']
    generation(target_fd,target); generation(keeper_fd,keeper)
    lookup = {}
    for item in keeper_index['entries']:
        lookup.setdefault((item['bytes'],item['sha256']),[]).append(item)
    proofs = []
    for item in target_index['entries']:
        for other in lookup.get((item['bytes'],item['sha256']),[]):
            if raw_equal(target_fd,item,keeper_fd,other):
                proofs.append(dict(targetSha256=target['sha256'],keeperSha256=keeper['sha256'],
                    targetOffset=item['offset'],keeperOffset=other['offset'],bytes=item['bytes'],
                    sha256=item['sha256'],targetMember=item['name'],keeperMember=other['name'],
                    wholeCompressedPayload=True,rawByteEquality=True))
                break
    # Complete complement is literal, including all headers/signatures/descriptors/tails.
    intervals = []
    cursor = 0
    for proof in proofs:
        require(proof['targetOffset'] >= cursor, 'target compressed ranges overlap')
        if proof['targetOffset'] > cursor:
            intervals.append(dict(kind='literal',outputOffset=cursor,bytes=proof['targetOffset']-cursor))
        intervals.append(dict(kind='keeper',outputOffset=proof['targetOffset'],bytes=proof['bytes']))
        cursor = proof['targetOffset']+proof['bytes']
    if cursor < target['bytes']:
        intervals.append(dict(kind='literal',outputOffset=cursor,bytes=target['bytes']-cursor))
    cursor = 0
    for interval in intervals:
        require(interval['outputOffset'] == cursor and interval['bytes'] > 0, 'coverage gap/overlap')
        cursor += interval['bytes']
    require(cursor == target['bytes'], 'incomplete target coverage')
    generation(target_fd,target); generation(keeper_fd,keeper)
    return dict(status='READ_ONLY_COMPRESSED_RANGE_MEASUREMENT_NOT_ARCHIVE_NOT_RETIREMENT',
        target=target,keeper=keeper,matchingRanges=proofs,coverage=intervals,
        referencedLogicalBytes=sum(p['bytes'] for p in proofs),
        originalLiteralLogicalBytes=sum(p['bytes'] for p in intervals if p['kind']=='literal'),
        literalPoolAllocatedBytes=None,netAllocatedGain=None,archiveCreated=False,
        candidateEligibleForRetirement=False,knownWholeShaReusedNotRehashed=True)
