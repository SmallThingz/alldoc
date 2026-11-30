#!/usr/bin/env python3
"""Generate notices only from Gradle's exact runtime receipt; never scan caches.

Collect: ./gradlew -I scripts/application-notices.init.gradle :app:collectApplicationNoticeInputs
Generate: python3 scripts/application-notices.py --resolved .tmp/application-notices/resolved.json \
  --previous app/src/main/assets/application-notices.txt --output-dir .tmp/application-notices/candidate
Review the candidate before copying its files into native/ and app/src/main/assets/.
The prior notice bundle is retained verbatim for third-party attribution continuity.
"""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET
import zipfile


def digest(data):
    return hashlib.sha256(data).hexdigest()


def stable(value):
    return json.dumps(value, indent=2, sort_keys=True, ensure_ascii=False) + '\n'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--resolved', type=Path, required=True)
    parser.add_argument('--previous', type=Path, required=True)
    parser.add_argument('--output-dir', type=Path, required=True)
    args = parser.parse_args()
    receipt = json.loads(args.resolved.read_text())
    if receipt.get('schema') != 2 or receipt.get('configuration') != 'releaseRuntimeClasspath':
        raise ValueError('Expected releaseRuntimeClasspath receipt schema 2')
    prior = args.previous.read_bytes()
    texts = {}
    artifacts = {}

    def verified_bytes(item):
        path = Path(item['file'])
        raw = path.read_bytes()
        if digest(raw) != item['sha256']:
            raise ValueError('Resolved input SHA-256 mismatch: ' + str(path))
        return path, raw

    def retain(raw):
        # Preserve original bytes in inventory hashes; decode only for display.
        key = digest(raw)
        texts[key] = raw.decode('utf-8', errors='replace')
        return key

    def embedded(data, prefix='', depth=0):
        found = []
        if not zipfile.is_zipfile(io.BytesIO(data)):
            return found
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            for entry in sorted(archive.infolist(), key=lambda x: x.filename):
                if entry.is_dir():
                    continue
                name = entry.filename
                if re.search(r'(^|/)(licen[cs]e|notice|copying|copyright)([._-]|$)', name, re.I):
                    if entry.file_size > 8 * 1024 * 1024:
                        raise ValueError('Oversized notice: ' + prefix + name)
                    raw = archive.read(entry)
                    found.append({'entry': prefix + name, 'sha256': retain(raw)})
                elif depth == 0 and name.lower().endswith('.jar'):
                    if entry.file_size > 128 * 1024 * 1024:
                        raise ValueError('Oversized nested jar: ' + name)
                    found.extend(embedded(archive.read(entry), prefix + name + '!/', 1))
        return found

    for item in receipt['artifacts']:
        path, raw = verified_bytes(item)
        row = {key: item[key] for key in ('name', 'type', 'classifier', 'artifactId') if key in item}
        row.update(file=path.name, sha256=digest(raw), notices=embedded(raw))
        artifacts.setdefault(item['component'], []).append(row)
    components = []
    for item in sorted(receipt['components'], key=lambda x: x['id']):
        row = {key: item[key] for key in ('id', 'module', 'dependencies') if key in item}
        row['artifacts'] = sorted(artifacts.pop(item['id'], []), key=lambda x: (x['file'], x['sha256']))
        row['poms'] = []
        for pom in sorted(item.get('poms', []), key=lambda x: x['file']):
            path, raw = verified_bytes(pom)
            root = ET.fromstring(raw)
            # Namespace-independent paths work with Maven's normal default namespace.
            licenses = []
            for license_node in root.findall('{*}licenses/{*}license'):
                licenses.append({child.tag.rsplit('}', 1)[-1]: (child.text or '').strip() for child in license_node})
            row['poms'].append({'file': path.name, 'sha256': digest(raw), 'declared_licenses': licenses})
        if 'module' in item and not row['poms']:
            raise ValueError('Missing exact POM for ' + item['module'])
        components.append(row)
    if artifacts:
        raise ValueError('Artifact components absent from graph: ' + ', '.join(artifacts))
    lines = ['AllDoc application dependency notices',
             'Exact resolved releaseRuntimeClasspath graph. Constraints and metadata may have no runtime artifact.',
             'Native engine, font and native UI notices are bundled separately.', '']
    for component in components:
        lines.append(component.get('module', component['id']))
        declared = [license for pom in component['poms'] for license in pom['declared_licenses']]
        for license in declared:
            lines.append('  Declared license: ' + license.get('name', '(unnamed)') + (' - ' + license['url'] if license.get('url') else ''))
        if component.get('module') and not declared:
            lines.append('  No license declared in this exact POM; review retained notices and upstream licensing.')
        for artifact in component['artifacts']:
            lines.append('  Artifact: ' + artifact['file'] + ' SHA-256 ' + artifact['sha256'])
            for notice in artifact['notices']:
                lines.append('  Notice: ' + notice['entry'] + ' [' + notice['sha256'] + ']')
        lines.append('')
    for key, body in sorted(texts.items()):
        lines.extend(['=' * 72, 'Embedded license/notice SHA-256 ' + key, '=' * 72, body, ''])
    # Keep prior legal texts verbatim; mark its historical module list explicitly.
    marker = b'\n========================================================================\nRetained prior attribution bundle (historical inventory; current graph is above)\n========================================================================\n'
    if marker in prior:
        prior = prior.split(marker, 1)[1]
    bundle = '\n'.join(lines).encode('utf-8') + marker + prior
    inventory = {'schema': 2, 'configuration': receipt['configuration'], 'components': components,
                 'embedded_notice_hashes': sorted(texts), 'retained_attribution_sha256': digest(prior),
                 'bundle_sha256': digest(bundle)}
    args.output_dir.mkdir(parents=True, exist_ok=True)
    (args.output_dir / 'application-dependencies.json').write_text(stable(inventory))
    (args.output_dir / 'application-notices.txt').write_bytes(bundle)
    print(f'{len(components)} components; {len(texts)} embedded notices; candidate: {args.output_dir}')


if __name__ == '__main__':
    main()
