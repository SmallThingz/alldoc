#!/usr/bin/env python3
"""Regenerate exact-version Android PDF dependency notices from locked Cargo packages."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
from prepare_pdf_source import prepared_pdf, package_configs

ROOT = Path(__file__).resolve().parent.parent
BASE = ROOT / 'native/pdf'
# These releases declare MIT in Cargo.toml but contain no standalone license in
# either the published package or their exact upstream Git tree. Keep that fact
# explicit instead of fabricating an upstream copyright notice.
DECLARATIONS = {
    ('pdf-extract', '0.12.1'): '47b792ba04c5f3b6e478072b2efb8e1a2a06ec7e',
    ('adobe-cmap-parser', '0.4.1'): 'ac107d55f0d31a9d47955082238ab9e4fb157cdb',
    ('type1-encoding-parser', '0.1.1'): '55d193e28c9a5909be02a5b1f91fd3f76b076747',
}


def digest(value):
    return hashlib.sha256(value).hexdigest()


def gather(source):
    packages = {}
    configs = package_configs(ROOT)
    projected = {(source / "vendor" / name / "Cargo.toml").resolve(): (name, config)
                 for name, config in configs.items()}
    for manifest, (_, config) in projected.items():
        if digest(manifest.read_bytes()) != config["files"]["Cargo.toml"]["post"]:
            raise RuntimeError("projected notice manifest differs from the authenticated source")
    for target in ('aarch64-linux-android', 'x86_64-linux-android'):
        metadata = json.loads(subprocess.check_output([
            'cargo', 'metadata', '--locked', '--offline', '--manifest-path',
            str(source / 'Cargo.toml'), '--format-version', '1', '--filter-platform', target], cwd=ROOT))
        nodes = {node['id']: node for node in metadata['resolve']['nodes']}
        seen = set()
        todo = [metadata['resolve']['root']]
        while todo:
            key = todo.pop()
            if key in seen: continue
            seen.add(key)
            todo.extend(nodes[key]['dependencies'])
        for package in metadata['packages']:
            if package['id'] not in seen:
                continue
            manifest = Path(package['manifest_path']).resolve()
            if package['source'] is None:
                if manifest == (source / 'Cargo.toml').resolve():
                    continue  # The app is not an upstream dependency.
                expected = projected.get(manifest)
                if expected is None or (package['name'], package['version']) != (expected[0], expected[1]['version']):
                    raise RuntimeError('Unrecognized path dependency in PDF notices')
            key = (package['name'], package['version'])
            if key in packages and packages[key]['id'] != package['id']:
                raise RuntimeError('Mixed dependency sources in PDF notices')
            packages[key] = package

    output = {}
    inventory = []
    for key, package in sorted(packages.items()):
        name, version = key
        directory = Path(package['manifest_path']).parent
        vcs_path = directory / '.cargo_vcs_info.json'
        vcs = json.loads(vcs_path.read_text()) if vcs_path.exists() else {}
        revision = vcs.get('git', {}).get('sha1')
        item = dict(name=name, version=version, license=package['license'],
                    source=package.get('repository'), revision=revision,
                    manifestSha256=digest((directory / 'Cargo.toml.orig').read_bytes()), notices=[])
        if package['source'] is None:
            projected_name, config = projected[Path(package['manifest_path']).resolve()]
            config_file = 'third_party/' + projected_name + '.json'
            item['projection'] = {
                'file': config_file,
                'sha256': digest((ROOT / config_file).read_bytes()),
                'crateSha256': config['crateSha256'],
                'patchSha256': config['patchSha256'],
                'manifestSha256': digest((directory / 'Cargo.toml').read_bytes()),
                'sourceSha256': digest((directory / 'src/lib.rs').read_bytes()),
            }

        files = [file for file in directory.iterdir() if file.is_file() and
                 file.name.upper().startswith(('LICENSE', 'COPYING', 'NOTICE', 'AUTHORS'))]
        if key in DECLARATIONS:
            if revision != DECLARATIONS[key] or package['license'] != 'MIT':
                raise RuntimeError(f'Upstream declaration changed for {name} {version}')
            authors = ', '.join(package['authors'])
            notice = (
                f'Package: {name} {version}\n'
                f'Upstream author declaration: {authors}\n'
                f'Upstream manifest: {package["repository"]}/blob/{revision}/Cargo.toml\n'
                'Declared license: MIT\n\n'
                'This upstream revision supplies the MIT SPDX declaration in its Cargo manifest,\n'
                'but no standalone license or copyright notice. Author attribution above is\n'
                'preserved from that manifest; no copyright year is asserted. The following\n'
                'standard MIT terms correspond to that declaration (https://spdx.org/licenses/MIT.html).\n\n'
                + (BASE / 'mit-terms.txt').read_text())
            files_data = [(f'{name}-{version}-MIT-DECLARATION.txt', notice.encode())]
            item['noticeBasis'] = 'Exact-version upstream Cargo SPDX declaration; standard MIT terms and declared author attribution.'
        elif key == ('alloc-stdlib', '0.2.4'):
            expected_revision = 'ae42d22078b98549e987d2f03d12df7b984fde47'
            filename = 'alloc-stdlib-0.2.4-LICENSE'
            data = (BASE / 'upstream-notices' / filename).read_bytes()
            if (revision != expected_revision or package['license'] != 'BSD-3-Clause' or
                    digest(data) != 'c0c56f26d9c051cac4d200c34c84e7ae9aaa853e01a982a1df08b09931e518ae'):
                raise RuntimeError('alloc-stdlib upstream license identity changed')
            files_data = [(filename, data)]
            item['noticeBasis'] = 'The published subcrate omits the repository-root license; copied from its exact VCS revision.'
            item['noticeSource'] = f'https://raw.githubusercontent.com/dropbox/rust-alloc-no-stdlib/{expected_revision}/LICENSE'
        else:
            files_data = [(f'{name}-{version}-{file.name}', file.read_bytes()) for file in sorted(files)]
            if not files_data:
                raise RuntimeError(f'No dependency notice found: {name} {version}')
        for filename, data in files_data:
            output[filename] = data
            item['notices'].append(dict(file=filename, sha256=digest(data)))
        inventory.append(item)

    return output, inventory


def collect(source, *, check=False):
    output, inventory = gather(source)
    notices = BASE / 'notices'
    inventory_data = (json.dumps(inventory, indent=2) + '\n').encode()
    bundle = ('\n\n'.join(f'===== {filename} =====\n' + data.decode('utf-8')
                            for filename, data in sorted(output.items())) + '\n').encode()
    expected = {notices/name: data for name, data in output.items()}
    expected[BASE / 'dependencies-upstream.json'] = inventory_data
    expected[ROOT / 'app/src/main/assets/pdf-notices.txt'] = bundle
    if check:
        for path, data in expected.items():
            if not path.is_file() or path.read_bytes() != data:
                raise RuntimeError(f'Stale PDF dependency notice: {path}')
        print(f'{len(inventory)} Android dependencies: notices match the locked source graph')
        return
    notices.mkdir(exist_ok=True)
    for file in notices.iterdir():
        if file.is_file() and file.name not in output: file.unlink()
    for path, data in expected.items(): path.write_bytes(data)
    print(f'{len(inventory)} Android dependencies, {len(output)} notices, {len(bundle)} bundled bytes')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true', help='Refuse stale notices without writing files')
    args = parser.parse_args()
    with prepared_pdf(ROOT, ROOT / 'build/native/pdf', offline=True) as source:
        collect(source, check=args.check)


if __name__ == '__main__': main()
