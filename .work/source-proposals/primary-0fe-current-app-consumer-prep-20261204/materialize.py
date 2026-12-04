#!/usr/bin/env python3
"""Materialize only the new primary APP stage; never bootstrap or modify UI sources."""
import argparse
from collections import Counter
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
from input_guard import HERE, ROOT, approved, common_args, emit, pin, read, require, resource_admission, snapshot, ui_receipt, required_witnesses, verify


def git(repo, *args):
    env = {k: v for k, v in os.environ.items() if not k.startswith('GIT_')}
    env.update(GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_GLOBAL=os.devnull, GIT_OPTIONAL_LOCKS='0',
               GIT_NO_LAZY_FETCH='1', GIT_NO_REPLACE_OBJECTS='1', GIT_ALLOW_PROTOCOL='file', GIT_TERMINAL_PROMPT='0')
    return subprocess.check_output(['git', '-c', 'core.hooksPath=/dev/null', '-c', 'core.autocrlf=false',
        '-C', str(repo), *map(str, args)], env=env)


def rows(raw):
    result = {}
    for entry in raw.split(b'\0'):
        if not entry:
            continue
        metadata, name = entry.split(b'\t', 1)
        mode, kind, blob, size = metadata.decode().split()
        name = os.fsdecode(name)
        require(not name.startswith('/') and '..' not in Path(name).parts and '.git' not in Path(name).parts, 'Unsafe tree path')
        if kind == 'blob':
            require(mode in ('100644', '100755'), 'Only regular tracked source files admitted')
            result[name] = dict(blob=blob, bytes=int(size), mode=mode)
    return result


def selected(name):
    return name in ('LICENSE', 'NOTICE', 'build.gradle', 'gradle.properties', 'gradlew', 'settings.gradle',
                    'third_party/androidsvg.json', 'third_party/patches/androidsvg-1.4-native-diagram.patch') or name.startswith(
        ('api/', 'app/', 'client-test/', 'oacp-sdk/', 'gradle/', 'scripts/', 'test-support/',
         'third_party/androidsvg/', 'third_party/native-ui/'))


def physical(path):
    info = path.stat()
    return dict(device=info.st_dev, inode=info.st_ino, mode=stat.S_IMODE(info.st_mode),
                bytes=info.st_size, mtimeNs=info.st_mtime_ns, links=info.st_nlink)


def new_copy(path, data, mode):
    path.parent.mkdir(parents=True, exist_ok=True)
    require(path.parent.resolve(strict=True) == path.parent and not os.path.lexists(path), 'Fresh physical destination required')
    with path.open('xb') as stream:
        stream.write(data)
        os.fchmod(stream.fileno(), mode)
        stream.flush()
        os.fsync(stream.fileno())



def svg_dependency(b, published, legacy):
    # The code-only project publishes the wrapper pin, not a dependency gitlink.
    dep = b['svgDependency']
    svg_rows = [r for r in legacy['files'] if r['method'] == 'private-svg-checkout']
    require(all(r['relativePath'].startswith('upstream/androidsvg/') for r in svg_rows), 'Unexpected retained SVG path')
    source_map = {r['relativePath'].removeprefix('upstream/androidsvg/'): {k: r['expected'][k] for k in ('bytes', 'sha256', 'mode')}
                  for r in svg_rows}
    require(len(source_map) == len(svg_rows) == dep['sourceFileCount'] == 215 and
            hashlib.sha256(json.dumps(source_map, sort_keys=True, separators=(',', ':')).encode()).hexdigest() == dep['sourceFileMapSha256'],
            'Retained full SVG source map differs')
    paths = {'third_party/androidsvg.json', 'third_party/patches/androidsvg-1.4-native-diagram.patch',
             'third_party/androidsvg/build.gradle', 'third_party/androidsvg/prepare-source.py',
             'third_party/androidsvg/src/main/AndroidManifest.xml'}
    require(set(dep['publishedInputs']) == paths, 'Exact SVG wrapper closure required')
    data = {}
    for name, expected in dep['publishedInputs'].items():
        actual = published.get(name)
        require(actual is not None and actual['blob'] == expected['gitBlob'] and
                all(actual[k] == expected[k] for k in ('bytes', 'mode')), 'Published SVG wrapper identity differs: '+name)
        data[name] = git(ROOT, 'cat-file', 'blob', actual['blob'])
        require(len(data[name]) == expected['bytes'] and hashlib.sha256(data[name]).hexdigest() == expected['sha256'],
                'Published SVG wrapper bytes differ: '+name)
    build = json.loads(data['third_party/androidsvg.json'])['sourceBuild']
    require(build['submodule'] == 'upstream/androidsvg' and build['commit'] == b['svgHead'] and
            build['module'] == ':androidsvg' and build['patch']['path'] == 'third_party/patches/androidsvg-1.4-native-diagram.patch' and
            build['patch']['sha256'] == dep['publishedInputs'][build['patch']['path']]['sha256'] and
            len(build['inputs']) == 17 and len({r['path'] for r in build['inputs']}) == 17 and
            len({r['destination'] for r in build['inputs']}) == 17, 'Published SVG manifest contract differs')
    require(all(r['path'] in source_map and all(r[k] == source_map[r['path']][k] for k in ('bytes', 'sha256'))
                for r in build['inputs']), 'SVG manifest inputs do not match retained dependency')
    require(git(b['svgDonor'], 'rev-parse', 'HEAD').decode().strip() == b['svgHead'] and
            git(b['svgDonor'], 'rev-parse', 'HEAD^{tree}').decode().strip() == dep['tree'], 'Retained local SVG dependency differs')
    return source_map


def stage(b, council, actual_ui, phase):
    target = Path(b['stage'])
    require(not os.path.lexists(target) and target.parent.resolve(strict=True) == target.parent, 'New absent stage required')
    for name in ('appOutput', 'uiOutput'):
        require(not os.path.lexists(b[name]) and Path(b[name]).parent.resolve(strict=True) == Path(b[name]).parent,
                'Fresh independent APP/UI output required')
    require(git(ROOT, 'rev-parse', b['projectCommit']+'^{tree}').decode().strip() == b['projectTree'], 'Published tree differs')
    raw = git(ROOT, 'ls-tree', '-rlz', '--full-tree', b['projectCommit'])
    require(b['svgDependency']['publishedGitlinkExpectedAbsent'] is True and
            git(ROOT, 'ls-tree', b['projectCommit'], '--', 'upstream/androidsvg') == b'',
            'Code-only published tree must have no SVG gitlink')
    published = {name: row for name, row in rows(raw).items() if selected(name)}
    for name, expected in dict(b['requiredProductionWitnesses'], **b['requiredTimingSourceWitnesses']).items():
        require(name in published, 'Required production witness absent from APP cut: '+name)
        data = git(ROOT, 'cat-file', 'blob', published[name]['blob'])
        require(len(data) == expected['bytes'] and hashlib.sha256(data).hexdigest() == expected['sha256'],
                'APP cut lacks adopted production bytes: '+name)
    history_name = b['historyReceiverContract']['path']
    require(history_name in published, 'History source absent from cut')
    history_data = git(ROOT, 'cat-file', 'blob', published[history_name]['blob'])
    history_expected = b['historyReceiverContract']['requiredAdoptedPost']
    require(len(history_data) == history_expected['bytes'] and hashlib.sha256(history_data).hexdigest() == history_expected['sha256'],
            'Published cut does not include actual two-receiver adoption')
    for name, expected in [('third_party/native-ui/source.json', b['uiManifest']),
                           ('third_party/native-ui/patches/alldoc-owned-code67.patch', b['ownedPatch'])]:
        require(name in published, 'UI source association absent from APP cut')
        data = git(ROOT, 'cat-file', 'blob', published[name]['blob'])
        require(len(data) == expected['bytes'] and hashlib.sha256(data).hexdigest() == expected['sha256'],
                'Published APP/UI association differs')
    legacy = read(b['legacyDonorMap'])
    svg_expected = svg_dependency(b, published, legacy)
    donors = {row['relativePath']: row for row in legacy['files'] if row['method'] != 'private-svg-checkout'}
    retained = {name: row for name, row in donors.items() if row['origin'] in
                ('retained-noncode-input', 'retained-native-source', 'independent-native-receipt')}
    # Only the reviewed prebuilt Word/native verification inputs override native source.
    # Other published APP code always comes from the bound fresh APP tree.
    for name in retained:
        if name not in published or name.startswith(('native/', 'build/native/')):
            published.setdefault(name, None)
    target.mkdir(mode=0o700)
    copied, linked, donor_before, files = 0, Counter(), {}, []
    for name in sorted(published):
        expected = published[name]
        old = donors.get(name)
        donor = Path(legacy['stagingRoot']) / name if old else None
        destination = target / name
        if name == b['localInput']['relativePath']:
            source = pin(b['localInput']['path'])
            require(source == {k: b['localInput'][k] for k in ('path', 'bytes', 'sha256')}, 'Protected local JS changed')
            new_copy(destination, Path(source['path']).read_bytes(), 0o600)
            origin = 'guarded-local-copy-not-publication'
            copied += 1
        elif old and (expected is None or expected.get('blob') == old['expected'].get('gitBlob')):
            actual = pin(donor)
            require(all(actual[k] == old['expected'][k] for k in ('bytes', 'sha256')), 'Immutable donor differs: '+name)
            old_state = physical(donor)
            donor_before.setdefault(str(donor), dict(pin=actual, physical=old_state))
            destination.parent.mkdir(parents=True, exist_ok=True)
            require(destination.parent.resolve(strict=True) == destination.parent and not os.path.lexists(destination), 'Stage alias')
            if old['origin'] == 'independent-native-receipt':
                new_copy(destination, donor.read_bytes(), old_state['mode'])
                copied += 1
            else:
                require(donor.stat().st_dev == target.stat().st_dev, 'Hardlink donor must share filesystem')
                os.link(donor, destination, follow_symlinks=False)
                linked[(old_state['device'], old_state['inode'])] += 1
            origin = old['origin']
        else:
            require(expected is not None, 'Unbound source input')
            data = git(ROOT, 'cat-file', 'blob', expected['blob'])
            require(len(data) == expected['bytes'] and hashlib.sha1(b'blob '+str(len(data)).encode()+b'\0'+data).hexdigest() == expected['blob'],
                    'Published blob differs')
            new_copy(destination, data, 0o700 if expected['mode'] == '100755' else 0o600)
            origin = 'published-fresh-app-cut-blob'
            copied += 1
        files.append(dict(relativePath=name, origin=origin, **pin(destination)))
    svg = target / 'upstream/androidsvg'
    svg.parent.mkdir(parents=True, exist_ok=True)
    git(ROOT, 'clone', '--no-local', '--no-checkout', '--single-branch', '--no-tags', '--template=', '--', b['svgDonor'], svg)
    git(svg, 'checkout', '--detach', b['svgHead'])
    git(svg, 'remote', 'remove', 'origin')
    require(git(svg, 'rev-parse', 'HEAD').decode().strip() == b['svgHead'] and
            git(svg, 'rev-parse', 'HEAD^{tree}').decode().strip() == b['svgDependency']['tree'] and
            not os.path.lexists(svg/'.git/objects/info/alternates') and
            git(svg, 'status', '--porcelain=v1', '--untracked-files=all') == b'', 'Independent local SVG checkout differs')
    tracked_svg = rows(git(svg, 'ls-tree', '-rlz', '--full-tree', 'HEAD'))
    require(set(tracked_svg) == set(svg_expected) and all(
            all(tracked_svg[name][k] == svg_expected[name][k] for k in ('bytes', 'mode')) for name in svg_expected),
            'Independent SVG tree source membership differs')
    for row in legacy['files']:
        if row['method'] != 'private-svg-checkout':
            continue
        path = target / row['relativePath']
        actual = pin(path)
        require(all(actual[k] == row['expected'][k] for k in ('bytes', 'sha256')), 'SVG source differs')
        files.append(dict(relativePath=row['relativePath'], origin='independent-local-svg', **actual))
    for name in ('appOutput', 'uiOutput'):
        Path(b[name]).mkdir(mode=0o700)
    for relative, output in [('app/build', b['appOutput']), ('build/native-ui', b['uiOutput'])]:
        path = target / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        require(not os.path.lexists(path), 'Output alias already exists')
        path.symlink_to(output, target_is_directory=True)
    build_phase = Path(b['buildPhase'])
    build_phase.mkdir(parents=True, mode=0o700)
    (build_phase/'jvm-tmp').mkdir(mode=0o700)
    history = target/'.gradle/9.8.2/executionHistory'
    history.mkdir(parents=True, mode=0o700)
    require(not list(history.iterdir()), 'Fresh stage history required')
    for name, row in donor_before.items():
        require(pin(name) == row['pin'], 'Old source bytes changed')
        current = physical(Path(name)); previous = row['physical']
        require(all(current[k] == previous[k] for k in ('device', 'inode', 'mode', 'bytes', 'mtimeNs')) and
                current['links'] == previous['links'] + linked[(previous['device'], previous['inode'])], 'Old source identity/link count differs')
    require(git(ROOT, 'ls-tree', '-rlz', '--full-tree', b['projectCommit']) == raw, 'Published source bookend differs')
    required_witnesses(b, files)
    scoped = emit(target, 'SCOPED-INPUTS.json', dict(projectCommit=b['projectCommit'], projectTree=b['projectTree'],
        sourceIdentity=b['sourceIdentity'],
        files=files, localOnlyInput=b['localInput'], nativePolicy='Native4/prebuilt Word7 only; held canonical native3 NOT rebuilt',
        freshUi=True, freshApp=True, actualUiSourceReceipt=actual_ui,
        svgDependency=dict(commit=b['svgHead'], tree=b['svgDependency']['tree'], publishedGitlink='ABSENT',
                           sourceFiles=len(svg_expected), sourceFileMapSha256=b['svgDependency']['sourceFileMapSha256'])))
    old_inodes = {(row['physical']['device'], row['physical']['inode']) for row in donor_before.values()}
    allocated, seen = 0, set()
    for path in [target] + list(target.rglob('*')):
        info = path.lstat(); identity = (info.st_dev, info.st_ino)
        if identity not in seen and identity not in old_inodes:
            allocated += info.st_blocks * 512
            seen.add(identity)
    return dict(status='PRIMARY_0FE_APP_STAGE_MATERIALIZED', stage=str(target), scopedInputs=scoped, inputCount=len(files),
        copiedFiles=copied, hardlinkedFiles=sum(linked.values()), oldSourcePreserved=True,
        newStageAllocatedBytesAtReceipt=allocated, allocationScope='New stage inodes, directories, private SVG Git and scoped receipt; excludes shared donor inodes and later compiler growth',
        appOutput=b['appOutput'], uiOutput=b['uiOutput'], uiSource=b['uiSource'], actualUiSourceReceipt=actual_ui,
        outputRoots={key: physical(Path(b[key])) for key in ('appOutput', 'uiOutput')},
        council=council, bindings=b['sealedBindings'], sourceIdentity=b['sourceIdentity'],
        resolvedBindings=b['resolvedBindingPin'], actualInputs=b['actualInputPin'], native4=b['native4'])


def main(args):
    b, council = approved(args)
    require(all(b[key] is None for key in ('actualStageMaterialization', 'actualStageRelease', 'actualScopedInputs')),
            'Materialize inputs cannot claim an existing stage')
    phase = Path(b['materializePhase'])
    with Path(b['lock']).open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        result = dict(status='FAILED_NO_AUTOMATIC_RETRY')
        before = None
        phase_owned = False
        try:
            require(not os.path.lexists(phase), 'Materialization already attempted')
            phase.mkdir(parents=True, mode=0o700)
            phase_owned = True
            resolved = emit(phase, 'RESOLVED-BINDINGS.json', b)
            resource_admission(args, b, 'materialize-app-stage', phase, resolved)
            b['resolvedBindingPin'] = resolved
            ui = ui_receipt(args, b)
            emit(phase, 'LOCK.json', dict(pid=os.getpid(), acquired=True, council=council))
            before = snapshot(b); emit(phase, 'GUARDS-BEFORE.json', before)
            result.update(stage(b, council, ui, phase))
        except BaseException as error:
            result['firstFailure'] = type(error).__name__+': '+str(error)
        finally:
            try:
                if before is not None:
                    try:
                        after = snapshot(b)
                        matches = after == before and verify(resolved) == resolved
                        result['guardsAfter'] = emit(phase, 'GUARDS-AFTER.json', dict(after, matches=matches))
                        if not matches:
                            result['status'] = 'GUARD_CLOSURE_FAILURE'
                    except BaseException as error:
                        result.update(status='GUARD_CLOSURE_FAILURE', guardError=repr(error))
                if phase_owned:
                    result['exitCode'] = 0 if result['status'] == 'PRIMARY_0FE_APP_STAGE_MATERIALIZED' else 1
                    result_pin = emit(phase, 'RESULT.json', result)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                if phase_owned:
                    emit(phase, 'LOCK-RELEASED.json', dict(pid=os.getpid(), released=True, result=pin(phase/'RESULT.json')))
        return 0 if result['status'] == 'PRIMARY_0FE_APP_STAGE_MATERIALIZED' else 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    common_args(parser)
    raise SystemExit(main(parser.parse_args()))
