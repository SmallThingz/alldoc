#!/usr/bin/env python3
"""Bind a reviewed, clean UI checkout and its complete source bundle locally."""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
DIRECTORIES = ('src', 'applications', 'scripts/foreground-resource-exporter')
EXPLICIT = ('build.gradle', 'gradle.properties', 'applications/reverb/scripts/generate_reverb_brand_plate.py')


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def git(source, *args):
    return subprocess.check_output(['git', '-C', str(source), *args], text=True).strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', required=True, type=Path)
    parser.add_argument('--commit', required=True)
    parser.add_argument('--upstream', required=True)
    parser.add_argument('--reverb-commit', required=True)
    parser.add_argument('--reverb-ui-commit', required=True,
                        help='Actual observed Reverb UI gitlink, which may precede the chosen upstream.')
    args = parser.parse_args()
    source = args.source.resolve()
    commit = git(source, 'rev-parse', args.commit + '^{commit}')
    upstream = git(source, 'rev-parse', args.upstream + '^{commit}')
    reverb_ui = git(source, 'rev-parse', args.reverb_ui_commit + '^{commit}')
    if git(source, 'rev-parse', 'HEAD') != commit or git(source, 'status', '--porcelain'):
        raise SystemExit('Use the reviewed clean UI checkout at the explicit commit.')
    pin_path = ROOT / 'third_party/native-ui/source.json'
    previous_bytes = pin_path.read_bytes()
    pin = json.loads(previous_bytes)
    if pin['bootstrap'].get('mode') in ('local-public-source-patch', 'local-public-source-update-patch'):
        raise SystemExit('This checkout uses a source patch pin. Review the new source manifest and bootstrap patch together.')
    previous = pin['base_commit']
    if commit == previous:
        raise SystemExit('Already pinned; no update needed.')
    for ancestor in (previous, upstream, reverb_ui):
        subprocess.run(['git', '-C', str(source), 'merge-base', '--is-ancestor', ancestor, commit], check=True)
    tracked = set(git(source, 'ls-tree', '-r', '--name-only', commit).splitlines())
    actual = set(EXPLICIT)
    directories = DIRECTORIES
    provenance = 'docs/resource-provenance'
    if (source / provenance).is_dir():
        directories += (provenance,)
    notice_names = set(pin['notice_sources'])
    if provenance in directories:
        notice_names = {n.replace('src/main/resource-provenance/', provenance + '/', 1)
                        if n.startswith('src/main/resource-provenance/') else n for n in notice_names}
    for name in directories:
        directory = source / name
        if not directory.is_dir():
            raise SystemExit('Missing input directory: ' + name)
        actual.update(p.relative_to(source).as_posix() for p in directory.rglob('*') if p.is_file())
    expected = set(EXPLICIT) | {n for n in tracked if any(n.startswith(d + '/') for d in directories)}
    if actual != expected or not actual <= tracked:
        raise SystemExit('Committed and actual build inputs differ.')
    for name in actual | notice_names:
        if not (source / name).is_file() or (source / name).is_symlink():
            raise SystemExit('Missing or linked source: ' + name)
    pin.update(base_commit=commit, source_tree=git(source, 'rev-parse', 'HEAD^{tree}'),
               upstream_commit=upstream, files={n: sha(source / n) for n in sorted(actual)},
               notice_sources={n: sha(source / n) for n in sorted(notice_names)})
    pin['integration'].update(commit=commit, previous_pin=previous, merge_commit=commit,
                             production_base_commit=previous, published_upstream=upstream,
                             purpose='Integrate the latest published Reverb UI while preserving AllDoc foreground grain and reader components. Build and physical qualification are separate.')
    pin['latest_reverb_observation'] = dict(reference=pin['reverb_reference'],
                                          app_commit=args.reverb_commit, ui_gitlink=reverb_ui)
    # Check reviewed attribution and notice identities before creating any bundle.
    notice_spec = importlib.util.spec_from_file_location(
        'alldoc_native_ui_notices', ROOT / 'scripts/native-ui-notices.py')
    notices = importlib.util.module_from_spec(notice_spec)
    notice_spec.loader.exec_module(notices)
    pin['attribution'] = notices.attribution.SPEC
    pin['notice_sources'] = {name: sha(source / name) for name in sorted(notices.attribution.SPEC['files'])}
    expected_history = notices.attribution.HISTORY
    if ('historical_attribution_before_c337' in pin and
            pin['historical_attribution_before_c337'] != expected_history):
        raise SystemExit('Retained attribution history changed; review it first.')
    if 'historical_attribution_before_c337' not in pin:
        if hashlib.sha256(previous_bytes).hexdigest() != expected_history['sourceManifestSha256']:
            raise SystemExit('The prior attribution manifest needs explicit review.')
        pin['historical_attribution_before_c337'] = expected_history
    notices.generate(source, (json.dumps(pin, indent=2, sort_keys=True) + '\n').encode())
    old_bundle = pin_path.parent / pin['bootstrap']['bundle']
    if sha(old_bundle) != pin['bootstrap']['bundle_sha256']:
        raise SystemExit('Previous source bundle changed.')
    bundle = pin_path.parent / ('alldoc-' + commit + '.bundle')
    if bundle.exists():
        raise SystemExit('Bundle already exists; reconcile the previous attempt first.')
    subprocess.run(['git', '-C', str(source), 'bundle', 'create', str(bundle), 'HEAD'], check=True)
    subprocess.run(['git', '-C', str(source), 'bundle', 'verify', str(bundle)], check=True)
    with bundle.open('rb') as stream:
        header = []
        while line := stream.readline():
            if line == b'\n':
                break
            header.append(line)
    if header != [b'# v2 git bundle\n', (commit + ' HEAD\n').encode()]:
        raise SystemExit('Expected a self-contained source bundle with the reviewed HEAD.')
    pin['bootstrap'] = dict(bundle=bundle.name, bundle_sha256=sha(bundle))
    with tempfile.TemporaryDirectory(prefix='.pin-update-', dir=pin_path.parent) as scratch:
        staged_pin = Path(scratch) / 'source.json'
        staged_notices = Path(scratch) / 'notices.txt'
        staged_pin.write_text(json.dumps(pin, indent=2, sort_keys=True) + '\n')
        subprocess.run([sys.executable, str(ROOT / 'scripts/native-ui-notices.py'),
                        '--source', str(source), '--pin', str(staged_pin),
                        '--output', str(staged_notices)], check=True)
        if (pin_path.read_bytes() != previous_bytes or git(source, 'rev-parse', 'HEAD') != commit
                or git(source, 'status', '--porcelain')
                or any(sha(source / n) != digest for n, digest in pin['files'].items())
                or any(sha(source / n) != digest for n, digest in pin['notice_sources'].items())):
            raise SystemExit('Source changed during pin preparation.')
        staged_notices.replace(pin_path.parent / 'assets/native-ui-notices.txt')
        staged_pin.replace(pin_path)
    print(json.dumps(dict(commit=commit, tree=pin['source_tree'], inputs=len(actual),
                          pin_sha256=sha(pin_path), bundle_sha256=sha(bundle))))


if __name__ == '__main__':
    main()
