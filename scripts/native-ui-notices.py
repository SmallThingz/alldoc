#!/usr/bin/env python3
"""Generate/check AllDoc notices with exact current-public and retained-historical origins."""
import argparse
import hashlib
import json
from pathlib import Path
import re

ATTRIBUTION_HELPER_SHA = '09f3450150b987b676058b9831c513bb08c5df598a4ae8e89ed9a99271f66e78'
def load_attribution():
    path=Path(__file__).resolve().with_name('native-ui-attribution.py')
    data=path.read_bytes()
    if hashlib.sha256(data).hexdigest()!=ATTRIBUTION_HELPER_SHA:
        raise ValueError('Pinned attribution helper changed')
    import types
    module=types.ModuleType('alldoc_native_ui_attribution')
    exec(compile(data,str(path),'exec'),module.__dict__)
    return module
attribution=load_attribution()

def generate(source,pin_bytes):
    pin=json.loads(pin_bytes)
    if (pin.get('base_commit') != '1c1f2f3b9dfaeb5842ca8695148584dbb1b44a6b' or
            pin.get('source_tree') != '969273e56acc2ccbab307b29f3217a7d4c414965' or
            pin.get('source_projection', {}).get('tree') != '0fe35364d787cd7c2fff03fed11d73f0821031b7' or
            pin['source_projection'].get('commit') is not None):
        raise ValueError('Notices require the reviewed AllDoc retained overlay and source projection')
    texts=attribution.read_texts(source,pin)
    records=pin['notice_sources']
    build=(source/'build.gradle').read_bytes()
    if hashlib.sha256(build).hexdigest()!=pin['files']['build.gradle']:
        raise ValueError('native-ui build/version differs from the reviewed source pin')
    match=re.search(r"(?m)^version\s*=\s*'([^']+)'",build.decode('utf-8'))
    if match is None:raise ValueError('native-ui version missing')
    version=match.group(1)
    icon_source='src/main/kotlin/smallthingz/ui/icons/MaterialRoundedPaths.kt'
    icon_bytes=(source/icon_source).read_bytes()
    if hashlib.sha256(icon_bytes).hexdigest()!=pin['files'][icon_source]:
        raise ValueError('native-ui icon copyright source differs from the reviewed source pin')
    icon_text=icon_bytes.decode('utf-8')
    if not icon_text.startswith('/*\n') or '*/' not in icon_text:
        raise ValueError('native-ui icon copyright header is missing')
    icon_notice=icon_text.split('*/',1)[0]+'*/'
    parts=[f'smallthingz.ui {version}',
        'Apache License 2.0; retained Reverb domain artwork GPL-3.0 (see provenance)', '',pin['repository'],
        'Retained overlay revision (provenance only): '+pin['base_commit'],
        'Source projection tree (no new commit): '+pin['source_projection']['tree'],
        'Public UI revision: '+attribution.PUBLIC_COMMIT,
        'Historical Reverb UI gitlink: '+pin['reverb_gitlink_commit'],
        'Source manifest SHA-256: '+hashlib.sha256(pin_bytes).hexdigest(), '',
        'Native Android UI primitives, derived in part from AndroidX and the Android Open Source Project.',
        'AllDoc retains 23 historical attribution files at their original names from '+attribution.HISTORICAL_COMMIT+'.',
        'Those retained files are local AllDoc overlay material, not content present in the public UI base.',
        'LICENSE.txt, docs/icons.md and docs/provenance.md are pinned to the current public UI revision.',
        'Historical notes and prior validation results do not qualify this application build.', '',
        'LICENSE', '='*72,attribution.origin_label('LICENSE.txt'),texts['LICENSE.txt'].rstrip()]
    parts.extend(['','='*72,'AndroidX Material Rounded icon copyright notice',icon_source,'',icon_notice])
    for name in sorted(records.keys()-{'LICENSE.txt'}):
        parts.extend(['','='*72,name,attribution.origin_label(name),'SHA-256: '+records[name],'',texts[name].rstrip()])
    return ('\n'.join(parts)+'\n').encode('utf-8')

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source',type=Path,required=True)
    parser.add_argument('--pin',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--check',action='store_true')
    args=parser.parse_args()
    result=generate(args.source,args.pin.read_bytes())
    if args.check:
        if not args.output.is_file() or args.output.read_bytes()!=result:
            raise SystemExit('Native UI notices are stale; regenerate from the same exact source and pin')
    else:
        args.output.parent.mkdir(parents=True,exist_ok=True)
        args.output.write_bytes(result)
    print(json.dumps(dict(file=str(args.output),bytes=len(result),sha256=hashlib.sha256(result).hexdigest(),checked=args.check)))

if __name__=='__main__':main()
