#!/usr/bin/env python3
"""Generate runtime notices from an explicitly resolved dependency inventory.

Other applications use --application-name NAME --no-core-extras. Supplemental
texts require an exact component/POM and text hash in --supplements JSON.
"""
import argparse, hashlib, io, json, re, zipfile
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

def sha(data): return hashlib.sha256(data).hexdigest()
def verified(row):
    data = Path(row['path']).read_bytes()
    assert len(data) == row['bytes'] and sha(data) == row['sha256'], row['path']
    return data

def embedded(data, prefix='', depth=0):
    found = []
    if not zipfile.is_zipfile(io.BytesIO(data)): return found
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        for entry in z.infolist():
            if entry.is_dir(): continue
            name = entry.filename
            if re.search(r'(^|/)(?:third[_-]party[_-])?(licen[cs]e|notice|copying|copyright)([._-]|$)', name, re.I):
                assert entry.file_size <= 8 * 1024 * 1024
                found.append((prefix + name, z.read(entry)))
            elif depth == 0 and name.lower().endswith('.jar'):
                assert entry.file_size <= 128 * 1024 * 1024
                found += embedded(z.read(entry), prefix + name + '!/', depth + 1)
    return found

# Exact official Maven evidence, independently fetched before adding these exceptions.
# Leaf/parent pins prevent a new version or unrelated missing-license component from inheriting terms.
PARENT_LICENSES = {
    'com.google.guava:failureaccess:1.0.3': (
        'c54beff37f6d42d43e14722d54a522c9ad51ef97fc5b79277e62a3ebf882f3bb',
        'com.google.guava:guava-parent:33.4.0-android',
        '7220ede61026596fbc720ee4b93246fa2d14f328058532b59ef053de397c7d83'),
    'com.google.guava:guava:33.5.0-android': (
        '7d3d644b38bac031c615c3e8ba7e00dc2135bbadc11ea59a48dbcedc422a62a0',
        'com.google.guava:guava-parent:33.5.0-android',
        'bd77cc2dad91912f1a3bffa7bf7e576ecf57992f58f9afa132fd61ef250baadf'),
    'com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava': (
        '18d4b1db26153d4e55079ce1f76bb1fe05cdb862ef9954a88cbcc4ff38b8679b',
        'com.google.guava:guava-parent:26.0-android',
        'f8698ab46ca996ce889c1afc8ca4f25eb8ac6b034dc898d4583742360016cc04'),
}
EMPTY_FUTURE = 'com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava'
EMPTY_FUTURE_JAR_SHA = 'b372a037d4230aa57fbeffdef30fd6123f9c0c2db85d0aced00c91b974f33f99'
MAVEN_NS = {'m': 'http://maven.apache.org/POM/4.0.0'}

def pom_coordinate(element):
    return ':'.join(element.findtext('m:' + key, default='', namespaces=MAVEN_NS)
                    for key in ('groupId', 'artifactId', 'version'))

def missing_license_evidence(item, graph, inventory):
    """Return attributed license lines and optional source-header appendix for known exceptions only."""
    component = item['component']
    if component == 'com.google.guava:listenablefuture:1.0':
        assert len(item['sources']) == 1
        source = verified(item['sources'][0]['file'])
        with zipfile.ZipFile(io.BytesIO(source)) as archive:
            java = archive.read('com/google/common/util/concurrent/ListenableFuture.java')
        assert b'Copyright (C) 2007 The Guava Authors' in java
        assert b'Licensed under the Apache License, Version 2.0' in java
        return ['  No license declared in resolved POM; see exact Guava source-header evidence below.'], (
            component + ': resolved source archive SHA-256 ' + sha(source) +
            ', ListenableFuture.java SHA-256 ' + sha(java) +
            ': its header identifies the Guava Authors and Apache-2.0.')
    assert component in PARENT_LICENSES, 'Unsupported missing-license component: ' + component
    leaf_sha, parent_coordinate, parent_sha = PARENT_LICENSES[component]
    assert len(item['pom']) == 1
    leaf = verified(item['pom'][0]['file'])
    assert sha(leaf) == leaf_sha, 'Unexpected leaf POM bytes: ' + component
    parent = ET.fromstring(leaf).find('m:parent', MAVEN_NS)
    assert parent is not None and pom_coordinate(parent) == parent_coordinate
    parent_row = inventory.get('licenseEvidence', {}).get(parent_coordinate)
    assert parent_row is not None, 'Add hash-bound licenseEvidence for ' + parent_coordinate
    parent_bytes = verified(parent_row['file'])
    assert sha(parent_bytes) == parent_sha, 'Unexpected parent POM bytes: ' + parent_coordinate
    parent_xml = ET.fromstring(parent_bytes)
    assert pom_coordinate(parent_xml) == parent_coordinate
    licenses = parent_xml.findall('m:licenses/m:license', MAVEN_NS)
    assert licenses, 'Parent POM has no declared licenses'
    lines = ['  Inherited license from ' + parent_coordinate + ' POM SHA-256 ' + parent_sha +
             ' (leaf POM SHA-256 ' + leaf_sha + '): ' +
             license.findtext('m:name', default='', namespaces=MAVEN_NS) + ' ' +
             license.findtext('m:url', default='', namespaces=MAVEN_NS) for license in licenses]
    if component == EMPTY_FUTURE:
        artifacts = [a for a in graph['artifacts'] if a.get('componentType') == 'external-module' and a['component'] == component]
        assert len(artifacts) == 1, 'Expected exactly one empty ListenableFuture artifact'
        raw = verified(artifacts[0]['file'])
        assert len(raw) == 2199 and sha(raw) == EMPTY_FUTURE_JAR_SHA, 'Unexpected empty placeholder artifact'
        with zipfile.ZipFile(io.BytesIO(raw)) as archive:
            files = {e.filename for e in archive.infolist() if not e.is_dir()}
            assert files == {'META-INF/MANIFEST.MF',
                'META-INF/maven/com.google.guava/listenablefuture/pom.xml',
                'META-INF/maven/com.google.guava/listenablefuture/pom.properties'}
        lines.append('  Exact empty placeholder JAR SHA-256 ' + EMPTY_FUTURE_JAR_SHA +
                     '; only Maven/manifest metadata, no runtime classes. Guava supplies the implementation.')
    return lines, None

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--inventory', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--application-name', default='AllDoc')
    parser.add_argument('--no-core-extras', action='store_true', default=True)
    parser.add_argument('--supplements', type=Path)
    args = parser.parse_args()
    source = args.inventory.read_bytes(); inventory = json.loads(source)
    supplements = json.loads(args.supplements.read_text()) if args.supplements is not None else []
    supplemented = {item['component'] for item in supplements}
    lines = [args.application_name + ' application dependency notices', 'Resolved inventory SHA-256 ' + sha(source), 'Resolved runtime graphs listed below; coordinates without artifacts are metadata or constraints.', 'Native runtime and Native UI notices are separately bundled.', '']
    texts = {}
    selected_poms = {}
    source_evidence = set()
    for config, graph in inventory['configurations'].items():
        lines += ['=== ' + config + ' ===', '']
        artifacts = {}
        for item in graph['artifacts']:
            if item.get('componentType') != 'external-module': continue
            raw = verified(item['file']); row = []
            for name, body in embedded(raw):
                digest = sha(body); texts[digest] = body
                row.append((name, digest))
            artifacts.setdefault(item['component'], []).append((Path(item['file']['path']).name, sha(raw), row))
        for item in sorted(graph['metadata'], key=lambda x: x['component']):
            lines.append(item['component'])
            for pom in item['pom']:
                verified(pom['file'])
                selected_poms.setdefault(item['component'], set()).add(pom['file']['sha256'])
                for lic in pom['licenses']:
                    lines.append('  POM-declared license: ' + lic['name'] + ' ' + lic.get('url',''))
            if item['component'] in PARENT_LICENSES or (
                    not any(p['licenses'] for p in item['pom']) and item['component'] not in supplemented):
                evidence_lines, appendix = missing_license_evidence(item, graph, inventory)
                lines += evidence_lines
                if appendix is not None: source_evidence.add(appendix)
            for filename, digest, notices in artifacts.pop(item['component'], []):
                lines.append('  Artifact: ' + filename + ' SHA-256 ' + digest)
                for name, h in notices: lines.append('  Embedded: ' + name + ' SHA-256 ' + h)
            for source_archive in item.get('sources', []):
                raw = verified(source_archive['file'])
                for name, body in embedded(raw):
                    digest = sha(body); texts[digest] = body
                    lines.append('  Resolved source notice: ' + name + ' SHA-256 ' + digest +
                                 ' (archive SHA-256 ' + sha(raw) + ')')
            lines.append('')
        assert not artifacts, list(artifacts)
    lines += sorted(source_evidence)
    extras = []
    if not args.no_core_extras:
        lines += ['Shizuku API 13.1.5: MIT text below is from the URL in the resolved POM; provenance URL https://raw.githubusercontent.com/RikkaApps/Shizuku-API/master/LICENSE (current upstream, not a version-pinned tag).', 'Moonshine Voice: existing project license is retained below, including its explicit model-specific restrictions.', '']
        extras = [('Apache License 2.0', ROOT/'apps/core/src/main/assets/licenses/aicore-raster/png-0.18.1/LICENSE-APACHE'), ('Shizuku API upstream MIT', ROOT/'third_party/runtime-notices/shizuku-LICENSE'), ('Moonshine project license', ROOT/'apps/core/src/main/assets/moonshine-LICENSE.txt'), ('Moonshine third-party notices', ROOT/'apps/core/src/main/assets/moonshine-THIRD-PARTY-NOTICES.txt')]
    for title, path in extras:
        raw = path.read_bytes(); lines += ['=' * 72, title + ' SHA-256 ' + sha(raw), '=' * 72, raw.decode('utf-8', errors='replace'), '']
    if args.supplements is not None:
        for item in supplements:
            component = item['component']
            if component not in selected_poms:
                continue
            assert selected_poms[component] == {item['pom_sha256']}, 'Supplement POM changed: ' + component
            raw = (args.supplements.parent / item['path']).read_bytes()
            assert sha(raw) == item['sha256'], 'Supplement text changed: ' + item['path']
            lines += ['=' * 72, item['title'] + ' for ' + component +
                      ' POM SHA-256 ' + item['pom_sha256'] + ' text SHA-256 ' + sha(raw),
                      '=' * 72, raw.decode('utf-8', errors='replace'), '']
    for digest, body in sorted(texts.items()):
        lines += ['=' * 72, 'Artifact embedded notice SHA-256 ' + digest, '=' * 72, body.decode('utf-8', errors='replace'), '']
    output = ('\n'.join(lines)).encode()
    args.output.parent.mkdir(parents=True, exist_ok=True); args.output.write_bytes(output)
    print('embedded notices',len(texts),'bytes',len(output),'sha256',sha(output))

if __name__ == '__main__': main()
