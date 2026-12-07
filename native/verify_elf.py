"""Validate packaged Android ELF artifacts without executing them."""
import struct
import os


def verify_elf(path, abi, executable):
    # Match the app stager without retaining a second full library in memory.
    # Worker executables retain their separate interpreter-based contract.
    with path.open('rb') as source:
        _verify(source, path, abi, executable)


def _verify(source, path, abi, executable):
    length = os.fstat(source.fileno()).st_size

    def read(offset, count):
        if offset < 0 or count < 0 or offset > length - count:
            raise RuntimeError(f"{path}: truncated ELF range")
        source.seek(offset)
        data = source.read(count)
        if len(data) != count:
            raise RuntimeError(f"{path}: truncated ELF read")
        return data

    data = read(0, 64)
    machine = {"arm64-v8a": 183, "x86_64": 62}[abi]
    if data[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<HH", data, 16) != (3, machine):
        raise RuntimeError(f"{path}: expected Android 64-bit ELF for {abi}")
    offset = struct.unpack_from("<Q", data, 32)[0]
    size, count = struct.unpack_from("<HH", data, 54)
    if size != 56 or not count or offset + count * size > length:
        raise RuntimeError(f"{path}: invalid ELF program headers")
    if not executable and (data[6] != 1 or struct.unpack_from('<I', data, 20)[0] != 1
            or struct.unpack_from('<Q', data, 24)[0] != 0 or struct.unpack_from('<H', data, 52)[0] != 64
            or offset < 64 or count == 65535):
        raise RuntimeError(f"{path}: invalid shared ELF header")
    loads = 0
    mapped = []
    dynamic = None
    interpreter = None
    for index in range(count):
        kind, flags, file_offset, address, _, file_size, memory_size, alignment = struct.unpack("<IIQQQQQQ", read(offset + index * size, size))
        if file_offset + file_size > length:
            raise RuntimeError(f"{path}: segment extends beyond artifact")
        if kind == 1:
            loads += 1
            if alignment < 16384 or alignment & (alignment - 1) or address % alignment != file_offset % alignment or file_size > memory_size:
                raise RuntimeError(f"{path}: invalid or non-16-KiB ELF load alignment")
            if not executable:
                if address + memory_size > (1 << 63) - 1 or alignment > (1 << 63) - 1 or flags & 3 == 3:
                    raise RuntimeError(f"{path}: invalid or writable-executable shared load")
                if file_size:
                    mapped.append((file_offset, address, file_size))
        elif kind == 3:
            if not executable or file_size != len(b'/system/bin/linker64\0'):
                raise RuntimeError(f"{path}: unexpected Android ELF interpreter")
            interpreter = read(file_offset, file_size)
        elif kind == 2 and not executable:
            if dynamic is not None or file_size < 16 or file_size % 16 or address > (1 << 63) - 1 or not file_size <= memory_size <= (1 << 63) - 1:
                raise RuntimeError(f"{path}: invalid shared dynamic section")
            dynamic = (file_offset, address, file_size)
            for entry in range(file_offset, file_offset + file_size, 16):
                tag, value = struct.unpack('<QQ', read(entry, 16))
                if tag == 0:
                    break
                if tag == 0x6ffffffb and value & 0x08000000:
                    raise RuntimeError(f"{path}: PIE is not an app shared library")
            else:
                raise RuntimeError(f"{path}: unterminated shared dynamic section")
        elif kind == 0x6474e551 and flags & 1:
            raise RuntimeError(f"{path}: executable native stack")
    if not loads or (interpreter != b"/system/bin/linker64\0" if executable else interpreter is not None):
        raise RuntimeError(f"{path}: unexpected Android ELF executable/shared-library type")
    if not executable and (dynamic is None or not any(
            dynamic[0] >= start and dynamic[2] <= size and dynamic[0] - start <= size - dynamic[2]
            and dynamic[1] >= address and dynamic[1] - address == dynamic[0] - start
            for start, address, size in mapped)):
        raise RuntimeError(f"{path}: shared dynamic section is not mapped by a file-backed load")
    if os.fstat(source.fileno()).st_size != length:
        raise RuntimeError(f"{path}: ELF changed during validation")
