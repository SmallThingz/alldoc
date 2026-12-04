"""Unrun SOURCE: eight synthetic controls through the actual production builder.

No real APK/ZIP, process, native, lock, admission, archive_session or retirement.
The caller admits this new DATA attempt separately; all scratch files remain.
"""
import copy
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import unittest

HERE = Path(__file__).resolve().parent
SCRATCH = Path('/dev/shm/alldoc-control8a-build-c64cc5a/closed-two-app-range-builder-controls-20261204-01')


def load_source(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


builder = load_source('actual_two_app_builder', HERE / 'build_ranges.py')
codec = load_source('accepted_range_codec', HERE.parent / 'range_codec.py')


class BuilderControls(unittest.TestCase):
    def setUp(self):
        self.root = SCRATCH / self._testMethodName
        self.root.mkdir()
        self.fds = []
        self.base_bytes = b'base-header:WHOLE-COMPRESSED-PAYLOAD:base-tail'
        self.payload = b'WHOLE-COMPRESSED-PAYLOAD'
        self.base = self.make('base.bin', self.base_bytes)
        self.base_fd = self.open(self.base['path'])
        self.rows, self.target_fds, self.originals = [], {}, {}
        for pair, prefix in [('first', b'local-header-ONE:'), ('second', b'local-header-TWO:')]:
            body = prefix + self.payload + b':descriptor:signature-block:central-directory:EOCD'
            target = self.make(pair + '.bin', body)
            fd = self.open(target['path'])
            proof = dict(targetSha256=target['sha256'], keeperSha256=self.base['sha256'],
                         targetOffset=len(prefix), keeperOffset=self.base_bytes.index(self.payload),
                         bytes=len(self.payload), sha256=hashlib.sha256(self.payload).hexdigest(),
                         wholeCompressedPayload=True, rawByteEquality=True)
            row = dict(target=target, matchingRanges=[proof], coverage=[
                dict(kind='literal', outputOffset=0, bytes=len(prefix)),
                dict(kind='keeper', outputOffset=len(prefix), bytes=len(self.payload)),
                dict(kind='literal', outputOffset=len(prefix) + len(self.payload),
                     bytes=len(body) - len(prefix) - len(self.payload))])
            self.rows.append((pair, row))
            self.target_fds[pair] = fd
            self.originals[pair] = body

    def tearDown(self):
        for fd in reversed(self.fds):
            os.close(fd)

    def open(self, path):
        fd = builder.open_read(path)
        self.fds.append(fd)
        return fd

    def make(self, name, raw):
        p = self.root / name
        with p.open('xb') as out:
            out.write(raw)
            out.flush()
            os.fsync(out.fileno())
        fd = self.open(p)
        return builder.file_row(p, fd, hashlib.sha256(raw).hexdigest())

    def construct(self, rows=None):
        return builder.construct_archive(codec, self.base, self.rows if rows is None else rows,
                                         self.base_fd, self.target_fds, self.root / 'archive')

    def role_cells(self):
        pin, report = dict(path='role-ledger', bytes=1, sha256='a'), dict(path='DATA', bytes=2, sha256='b')
        role = dict(path=builder.TARGETS['59a'][0], sha256=builder.TARGETS['59a'][1],
                    current=False, rollback=False, unknownRole=False, activeConsumer=False,
                    historicalConsumersRequireWholeOldPathRestore=True,
                    supersedingRoleEvidence=dict(path='actual-existing-role-ledger', bytes=3, sha256='c'))
        ledger = dict(measurement=report, selectedPairs=['59a'], baseKeep=True, roles={'59a': role})
        verdict = dict(measurement=report, decision='ACCEPT_TWO_APP_RANGE_COPY_VERIFICATION',
                       scope='closed-two-app-range-custody', roleLedger=pin,
                       allowUnlink=False, selectedPairs=['59a'])
        return ledger, verdict, pin, report

    def test_full_two_target_reconstruction_preserves_every_literal_byte(self):
        result = self.construct()
        pool_fd = self.open(result['pool']['path'])
        self.assertEqual(result['shmFreedBytes'], 0)
        self.assertTrue(result['originalsKeep'])
        for entry, (_, row) in zip(result['recipes'], self.rows):
            recipe = json.loads(builder.read_pin(entry['recipe']))
            restored = b''.join(codec.restore_chunks(recipe, row['matchingRanges'], self.base_fd,
                                                     pool_fd, self.target_fds[entry['pair']]))
            self.assertEqual(restored, self.originals[entry['pair']])
        self.assertEqual(result['pool']['bytes'], sum(len(v) - len(self.payload) for v in self.originals.values()))

    def test_gap_overlap_and_extra_proof_refuse(self):
        # Each negative gets a distinct output directory and retains its partials.
        for index, change in enumerate(('gap', 'overlap', 'extra-proof')):
            with self.subTest(change=change):
                rows = copy.deepcopy(self.rows)
                if change == 'extra-proof':
                    rows[0][1]['matchingRanges'].append(copy.deepcopy(rows[0][1]['matchingRanges'][0]))
                else:
                    rows[0][1]['coverage'][1]['outputOffset'] += 1 if change == 'gap' else -1
                with self.assertRaises(ValueError):
                    builder.construct_archive(codec, self.base, rows, self.base_fd,
                                              self.target_fds, self.root / ('negative-' + str(index)))

    def test_foreign_or_false_raw_range_proof_refuses(self):
        for index, key in enumerate(('targetSha256', 'rawByteEquality')):
            with self.subTest(key=key):
                rows = copy.deepcopy(self.rows)
                rows[0][1]['matchingRanges'][0][key] = 'foreign' if key == 'targetSha256' else False
                with self.assertRaises(ValueError):
                    builder.construct_archive(codec, self.base, rows, self.base_fd,
                                              self.target_fds, self.root / ('negative-' + str(index)))

    def test_exclusive_destination_never_overwrites(self):
        output = self.root / 'archive'
        output.mkdir()
        sentinel = output / 'KEEP'
        sentinel.write_bytes(b'existing')
        with self.assertRaises(ValueError):
            self.construct()
        self.assertEqual(sentinel.read_bytes(), b'existing')

    def test_changed_original_generation_refuses(self):
        Path(self.rows[0][1]['target']['path']).write_bytes(b'mutated own synthetic input')
        with self.assertRaises(ValueError):
            self.construct()

    def test_changed_base_generation_refuses(self):
        Path(self.base['path']).write_bytes(b'mutated own synthetic base')
        with self.assertRaises(ValueError):
            self.construct()

    def test_corrupt_literal_keeper_refuses_before_restore(self):
        result = self.construct()
        path = Path(result['pool']['path'])
        path.chmod(0o600)
        with path.open('r+b') as out:
            out.write(b'X')
        recipe = json.loads(builder.read_pin(result['recipes'][0]['recipe']))
        with self.assertRaises(ValueError):
            list(codec.restore_chunks(recipe, self.rows[0][1]['matchingRanges'], self.base_fd,
                                      self.open(path), self.target_fds['first']))

    def test_current_rollback_unknown_active_or_unproved_role_stays_keep(self):
        ledger, verdict, pin, report = self.role_cells()
        builder.validate_roles(ledger, verdict, pin, report, ['59a'])
        for field in ('current', 'rollback', 'unknownRole', 'activeConsumer', 'supersedingRoleEvidence'):
            with self.subTest(field=field):
                changed = copy.deepcopy(ledger)
                changed['roles']['59a'][field] = None if field == 'supersedingRoleEvidence' else True
                with self.assertRaises(ValueError):
                    builder.validate_roles(changed, verdict, pin, report, ['59a'])
        verdict['roleLedger'] = dict(path='different-ledger', bytes=1, sha256='a')
        with self.assertRaises(ValueError):
            builder.validate_roles(ledger, verdict, pin, report, ['59a'])


if __name__ == '__main__':
    SCRATCH.mkdir(mode=0o700)
    unittest.main(verbosity=2)
