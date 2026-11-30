#!/usr/bin/env python3
"""Generate or verify the exact local UI library's bundled attribution."""
import argparse
import hashlib
import json
from pathlib import Path
import re

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--source', type=Path, required=True)
parser.add_argument('--pin', type=Path, required=True)
parser.add_argument('--output', type=Path, required=True)
parser.add_argument('--check', action='store_true')
args = parser.parse_args()
pin_bytes = args.pin.read_bytes()
pin = json.loads(pin_bytes)
records = pin.get('notice_sources', {})
expected_names = {'LICENSE.txt', 'ORIGIN.json', 'SOURCE-foundation.json', 'SOURCE-motion.json',
                  'SOURCE-motion.md', 'SOURCE-text.json', 'SOURCE-theme.json', 'SOURCE-view-animation.json',
                  'SOURCE-click-interactions.json', 'SOURCE-controls.json', 'SOURCE-dialogs.json',
                  'SOURCE-paragraph-views.json'}
icon_dir = 'docs/resource-provenance/reverb-icons'
if f'{icon_dir}/OWNERSHIP.json' not in pin['files']:
    icon_dir = 'src/main/resource-provenance/reverb-icons'
expected_names.update({
    'SOURCE-appearance-controls.md',
    'SOURCE-audio-blob.json',
    'SOURCE-buffer-segment.json',
    'SOURCE-capture-control-surface.json',
    'SOURCE-detail-cards.json',
    'SOURCE-path-icon-mask.md',
    'SOURCE-waveform.json',
    'docs/icons.md',
    f'{icon_dir}/README.md',
    f'{icon_dir}/SOURCE.json',
    f'{icon_dir}/OWNERSHIP.json',
    f'{icon_dir}/APACHE-2.0.txt',
    f'{icon_dir}/GPL-3.0.txt',
})
if set(records) != expected_names:
    raise SystemExit('native-ui attribution source inventory is incomplete')
texts = {}
for name, expected in records.items():
    data = (args.source / name).read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        raise SystemExit('native-ui attribution changed: ' + name)
    texts[name] = data.decode('utf-8')
build = (args.source / 'build.gradle').read_bytes()
if hashlib.sha256(build).hexdigest() != pin['files']['build.gradle']:
    raise SystemExit('native-ui build/version differs from the reviewed source pin')
version = re.search(r"(?m)^version\s*=\s*'([^']+)'", build.decode('utf-8')).group(1)
icon_source = 'src/main/kotlin/smallthingz/ui/icons/MaterialRoundedPaths.kt'
icon_bytes = (args.source / icon_source).read_bytes()
if hashlib.sha256(icon_bytes).hexdigest() != pin['files'][icon_source]:
    raise SystemExit('native-ui icon copyright source differs from the reviewed source pin')
icon_text = icon_bytes.decode('utf-8')
if not icon_text.startswith('/*\n') or '*/' not in icon_text:
    raise SystemExit('native-ui icon copyright header is missing')
icon_notice = icon_text.split('*/', 1)[0] + '*/'
parts = [f'smallthingz.ui {version}',
         'Apache License 2.0; retained Reverb domain artwork GPL-3.0 (see provenance)', '', pin['repository'],
         'Base revision: ' + pin['base_commit'],
         'Reverb revision: ' + pin['reverb_gitlink_commit'],
         'Source manifest SHA-256: ' + hashlib.sha256(pin_bytes).hexdigest(), '',
         'Native Android UI primitives, derived in part from AndroidX and the Android Open Source Project.',
         'The original extraction/provenance records below retain their original paths and validation notes.',
         'Those historical notes do not qualify this application build.', '',
         'LICENSE', '=' * 72, texts['LICENSE.txt'].rstrip()]
parts.extend(['', '=' * 72, 'AndroidX Material Rounded icon copyright notice',
              icon_source, '', icon_notice])
for name in sorted(expected_names - {'LICENSE.txt'}):
    parts.extend(['', '=' * 72, name, 'SHA-256: ' + records[name], '', texts[name].rstrip()])
result = ('\n'.join(parts) + '\n').encode('utf-8')
if args.check:
    if not args.output.is_file() or args.output.read_bytes() != result:
        raise SystemExit('Native UI notices are stale; run scripts/native-ui-notices.py with the same arguments without --check')
else:
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(result)
print(json.dumps({'file': str(args.output), 'bytes': len(result), 'sha256': hashlib.sha256(result).hexdigest(), 'checked': args.check}))
