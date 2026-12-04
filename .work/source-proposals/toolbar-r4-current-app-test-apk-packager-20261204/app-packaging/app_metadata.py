"""Ordinary APP metadata only; parent owns matching class admission, graph and pair closure."""
import hashlib
import json
import os
from pathlib import Path

def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def pin(path):
    path = Path(path)
    require(path.is_file() and path.resolve(strict=True) == path, 'Expected physical file: ' + str(path))
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    after = path.stat()
    require((before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns) ==
            (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns), 'File changed while read')
    return dict(path=str(path), bytes=before.st_size, sha256=digest)


def read(row):
    path = Path(row['path'])
    require(path.is_file() and path.resolve(strict=True) == path, 'Expected physical JSON receipt')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read(4194305)
        after_fd = os.fstat(stream.fileno())
    after_name = path.stat()
    keys = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    require(all(getattr(before, key) == getattr(after_fd, key) == getattr(after_name, key) for key in keys),
            'JSON receipt changed while read')
    require(len(raw) <= 4194304 and len(raw) == row['bytes'] and
            hashlib.sha256(raw).hexdigest() == row['sha256'], 'Exact JSON byte buffer differs')
    return json.loads(raw)


def ordinary_role(metadata_pin, package, variant):
    metadata = read(metadata_pin)
    require(metadata['applicationId'] == package and metadata['variantName'] == variant and
            len(metadata['elements']) == 1 and metadata['elements'][0]['filters'] == [],
            'One ordinary unfiltered AGP role required')
    filename = metadata['elements'][0]['outputFile']
    require(filename and Path(filename).name == filename and filename.endswith('.apk'), 'Single adjacent APK basename required')
    return pin(Path(metadata_pin['path']).parent / filename)


def ordinary_app_role(metadata_pin, qualified_app_output):
    output = Path(qualified_app_output)
    require(output.is_absolute() and output.is_dir() and output.resolve(strict=True) == output,
            'Actual physical qualified matching APP output required')
    metadata_path = output / 'outputs/apk/debug/output-metadata.json'
    require(metadata_pin['path'] == str(metadata_path), 'Use ordinary APP metadata adjacent to actual outputFile')
    apk = ordinary_role(metadata_pin, 'app.smallthingz.alldoc', 'debug')
    require(Path(apk['path']).parent == metadata_path.parent, 'Ordinary APK adjacency differs')
    return dict(app=apk, appMetadata=metadata_pin, outputFile=Path(apk['path']).name)
