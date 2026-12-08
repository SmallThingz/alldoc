"""Linux host check of the shared flags primitive; not an Android/provider test."""
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


@unittest.skipUnless(sys.platform.startswith('linux') and shutil.which('cc'), 'Linux C compiler required')
class DescriptorFlagsControls(unittest.TestCase):
    def test_real_borrowed_fd_error_command_and_interruption_contract(self):
        source = Path(__file__).resolve().parent / 'documents'
        with tempfile.TemporaryDirectory() as directory:
            binary = Path(directory) / 'descriptor-flags'
            subprocess.run(['cc', '-std=c11', '-D_GNU_SOURCE', '-Wall', '-Wextra', '-Werror',
                            str(source / 'descriptor_flags.c'), str(source / 'tests/descriptor_flags.c'),
                            '-Wl,--wrap=fcntl', '-o', str(binary)], check=True)
            subprocess.run([str(binary)], check=True)


if __name__ == '__main__':
    unittest.main()
