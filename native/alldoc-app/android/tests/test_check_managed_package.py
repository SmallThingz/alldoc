"""Controls for the managed APK verifier, using in-memory ZIP members."""
import hashlib
import io
import json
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
            sources = {'native/render/patches/wordcraft.patch': '1' * 64, 'native/runner/allrun.c': '2' * 64}
            pin = hashlib.sha256(json.dumps(sources, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
            selected = dict(renderer, sources_sha256=dict(reversed(sources.items())))
            native_payload(package, app, selected, app_revision=revision, renderer_sources_sha256=pin)
            for source_map in (None, {}, [], {**sources, 'native/render/patches/wordcraft.patch': '3' * 64},
                               {**sources, 'unexpected': '4' * 64}, {'native/runner/allrun.c': '2' * 64}):
                with self.subTest(source_map=source_map), self.assertRaisesRegex(ValueError, 'renderer sources'):
                    native_payload(package, app, dict(renderer, sources_sha256=source_map), renderer_sources_sha256=pin)
            with self.assertRaisesRegex(ValueError, 'SHA-256'):
                native_payload(package, app, selected, renderer_sources_sha256=pin[:12])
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

    def test_rendered_page_profile_requires_both_receipt_and_packaged_marker(self):
        from check_managed_package import ABI, PAGE_MARKER, WORKERS
        def identity(data):
            return dict(bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
        workers = {name: name.encode() for name in WORKERS}
        renderer = dict(abi=ABI, schema_version=4, producer='normal', diagnostic_enabled=False,
                        requested_features=[], binaries={k: identity(v) for k, v in workers.items()})
        metadata = ['managed-document-editor', 'external-document-picker', 'external-pdf-reader']
        raster = metadata + ['external-pdf-page']
        for features, marker, reason in [(metadata, b'', 'native link'), (metadata, PAGE_MARKER, 'native link'),
                                         (raster, PAGE_MARKER[:-1], 'capability marker'), (raster, PAGE_MARKER, None)]:
            binary = bytes(65530) + marker  # marker crosses the verifier's block boundary
            link = dict(schema=1, abi=ABI, features=features, binary=identity(binary))
            with self.subTest(features=features, marker=marker), archive(
                    [('lib/' + ABI + '/' + k, v) for k, v in dict(workers, **{'liballdoc_app.so': binary}).items()]) as z:
                native_payload(z, link, renderer)  # older receipts remain inspectable
                if reason:
                    with self.assertRaisesRegex(ValueError, reason):
                        native_payload(z, link, renderer, require_pdf_page=True)
                else:
                    native_payload(z, link, renderer, require_pdf_page=True)

    def test_zoom_fixture_needs_the_native_region_profile_not_only_fit(self):
        from check_managed_package import ABI, PAGE_MARKER, WORKERS, ZOOM_MARKER
        def identity(data):
            return dict(bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
        workers = {name: name.encode() for name in WORKERS}
        renderer = dict(abi=ABI, schema_version=4, producer='normal', diagnostic_enabled=False,
                        requested_features=[], binaries={k: identity(v) for k, v in workers.items()})
        fit = ['managed-document-editor', 'external-document-picker', 'external-pdf-reader', 'external-pdf-page']
        zoom = fit + ['external-pdf-zoom']
        def verify(features, page, region, require):
            app = page.ljust(65529, b'x') + region  # split the zoom marker over the boundary
            link = dict(schema=1, abi=ABI, features=features, binary=identity(app))
            libs = {**workers, 'liballdoc_app.so': app}
            with archive((f'lib/{ABI}/{k}', v) for k, v in libs.items()) as package:
                native_payload(package, link, renderer, require_pdf_zoom=require)
        verify(zoom, PAGE_MARKER, ZOOM_MARKER, True)
        verify(fit, PAGE_MARKER, b'', False)
        for features, page, region, require, reason in [
                (fit, PAGE_MARKER, b'', True, 'native link'),
                (fit, PAGE_MARKER, ZOOM_MARKER, False, 'zoom marker'),
                (zoom, PAGE_MARKER, b'', False, 'zoom marker'),
                (zoom, PAGE_MARKER, ZOOM_MARKER[:-1], True, 'zoom marker'),
                (zoom, b'', ZOOM_MARKER, True, 'page capability'),
                (zoom[:-2] + ['external-pdf-zoom'], PAGE_MARKER, ZOOM_MARKER, True, 'page rendering')]:
            with self.subTest(features=features, reason=reason), self.assertRaisesRegex(ValueError, reason):
                verify(features, page, region, require)

    def test_owned_input_needs_the_fourth_verified_worker_and_paired_native_marker(self):
        from check_managed_package import ABI, OWNED_MARKER, PAGE_MARKER
        def ident(data):
            return dict(bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
        workers = {'liballrun.so': b'run', 'liballrender.so': b'render'}
        renderer = dict(abi=ABI, schema_version=4, producer='normal', diagnostic_enabled=False,
                        requested_features=[], binaries={k: ident(v) for k, v in workers.items()})
        features = ['managed-document-editor', 'external-document-picker', 'external-pdf-reader', 'external-pdf-page']
        pdf = b'normal PDF worker'
        def verify(owned=True, worker=pdf, selected=pdf, marker=OWNED_MARKER, page=PAGE_MARKER):
            binary = page + bytes(65532-len(page)) + marker
            link = dict(schema=1, abi=ABI, features=features + (['external-pdf-owned-input'] if owned else []),
                        binary=ident(binary))
            files = dict(workers, **{'liballdoc_app.so': binary})
            if worker is not None:
                files['liballpdf.so'] = worker
            with archive(('lib/' + ABI + '/' + k, v) for k, v in files.items()) as z:
                native_payload(z, link, renderer, pdf_binary=ident(selected) if selected is not None else None)
        verify()
        for opts, reason in [({'marker': b''}, 'owned PDF marker'), ({'page': b''}, 'page capability'),
                             ({'selected': None}, 'verified normal worker'), ({'worker': None}, 'entries'),
                             ({'worker': pdf[::-1]}, 'packaged bytes'), ({'owned': False}, 'verified normal worker'),
                             ({'owned': False, 'selected': None, 'worker': None}, 'owned PDF marker')]:
            with self.subTest(opts=opts), self.assertRaisesRegex(ValueError, reason):
                verify(**opts)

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
