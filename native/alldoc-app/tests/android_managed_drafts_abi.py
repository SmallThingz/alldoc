#!/usr/bin/env python3
"""Verify emitted preparation JNI ABI; not a full app/R8/Android execution test."""
import argparse
import re
import subprocess
from pathlib import Path
from android_managed_editor_abi import methods

WINDOW = 'app.smallthingz.alldoc.ui.DocumentEditWindow'
PREPARED = WINDOW + '$PreparedDrafts'

def verify(source, mount, compiled, keep):
    expected = {'window': 1, 'prepared': 4}
    for owner, count in expected.items():
        declarations = re.findall(r'env\.get_method_id\(&?'+owner+r', jni_str!\("([^"]+)"\),\s*'
                                  r'jni_sig!\("([^"]+)"\)\)', source)
        assert len(declarations) == count, (owner, 'review inventory')
        for name, signature in declarations:
            tokens = set(compiled[owner].get((name, signature), '').split())
            assert 'public' in tokens and 'static' not in tokens, (owner, name, signature)
            if name == 'close':
                continue  # existing close_owned owns ()V cleanup
            calls = mount if name == 'mount' else source
            assert calls.count('jni_str!("'+name+'")') >= (1 if name == 'mount' else 2)
            assert calls.count('jni_sig!("'+signature+'")') >= (1 if name == 'mount' else 2)
    assert '-keep class '+PREPARED+' { *; }' in keep


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--javap', required=True)
    p.add_argument('--classpath', required=True)
    p.add_argument('--source', type=Path, required=True)
    p.add_argument('--keep', type=Path, required=True)
    a = p.parse_args()
    compiled = {k: methods(subprocess.check_output([a.javap, '-p', '-s', '-classpath', a.classpath, n], text=True))
                for k, n in [('window', WINDOW), ('prepared', PREPARED)]}
    source = a.source.read_text(); mount = a.source.with_name('mount.rs').read_text(); keep = a.keep.read_text()
    verify(source, mount, compiled, keep)
    negatives = [
        (source.replace('jni_str!("prepareDrafts")', 'jni_str!("prepareOtherDrafts")'), mount, compiled, keep),
        (source.replace('Ljava/util/function/LongPredicate;', 'Ljava/util/function/IntPredicate;'), mount, compiled, keep),
        (source, mount.replace('Ljava/util/function/LongPredicate;', 'Ljava/util/function/IntPredicate;'), compiled, keep),
        (source, mount, compiled, keep.replace('-keep class '+PREPARED+' { *; }', '')),
    ]
    broken = {k: dict(v) for k, v in compiled.items()}
    broken['prepared'][('start', '()V')] = 'public static void start();'
    negatives.append((source, mount, broken, keep))
    for bad in negatives:
        try: verify(*bad)
        except AssertionError: pass
        else: raise AssertionError('mismatched preparation ABI accepted')
    print('PASS five emitted preparation bindings and five mismatch/keep controls')
    print('Scope: JNI names/descriptors only; no full Shell, R8, mounted editor or Android execution.')

if __name__ == '__main__':
    main()
