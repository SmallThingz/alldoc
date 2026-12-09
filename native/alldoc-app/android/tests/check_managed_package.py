"""Check one packaged managed Android app against its selected native build receipts."""
import argparse
import hashlib
import json
import re
import subprocess
import zipfile
from pathlib import Path

import check_compiled_editor
import check_compiled_theme
import check_receiver_dex

ABI = 'arm64-v8a'
WORKERS = ('liballrender.so', 'liballrun.so')


def native_payload(package, app_link, renderer, *, app_revision=None, renderer_sources_sha256=None):
    if not isinstance(app_link, dict) or not isinstance(renderer, dict):
        raise ValueError('expected JSON build receipts')
    if (app_link.get('abi') != ABI or app_link.get('schema') != 1
            or not isinstance(app_link.get('features'), list) or 'managed-document-editor' not in app_link['features']):
        raise ValueError('expected a managed arm64 app link')
    if (renderer.get('abi') != ABI or renderer.get('schema_version') not in (3, 4)
            or renderer.get('producer') != 'normal' or renderer.get('diagnostic_enabled') is not False
            or renderer.get('requested_features') != []):
        raise ValueError('expected the normal arm64 renderer receipt')
    if app_revision is not None:
        if not re.fullmatch('[0-9a-f]{40}', app_revision):
            raise ValueError('expected the full lowercase Git SHA for the selected app revision')
        inputs = app_link.get('inputs')
        if not isinstance(inputs, dict) or inputs.get('app') != app_revision:
            raise ValueError(f'native link receipt does not match selected app revision {app_revision}')
    if renderer_sources_sha256 is not None:
        if not re.fullmatch('[0-9a-f]{64}', renderer_sources_sha256):
            raise ValueError('expected a full lowercase SHA-256 for the selected renderer sources')
        sources = renderer.get('sources_sha256')
        if not isinstance(sources, dict) or not sources:
            raise ValueError('missing renderer sources in producer receipt')
        canonical = json.dumps(sources, sort_keys=True, separators=(',', ':')).encode()
        if hashlib.sha256(canonical).hexdigest() != renderer_sources_sha256:
            raise ValueError('renderer sources differ from the independently selected source map')
    identities = {'liballdoc_app.so': app_link['binary']}
    identities.update({name: renderer['binaries'][name] for name in WORKERS})
    expected = {f'lib/{ABI}/{name}': identity for name, identity in identities.items()}
    members = [item for item in package.infolist() if item.filename.startswith('lib/') and not item.is_dir()]
    if sorted(item.filename for item in members) != sorted(expected):
        raise ValueError('native library entries differ from the selected app and two workers')
    for item in members:
        identity = expected[item.filename]
        if (not isinstance(identity, dict) or type(identity.get('bytes')) is not int or item.file_size <= 0 or item.file_size != identity['bytes']
                or not re.fullmatch('[0-9a-f]{64}', identity.get('sha256', ''))):
            raise ValueError(f'invalid size or receipt for {item.filename}')
        with package.open(item) as stream:
            digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        if digest != identity['sha256']:
            raise ValueError(f'packaged bytes differ for {item.filename}')


def check_dex_entries(package):
    # The SDK walks classes.dex, classes2.dex, ... until the first missing entry.
    names = [name for name in package.namelist() if re.fullmatch(r'classes[0-9]*\.dex', name)]
    expected = ['classes.dex', *(f'classes{i}.dex' for i in range(2, len(names) + 1))]
    if sorted(names) != sorted(expected):
        raise ValueError('expected a contiguous DEX sequence with one entry per name')


def verify_resources(package, aapt2):
    check_compiled_theme.verify(package, aapt2, managed=True, managed_workers=True)
    check_compiled_editor.verify(package, aapt2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('--app-link', type=Path, required=True)
    parser.add_argument('--renderer-receipt', type=Path, required=True)
    parser.add_argument('--app-revision', help='full Git SHA selected for the native app (alldocAppRevision)')
    parser.add_argument('--renderer-sources-sha256', help='digest of the independently prepared renderer source map')
    parser.add_argument('--aapt2', default='aapt2')
    parser.add_argument('--dexdump', default='dexdump')
    args = parser.parse_args()
    try:
        before = args.apk.stat()
        with zipfile.ZipFile(args.apk) as package:
            check_dex_entries(package)
            native_payload(package, json.loads(args.app_link.read_bytes()),
                           json.loads(args.renderer_receipt.read_bytes()), app_revision=args.app_revision,
                           renderer_sources_sha256=args.renderer_sources_sha256)
        verify_resources(args.apk, args.aapt2)
        count = check_receiver_dex.verify([args.apk], args.dexdump, editor=True, reader_back=True)
        after = args.apk.stat()
        if ((before.st_dev, before.st_ino, before.st_size, before.st_ctime_ns)
                != (after.st_dev, after.st_ino, after.st_size, after.st_ctime_ns)):
            raise ValueError('APK changed during verification')
    except (KeyError, TypeError, ValueError, OSError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        parser.exit(1, f'managed package check failed: {error}\n')
    if args.app_revision is None:
        print('No independently selected app revision was checked.')
    else:
        print(f'Native link receipt matches selected app revision {args.app_revision}.')
    if args.renderer_sources_sha256 is None:
        print('Renderer payloads were compared to their receipt only; no renderer sources were selected.')
    else:
        print(f'Renderer receipt matches selected source map {args.renderer_sources_sha256}.')
    print(f'Matched three native payloads, the managed launcher and editor resources, and {count} JNI members.')


if __name__ == '__main__':
    main()
