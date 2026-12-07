"""Shared-library producer/stager structure parity; no binary is executed."""
import struct
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from verify_elf import verify_elf


def shared_elf(machine=183):
    data = bytearray(512)
    data[:7] = b'\x7fELF\x02\x01\x01'
    struct.pack_into('<HHIQQQIHHHHHH', data, 16, 3, machine, 1, 0, 64, 0, 0, 64, 56, 3, 0, 0, 0)
    struct.pack_into('<IIQQQQQQ', data, 64, 1, 5, 0, 0, 0, 512, 512, 16384)
    struct.pack_into('<IIQQQQQQ', data, 120, 2, 6, 384, 384, 0, 32, 32, 8)
    struct.pack_into('<IIQQQQQQ', data, 176, 0x6474e551, 6, 0, 0, 0, 0, 0, 16)
    return data


def shared_refusals():
    cases = {}
    def changed(name, fmt, offset, *values):
        data = shared_elf(); struct.pack_into(fmt, data, offset, *values); cases[name] = data
    for name, fmt, offset, value in [
        ('identity-version', 'B', 6, 0), ('header-version', '<I', 20, 0), ('entry-point', '<Q', 24, 1),
        ('header-size', '<H', 52, 0), ('header-overlap', '<Q', 32, 0), ('empty-headers', '<H', 56, 0),
        ('extended-headers', '<H', 56, 65535), ('wrong-machine', '<H', 18, 62),
        ('wrong-type', '<H', 16, 2), ('header-size-wrong', '<H', 54, 55),
        ('writable-executable', '<I', 68, 7), ('small-alignment', '<Q', 112, 4096),
        ('odd-alignment', '<Q', 112, 16385), ('short-memory', '<Q', 104, 511),
        ('signed-alignment-overflow', '<Q', 112, 1 << 63),
        ('range-overflow', '<Q', 104, 1 << 63), ('empty-load', '<Q', 96, 0),
        ('missing-dynamic', '<I', 120, 0), ('duplicate-dynamic', '<I', 176, 2),
        ('unmapped-dynamic', '<Q', 136, 385), ('short-dynamic', '<Q', 152, 15),
        ('dynamic-short-memory', '<Q', 160, 31), ('dynamic-negative-address', '<Q', 136, 1 << 63),
        ('dynamic-signed-memory-overflow', '<Q', 160, 1 << 63),
        ('dynamic-outside-file', '<Q', 128, 512), ('interpreter', '<I', 176, 3),
        ('executable-stack', '<I', 180, 7),
    ]: changed(name, fmt, offset, value)
    changed('PIE', '<QQ', 384, 0x6ffffffb, 0x08000000)
    data = shared_elf(); struct.pack_into('<QQQQ', data, 384, 1, 1, 1, 1); cases['unterminated-dynamic'] = data
    cases['truncated-header'] = shared_elf()[:63]
    cases['truncated-file-range'] = shared_elf()[:511]
    return cases


class SharedElfControls(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(); self.addCleanup(temporary.cleanup)
        self.path = Path(temporary.name) / 'synthetic.so'

    def test_arm_and_existing_x86_shared_inputs(self):
        for abi, machine in [('arm64-v8a', 183), ('x86_64', 62)]:
            self.path.write_bytes(shared_elf(machine))
            verify_elf(self.path, abi, executable=False)

    def test_shared_structure_rejections_before_receipt(self):
        cases = shared_refusals()
        self.assertEqual(len(cases), 31)
        for name, data in cases.items():
            with self.subTest(name=name):
                self.path.write_bytes(data)
                with self.assertRaises(RuntimeError):
                    verify_elf(self.path, 'arm64-v8a', executable=False)

    def test_metadata_read_does_not_allocate_the_binary(self):
        self.path.write_bytes(shared_elf())
        with self.path.open('r+b') as file:
            file.truncate(16 * 1024 * 1024)  # Sparse owned test input, not a copied artifact.
        original_open = Path.open
        read_sizes = []
        class Bounded:
            def __init__(self, source): self.source = source
            def __enter__(self): return self
            def __exit__(self, *args): self.source.close()
            def fileno(self): return self.source.fileno()
            def seek(self, where): return self.source.seek(where)
            def read(self, size=-1):
                assert 0 <= size <= 64, size
                read_sizes.append(size)
                return self.source.read(size)
        with patch.object(Path, 'open', lambda path, *a, **kw: Bounded(original_open(path, *a, **kw))), \
                patch.object(Path, 'read_bytes', side_effect=AssertionError('whole binary read')):
            verify_elf(self.path, 'arm64-v8a', executable=False)
        self.assertEqual(sum(read_sizes), 248)

    def test_library_does_not_become_a_worker_without_its_interpreter(self):
        self.path.write_bytes(shared_elf())
        with self.assertRaises(RuntimeError):
            verify_elf(self.path, 'arm64-v8a', executable=True)


if __name__ == '__main__':
    unittest.main()
