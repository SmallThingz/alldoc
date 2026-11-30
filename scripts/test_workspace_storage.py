import fcntl
import importlib.util
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

spec = importlib.util.spec_from_file_location('workspace_storage', Path(__file__).with_name('workspace-storage.py'))
store = importlib.util.module_from_spec(spec)
spec.loader.exec_module(store)

class StorageGuardTest(unittest.TestCase):
    def setUp(self):
        parent = Path(__file__).resolve().parent.parent / 'build'
        parent.mkdir(exist_ok=True)
        self.tmp = tempfile.TemporaryDirectory(dir=parent)
        self.root = Path(self.tmp.name)
        self.runs = self.root / '.tmp/runs'
        self.runs.mkdir(parents=True)
    def tearDown(self):
        self.tmp.cleanup()
    def run_dir(self, name, order, size=1):
        run = self.runs / name
        run.mkdir()
        (run / '.lock').touch()
        (run / '.closed').touch()
        os.utime(run / '.closed', ns=(order, order))
        (run / 'result.log').write_bytes(b'x' * size)
        return run
    def test_reporting_retains_all_closed_and_active_runs(self):
        old = self.run_dir('old', 1)
        self.run_dir('middle', 2)
        self.run_dir('new', 3)
        with (old / '.lock').open('r+') as lease:
            fcntl.flock(lease, fcntl.LOCK_EX)
            store.guard(self.root)
            self.assertTrue(old.exists())
        store.guard(self.root)
        self.assertTrue(old.exists())
        self.assertTrue((self.runs / 'middle').exists())
        self.assertTrue((self.runs / 'new').exists())
    def test_refuses_symlink_and_unknown_content(self):
        run = self.run_dir('old', 1)
        self.run_dir('middle', 2)
        self.run_dir('new', 3)
        (run / 'source.kt').write_text('preserve')
        with self.assertRaises(RuntimeError): store.guard(self.root)
        self.assertTrue((run / 'source.kt').exists())
        (run / 'source.kt').unlink()
        (run / 'link').symlink_to(self.root)
        with self.assertRaises(RuntimeError): store.guard(self.root)
    def test_large_total_is_reported_without_budget_admission(self):
        path = self.root / '.tmp/large.bin'
        # Sparse metadata crosses the removed quota without allocating its payload.
        size = 2 * 1024**3 + 7
        with path.open('wb') as stream:
            stream.truncate(size)
        output = io.StringIO()
        with mock.patch('sys.stdout', output):
            store.guard(self.root)
        self.assertIn(f'.tmp {size} bytes', output.getvalue())
        self.assertEqual(size, path.stat().st_size)

    def test_forbidden_recovery_path_still_refuses_without_deletion(self):
        retained = self.root / '.tmp/unknown.bin'
        retained.write_bytes(b'preserve')
        (self.root / 'docs/recovery').mkdir(parents=True)
        with self.assertRaises(RuntimeError): store.guard(self.root)
        self.assertEqual(b'preserve', retained.read_bytes())
    def test_parallel_reports_preserve_every_run(self):
        for index in range(5): self.run_dir(str(index), index + 1)
        command = [sys.executable, str(Path(store.__file__)), '--root', str(self.root)]
        children = [subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE) for _ in range(3)]
        for child in children:
            _, error = child.communicate()
            self.assertEqual(0, child.returncode, error.decode())
        self.assertEqual({str(index) for index in range(5)}, {p.name for p in self.runs.iterdir()})
    def test_command_holds_run_lease(self):
        code = "import fcntl,os,pathlib; p=pathlib.Path(os.environ['WORKSPACE_RUN_DIR'])/'.lock'; f=p.open('r+'); " \
            "\ntry: fcntl.flock(f,fcntl.LOCK_EX|fcntl.LOCK_NB)\nexcept BlockingIOError: exit(0)\nexit(1)"
        result = subprocess.run([sys.executable, str(Path(store.__file__)), '--root', str(self.root),
                                 '--run', 'owned', '--', sys.executable, '-c', code], capture_output=True)
        self.assertEqual(0, result.returncode, result.stderr.decode())
        self.assertTrue((self.runs / 'owned/.closed').is_file())
    def test_gradle_home_options_and_environment(self):
        bad = str(self.root / '.tmp/gradle')
        good = str(self.root / 'build-cache/gradle')
        with mock.patch.dict(os.environ, {'GRADLE_USER_HOME': bad}):
            with self.assertRaises(RuntimeError): store.check_gradle_home([])
            store.check_gradle_home(['--gradle-user-home', good])
        with mock.patch.dict(os.environ, {'GRADLE_USER_HOME': good}):
            for options in (['--gradle-user-home', bad], ['--gradle-user-home=' + bad],
                            ['-g', bad], ['-g=' + bad], ['-g' + bad]):
                with self.assertRaises(RuntimeError): store.check_gradle_home(options)
            (self.root / 'alias').symlink_to(self.root / '.tmp')
            with self.assertRaises(RuntimeError): store.check_gradle_home(['-g', str(self.root / 'alias/gradle')])

    def test_native_cache_reporting_does_not_prune_outputs(self):
        cache = self.root / 'build/native'
        cache.mkdir(parents=True)
        retained = cache / 'current-output.bin'
        retained.write_bytes(b'current')
        output = io.StringIO()
        with mock.patch('sys.stdout', output):
            store.guard(self.root, report_cache=True)
        self.assertIn('build/native cache 7 bytes (not pruned)', output.getvalue())
        self.assertEqual(b'current', retained.read_bytes())

    def test_returned_failure_status_closes_run_and_is_preserved(self):
        result = subprocess.run([sys.executable, str(Path(store.__file__)), '--root', str(self.root),
                                 '--run', 'returned-failure', '--', sys.executable, '-c', 'raise SystemExit(7)'], capture_output=True)
        self.assertEqual(7, result.returncode, result.stderr.decode())
        self.assertTrue((self.runs / 'returned-failure/.closed').is_file())

    def test_launch_failure_does_not_mark_run_closed(self):
        arguments = [str(store.__file__), '--root', str(self.root), '--run', 'launch-failure', '--', 'missing-command']
        with mock.patch.object(sys, 'argv', arguments), mock.patch.object(store.subprocess, 'run', side_effect=FileNotFoundError('fixture command missing')), mock.patch('sys.stderr', io.StringIO()):
            self.assertEqual(1, store.main())
        self.assertTrue((self.runs / 'launch-failure/.lock').is_file())
        self.assertFalse((self.runs / 'launch-failure/.closed').exists())

    def test_interrupted_observation_does_not_mark_run_closed(self):
        arguments = [str(store.__file__), '--root', str(self.root), '--run', 'interrupted-observation', '--', 'fixture-command']
        with mock.patch.object(sys, 'argv', arguments), mock.patch.object(store.subprocess, 'run', side_effect=KeyboardInterrupt()):
            with self.assertRaises(KeyboardInterrupt):
                store.main()
        self.assertTrue((self.runs / 'interrupted-observation/.lock').is_file())
        self.assertFalse((self.runs / 'interrupted-observation/.closed').exists())

    def test_cli_system_properties_and_g_precedence(self):
        bad = str(self.root / '.tmp/gradle cache')
        good = str(self.root / 'cache/gradle')
        with mock.patch.dict(os.environ, {'GRADLE_USER_HOME': good}, clear=True):
            for option in (['-Dgradle.user.home=' + bad], ['-D', 'gradle.user.home=' + bad],
                           ['--system-prop', 'gradle.user.home=' + bad], ['--system-prop=gradle.user.home=' + bad]):
                with self.subTest(option=option):
                    with self.assertRaises(RuntimeError): store.check_gradle_home(option)
                    store.check_gradle_home(['-g', good] + option)
                    store.check_gradle_home(option + ['-g', good])
            store.check_gradle_home(['-Dgradle.user.home=' + bad, '-Dgradle.user.home=' + good])
            with self.assertRaises(RuntimeError):
                store.check_gradle_home(['-Dgradle.user.home=' + good, '-Dgradle.user.home=' + bad])

    def test_quoted_jvm_options_effective_order_and_shadowing(self):
        bad = str(self.root / '.tmp/gradle cache')
        good = str(self.root / 'safe cache/gradle')
        names = ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', 'JAVA_OPTS', 'GRADLE_OPTS', '_JAVA_OPTIONS')
        for name in names:
            with self.subTest(name=name), mock.patch.dict(os.environ,
                    {'GRADLE_USER_HOME': good, name: '-Dgradle.user.home="' + bad + '"'}, clear=True):
                with self.assertRaises(RuntimeError): store.check_gradle_home([])
                store.check_gradle_home(['-Dgradle.user.home=' + good])
                store.check_gradle_home(['-g', good])
        for lower, higher in zip(names, names[1:]):
            with self.subTest(lower=lower, higher=higher), mock.patch.dict(os.environ,
                    {lower: '-Dgradle.user.home="' + bad + '"', higher: '-Dgradle.user.home="' + good + '"'}, clear=True):
                store.check_gradle_home([])

    def test_default_home_and_options_after_separator(self):
        bad = str(self.root / '.tmp/account')
        good = str(self.root / 'cache/gradle')
        with mock.patch.dict(os.environ, {'JAVA_OPTS': '-Duser.home="' + bad + '"'}, clear=True):
            with self.assertRaises(RuntimeError): store.check_gradle_home([])
            with mock.patch.dict(os.environ, {'GRADLE_USER_HOME': good}):
                store.check_gradle_home([])
                store.check_gradle_home(['--', '--', '-Dgradle.user.home=' + bad])

    def test_interrupted_unclosed_run_is_never_guessed_dead(self):
        interrupted = self.runs / 'interrupted'
        interrupted.mkdir()
        (interrupted / '.lock').touch()
        (interrupted / 'partial.log').write_text('partial')
        for index in range(3): self.run_dir('closed' + str(index), index + 1)
        store.guard(self.root)
        self.assertTrue(interrupted.exists())

    def test_retained_backups_and_device_evidence_are_never_pruned(self):
        old = self.run_dir('old', 1)
        self.run_dir('middle', 2)
        self.run_dir('new', 3)
        for name in ('exit-code', 'evidence.tar', 'sample.pdf.png', 'sample.docx.text'):
            (old / name).write_bytes(b'owned evidence')
        store.guard(self.root)
        for name in ('exit-code', 'evidence.tar', 'sample.pdf.png', 'sample.docx.text'):
            self.assertEqual(b'owned evidence', (old / name).read_bytes())
        self.assertTrue((self.runs / 'middle').exists())
        self.assertTrue((self.runs / 'new').exists())

    def test_unrecognized_archive_is_still_preserved_and_rejected(self):
        old = self.run_dir('old', 1)
        self.run_dir('middle', 2)
        self.run_dir('new', 3)
        (old / 'source-snapshot.tar').write_bytes(b'unknown archive')
        with self.assertRaisesRegex(RuntimeError, 'unknown content'): store.guard(self.root)
        self.assertTrue((old / 'source-snapshot.tar').exists())

if __name__ == '__main__': unittest.main()
