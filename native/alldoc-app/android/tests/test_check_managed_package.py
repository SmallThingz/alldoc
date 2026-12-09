"""Controls for the managed APK verifier, using in-memory ZIP members."""
import hashlib
import io
import unittest
import warnings
from zipfile import ZipFile

from check_managed_package import check_dex_entries, native_payload


def archive(entries):
    data = io.BytesIO()
    with ZipFile(data, 'w') as output, warnings.catch_warnings():
        warnings.filterwarnings('ignore', message='Duplicate name:')
        for path, content in entries:
            output.writestr(path, content)
    return ZipFile(data)


class ManagedPackageTests(unittest.TestCase):
    def test_native_payload(self):
        names = ['liballdoc_app.so', 'liballrun.so', 'liballrender.so']
        entries = [('lib/arm64-v8a/' + name, name.encode()) for name in names]
        ids = {name: {'bytes': len(blob), 'sha256': hashlib.sha256(blob).hexdigest()}
               for name, (_, blob) in zip(names, entries)}
        app = dict(schema=1, abi='arm64-v8a', features=['managed-document-editor'], binary=ids[names[0]])
        renderer = dict(schema_version=4, producer='normal', abi='arm64-v8a', diagnostic_enabled=False,
                        requested_features=[], binaries={name: ids[name] for name in names[1:]})
        revision = 'a' * 40
        app['inputs'] = {'app': revision}
        with archive(entries) as package:
            native_payload(package, app, renderer, app_revision=revision)
            for recorded in ('b' * 40, revision[:8], None):
                with self.subTest(recorded=recorded), self.assertRaisesRegex(ValueError, 'app revision'):
                    native_payload(package, dict(app, inputs={'app': recorded}), renderer, app_revision=revision)
            for missing in ({}, None, []):
                with self.subTest(inputs=missing), self.assertRaisesRegex(ValueError, 'app revision'):
                    native_payload(package, dict(app, inputs=missing), renderer, app_revision=revision)
            with self.assertRaisesRegex(ValueError, 'full lowercase Git'):
                native_payload(package, app, renderer, app_revision=revision[:8])

            native_payload(package, app, renderer)
            with self.assertRaisesRegex(ValueError, 'managed arm64'):
                native_payload(package, dict(app, features=[]), renderer)
            with self.assertRaisesRegex(ValueError, 'normal arm64'):
                native_payload(package, app, dict(renderer, diagnostic_enabled=True))
        path, content = entries[-1]
        for members, reason in [(entries[:-1], 'entries'), (entries + [entries[0]], 'entries'),
                                (entries + [('lib/x86/liballrun.so', content)], 'entries'),
                                (entries[:-1] + [(path, content[:-1])], 'size'),
                                (entries[:-1] + [(path, content[::-1])], 'packaged bytes')]:
            with self.subTest(reason=reason), archive(members) as package, self.assertRaisesRegex(ValueError, reason):
                native_payload(package, app, renderer)

    def test_dex_sequence(self):
        for names, valid in [(['classes.dex', 'assets/lesson.dex'], True),
                             (['classes2.dex', 'classes.dex'], True), ([], False),
                             (['classes.dex', 'classes3.dex'], False), (['classes.dex', 'classes.dex'], False)]:
            with self.subTest(names=names), archive((name, b'') for name in names) as package:
                if valid:
                    check_dex_entries(package)
                else:
                    with self.assertRaisesRegex(ValueError, 'DEX sequence'):
                        check_dex_entries(package)
