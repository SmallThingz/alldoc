"""Verify loose Git SHA-1 objects and non-delta Git pack/index pairs."""

from hashlib import sha1
from struct import unpack_from
from sys import maxsize
import zlib


class ProofError(ValueError):
    """The input is malformed or exceeds a verification limit."""


_OBJECT_TYPES = {1: "commit", 2: "tree", 3: "blob", 4: "tag"}
_LOOSE_TYPES = {name.encode("ascii"): name for name in _OBJECT_TYPES.values()}
_LOOSE_HEADER_LIMIT = max(map(len, _LOOSE_TYPES)) + 2 + len(str(maxsize))
_PACK_LIMIT = 5 * 1024 * 1024 // 4
_OID_SIZE = 20
_CHUNK_SIZE = 64 * 1024


def _check_payload_limit(payload_limit: int) -> None:
    if type(payload_limit) is not int or payload_limit < 0:
        raise ProofError("invalid payload limit")


def _inflate(
    data: memoryview, cursor: int, end: int, limit: int
) -> tuple[bytes, int]:
    decoder = zlib.decompressobj()
    output = bytearray()
    while True:
        stop = min(cursor + _CHUNK_SIZE, end)
        remaining = limit - len(output)
        try:
            block = decoder.decompress(
                data[cursor:stop], min(remaining + 1, _CHUNK_SIZE)
            )
        except zlib.error:
            raise ProofError("invalid zlib stream") from None
        if len(block) > remaining:
            raise ProofError("inflated data exceeds limit")
        output.extend(block)
        if decoder.eof:
            return bytes(output), stop - len(decoder.unused_data)

        # An empty slice also lets zlib drain any buffered output at the boundary.
        next_cursor = stop - len(decoder.unconsumed_tail)
        if next_cursor == cursor and not block:
            raise ProofError("incomplete zlib stream")
        cursor = next_cursor


def decode_loose(oid: str, compressed: bytes, payload_limit: int) -> tuple[str, bytes]:
    """Decode one canonical loose object and verify its lowercase hexadecimal ID."""
    _check_payload_limit(payload_limit)
    if not isinstance(oid, str) or len(oid) != 2 * _OID_SIZE or any(
        digit not in "0123456789abcdef" for digit in oid
    ):
        raise ProofError("invalid loose object ID")
    if not isinstance(compressed, bytes):
        raise ProofError("invalid loose object bytes")

    raw, end = _inflate(
        memoryview(compressed), 0, len(compressed), payload_limit + _LOOSE_HEADER_LIMIT
    )
    if end != len(compressed):
        raise ProofError("extra bytes after loose object")

    terminator = raw.find(b"\0", 0, _LOOSE_HEADER_LIMIT)
    if terminator < 0:
        raise ProofError("invalid loose object header")
    name, separator, size_field = raw[:terminator].partition(b" ")
    object_type = _LOOSE_TYPES.get(name)
    if not separator or object_type is None:
        raise ProofError("invalid loose object header")
    payload_size = len(raw) - terminator - 1
    if size_field != str(payload_size).encode("ascii"):
        raise ProofError("invalid loose object size")
    if payload_size > payload_limit:
        raise ProofError("loose payload exceeds limit")
    if sha1(raw, usedforsecurity=False).hexdigest() != oid:
        raise ProofError("loose object checksum mismatch")
    return object_type, raw[terminator + 1 :]


def _read_entry_header(
    pack: memoryview, cursor: int, end: int
) -> tuple[str, int, int]:
    if cursor >= end:
        raise ProofError("missing pack entry header")
    byte = pack[cursor]
    cursor += 1
    object_type = _OBJECT_TYPES.get((byte >> 4) & 7)
    if object_type is None:
        raise ProofError("unsupported pack entry type")

    size = byte & 15
    for shift in range(4, 64, 7):
        if not byte & 0x80:
            break
        if cursor >= end:
            raise ProofError("truncated pack entry size")
        byte = pack[cursor]
        cursor += 1
        size |= (byte & 0x7f) << shift
    if byte & 0x80 or size.bit_length() > 64:
        raise ProofError("pack entry size overflow")
    return object_type, size, cursor


def _verify_index_entries(index: bytes, locations: dict[bytes, tuple[int, int]]) -> None:
    count = len(locations)
    ids_start = 8 + 256 * 4
    crcs_start = ids_start + count * _OID_SIZE
    offsets_start = crcs_start + count * 4
    fanout = [0] * 256

    for row, oid in enumerate(sorted(locations)):
        id_start = ids_start + row * _OID_SIZE
        if index[id_start : id_start + _OID_SIZE] != oid:
            raise ProofError("index object ID mismatch")
        fanout[oid[0]] += 1

        expected_crc, expected_offset = locations[oid]
        (crc,) = unpack_from(">I", index, crcs_start + row * 4)
        if crc != expected_crc:
            raise ProofError("index entry CRC mismatch")
        (offset,) = unpack_from(">I", index, offsets_start + row * 4)
        if offset & 0x80000000 or offset != expected_offset:
            raise ProofError("index entry offset mismatch")

    cumulative = 0
    for prefix, bucket_count in enumerate(fanout):
        cumulative += bucket_count
        (indexed_count,) = unpack_from(">I", index, 8 + prefix * 4)
        if indexed_count != cumulative:
            raise ProofError("index fanout mismatch")


def verify_pair(
    pack: bytes, index: bytes, payload_limit: int
) -> tuple[str, dict[str, tuple[str, bytes]]]:
    """Verify a pack and its SHA-1 index, returning the checksum and full objects."""
    _check_payload_limit(payload_limit)
    if not isinstance(pack, bytes) or not isinstance(index, bytes):
        raise ProofError("invalid pack or index bytes")
    if not 12 + _OID_SIZE <= len(pack) <= _PACK_LIMIT:
        raise ProofError("invalid pack length")
    magic, version, count = unpack_from(">4sII", pack)
    if magic != b"PACK" or version not in (2, 3):
        raise ProofError("invalid pack header")
    if not 1 <= count <= 256:
        raise ProofError("invalid pack object count")
    if len(index) != 1072 + 28 * count:
        raise ProofError("invalid index length")
    if index[:8] != b"\xfftOc\x00\x00\x00\x02":
        raise ProofError("invalid index header")

    data = memoryview(pack)
    entries_end = len(pack) - _OID_SIZE
    pack_sum = pack[entries_end:]
    if sha1(data[:entries_end], usedforsecurity=False).digest() != pack_sum:
        raise ProofError("pack checksum mismatch")
    if index[-2 * _OID_SIZE : -_OID_SIZE] != pack_sum:
        raise ProofError("index pack checksum mismatch")
    if sha1(index[:-_OID_SIZE], usedforsecurity=False).digest() != index[-_OID_SIZE:]:
        raise ProofError("index checksum mismatch")

    objects: dict[str, tuple[str, bytes]] = {}
    locations: dict[bytes, tuple[int, int]] = {}
    cursor = 12
    remaining = payload_limit
    for _ in range(count):
        entry_start = cursor
        object_type, size, compressed_start = _read_entry_header(data, cursor, entries_end)
        if size > remaining:
            raise ProofError("pack payload exceeds limit")
        payload, cursor = _inflate(data, compressed_start, entries_end, size)
        if len(payload) != size:
            raise ProofError("pack entry size mismatch")
        remaining -= size

        header = f"{object_type} {size}\0".encode("ascii")
        digest = sha1(header, usedforsecurity=False)
        digest.update(payload)
        oid = digest.digest()
        if oid in locations:
            raise ProofError("duplicate pack object ID")
        locations[oid] = (zlib.crc32(data[entry_start:cursor]), entry_start)
        objects[oid.hex()] = (object_type, payload)

    if cursor != entries_end:
        raise ProofError("extra bytes after pack entries")
    _verify_index_entries(index, locations)
    return pack_sum.hex(), objects
