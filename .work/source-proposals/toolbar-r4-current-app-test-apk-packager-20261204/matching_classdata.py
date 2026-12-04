"""Thin maintained current-cohort class qualification adapter; no CLI, emission or oldAPP raw reader."""
import hashlib
import json
import os
from pathlib import Path
import zipfile

def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def pin(path):
    path = Path(path)
    require(path.is_file() and path.resolve(strict=True) == path, 'Physical regular input required')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        after = os.fstat(stream.fileno())
    named = path.stat()
    require(all(getattr(before, k) == getattr(after, k) == getattr(named, k) for k in
        ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')), 'Input changed while read')
    return dict(path=str(path), bytes=before.st_size, sha256=digest)


def verify(row):
    require(isinstance(row, dict) and set(row) >= {'path', 'bytes', 'sha256'}, 'Future input is UNBOUND')
    actual = pin(row['path'])
    require(actual == {k: row[k] for k in ('path', 'bytes', 'sha256')}, 'Exact file pin differs')
    return actual


def read_row(row):
    require(isinstance(row,dict) and set(row) >= {'path','bytes','sha256'}, 'Exact source/receipt pin is UNBOUND')
    path = Path(row['path'])
    require(path.is_file() and path.resolve(strict=True) == path, 'Physical source/receipt required')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read(8388609)
        after = os.fstat(stream.fileno())
    named = path.stat()
    require(len(raw) <= 8388608 and len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256']
            and all(getattr(before,key)==getattr(after,key)==getattr(named,key) for key in
                ('st_dev','st_ino','st_size','st_mtime_ns','st_ctime_ns')), 'Pinned byte buffer changed or exceeds8MiB')
    return raw


def receipt(row):
    return json.loads(read_row(row))


def shape(row):
    return {key: row[key] for key in ('path', 'bytes', 'sha256')}


def artifact_pin(path):
    require(path.is_file() and path.resolve(strict=True) == path, f'Expected physical artifact: {path}')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        digest = hashlib.file_digest(stream, 'sha256').hexdigest()
    after = path.stat()
    keys = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    require(all(getattr(before, key) == getattr(after, key) for key in keys), f'Artifact changed: {path}')
    return dict(path=str(path), bytes=before.st_size, sha256=digest)


def normalized_root(row, required_entries=()):
    if row['kind'] == 'jar':
        path = Path(row['path'])
        require(artifact_pin(path) == shape(row), 'JAR artifact pin differs')
        files = []
        with zipfile.ZipFile(path) as archive:
            entries = archive.infolist()
            names = [entry.filename for entry in entries]
            require(len(names) == len(set(names)), 'Duplicate JAR entry')
            for entry in entries:
                name = entry.filename
                relative = name[:-1] if entry.is_dir() else name
                require(name == entry.orig_filename and relative and Path(relative).parts and '\\' not in relative and ':' not in relative and
                        not Path(relative).is_absolute() and '..' not in Path(relative).parts and
                        Path(relative).as_posix() == relative, 'Unsafe or noncanonical JAR entry')
                if entry.is_dir():
                    continue
                data = archive.read(entry)
                files.append(dict(name=name, bytes=len(data), sha256=hashlib.sha256(data).hexdigest()))
        require(files, 'Empty JAR inventory')
        require(artifact_pin(path) == shape(row), 'JAR artifact changed during inventory')
        result = dict(path=row['path'], kind='jar', artifact=shape(row), files=sorted(files, key=lambda child: child['name']))
    else:
        require(row['kind'] == 'directory', 'Unsupported actual output root')
        directory = Path(row['path'])
        require(directory.is_dir() and directory.resolve(strict=True) == directory, 'Physical output directory required')
        files = []
        for child in row['files']:
            relative = child.get('relativePath', child.get('name'))
            require(relative and not Path(relative).is_absolute() and '..' not in Path(relative).parts, 'Invalid output relative path')
            actual_child = artifact_pin(directory / relative)
            require(all(actual_child[key] == child[key] for key in ('bytes', 'sha256')), 'Output file differs')
            files.append(dict(name=relative, bytes=child['bytes'], sha256=child['sha256']))
        require(sorted(p.relative_to(directory).as_posix() for p in directory.rglob('*') if p.is_file()) == sorted(row['name'] for row in files), 'Output directory inventory differs')
        result = dict(path=str(directory), kind='directory', artifact=None, files=files)
    for expected in required_entries:
        require([child for child in result['files'] if child['name'] == expected['name']] == [expected],
                'Required class/module inventory row differs: ' + expected['name'])
    return result


def qualified_view(binding, qualification):
    # All source/current-file rules come from the accepted shared typed view. No old69
    # partial APP helper or raw subtree is an input to this CURRENT_CLOSED command.
    def load_recipe(name):
        row = qualification['recipes'][name]
        namespace = dict(__name__='current_packaging_definition_'+name,__file__=row['path'])
        exec(compile(read_row(row),row['path'],'exec'),namespace)
        return namespace
    profile = receipt(qualification['cohortProfile'])
    require(profile['appOriginMode']=='CURRENT_CLOSED_MATCHING_COMMAND' and receipt(profile['classData'])==binding,
            'Actual CURRENT closed CLASSDATA contents/profile association differs')
    cohort = load_recipe('cohortProfile')['source_view'](qualification['cohortProfile'],read_row,require,need_compile=True)
    view = load_recipe('matching')['qualify'](binding,receipt,read_row,verify,load_recipe,require,cohort,normalized_root)
    require(view['qualifiedSourceRoles']['currentBytesValidated'] is True and view['originalAppCommandPassed'] is True
            and view['matchingClassCommandPassed'] is True, 'Full shared current byte qualification required')
    # Produce deterministic guard summaries from the exact maps already rehashed by shared.qualify.
    # This does not perform a second payload scan or claim an APK/compiler invocation.
    def summary(path, files):
        return dict(path=path,files=len(files),canonicalSha256=hashlib.sha256(
            json.dumps(files,sort_keys=True,separators=(',',':')).encode()).hexdigest())
    app = view['app']; outputs = view['outputs']
    test_inventory = receipt(view['result']['testClassInventory'])
    return dict(view,
        currentAppClassTrees=[summary(app['appDestination'],app['appFiles']),summary(app['appJavaDestination'],app['appJavaFiles'])],
        currentUiClassTrees=[summary(outputs['uiDestination'],outputs['uiFiles'])],
        currentTestClassTrees=[summary(output['path'],{row['relativePath']:{key:row[key]for key in ('bytes','sha256')}
            for row in output['files']})for output in test_inventory['outputs']],
        finalMatchingClassCommandPassed=True,apkQualified=False,sdkQualified=False,runtimeVerified=False)
