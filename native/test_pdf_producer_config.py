"""PDF-specific source/profile selection; no Cargo, source acquisition or build."""
import os
from pathlib import Path
import tempfile
import unittest

import pdf_build_receipt as receipt


class PdfProducerConfig(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.root = self.base/'repo'
        self.home = self.base/'cargo-home'
        self.root.mkdir(); self.home.mkdir()
        self.config = self.root/'.cargo/config.toml'
        self.config.parent.mkdir()
        self.previous = Path.cwd()
        os.chdir(self.root)
        self.addCleanup(os.chdir, self.previous)
        self.env = {'HOME': str(self.base), 'CARGO_HOME': str(self.home)}

    def test_direct_profile_environment_override_refuses(self):
        for key in ['CARGO_PROFILE_RELEASE_OPT_LEVEL', 'CARGO_PROFILE_RELEASE_LTO', 'CARGO_PROFILE_DEV_PANIC']:
            with self.subTest(key=key), self.assertRaisesRegex(RuntimeError, 'profile override'):
                receipt.producer_configuration(self.root, dict(self.env, **{key:'other'}))

    def test_path_patch_and_profile_config_refuse_in_both_config_locations(self):
        for path in (self.config, self.home/'config.toml'):
            for content in ['paths=["alternate"]', '[patch.crates-io.lopdf]\npath="alternate"',
                            '[profile.release]\nopt-level=0']:
                path.write_text(content)
                with self.subTest(path=path, content=content), self.assertRaisesRegex(RuntimeError, 'source/profile'):
                    receipt.producer_configuration(self.root, self.env)
                path.unlink()

    def test_config_cannot_force_an_unrecorded_profile_or_other_output(self):
        for name in ('CARGO_PROFILE_RELEASE_LTO', 'CARGO_TARGET_DIR'):
            self.config.write_text(f'[env]\n{name}={{value="other",force=true}}\n')
            with self.subTest(name=name), self.assertRaisesRegex(RuntimeError, 'environment config'):
                receipt.producer_configuration(self.root, self.env)

    def test_app_tool_policy_and_declared_non_tool_environment_are_preserved(self):
        self.config.write_text('[env]\nCRAFT_I18N_REQUIRED={value="1",force=true}\n')
        observed = receipt.producer_configuration(self.root, self.env)
        self.assertEqual(observed[str(self.config)], receipt.identity(self.config))
        # The shared tool-only helper remains unchanged. The original app caller
        # applies its own source/profile rejection after this lookup.
        self.config.write_text('[profile.release]\nopt-level=0\n')
        self.assertIn(str(self.config), receipt.configuration(self.root, self.env))


if __name__ == '__main__':
    unittest.main()
