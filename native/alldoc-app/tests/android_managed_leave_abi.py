#!/usr/bin/env python3
"""Check emitted app Mount/LeaveTicket/DecisionReply JNI ABI, not Android execution."""
import argparse
from pathlib import Path
import re
import subprocess
from android_managed_editor_abi import methods

PREFIX = 'app.smallthingz.alldoc.ui.'
TYPES = {'window': PREFIX+'DocumentEditWindow', 'mount': PREFIX+'DocumentEditWindow$Mount',
         'ticket': PREFIX+'DocumentEditWindow$Mount$LeaveTicket',
         'class': PREFIX+'DocumentLeaveCallbacks', 'back_class': PREFIX+'DocumentBackCallbacks',
         'reply': 'io.smallthingz.nativeui.DocumentActivity$DecisionReply'}


def pairs(source, receiver):
    return re.findall(r'env\.get_method_id\(&?'+receiver+r', jni_str!\("([^"]+)"\),\s*'
                      r'jni_sig!\("([^"]+)"\)\)', source)


def verify(mount, callbacks, compiled, keep, back_callbacks):
    expected = {'window': 2, 'mount': 4, 'ticket': 5, 'class': 3, 'reply': 1}
    for owner, count in expected.items():
        source = mount if owner in ('window', 'mount', 'ticket') else callbacks
        declarations = pairs(source, owner)
        assert len(declarations) == count, (owner, 'review changed ABI inventory')
        for name, signature in declarations:
            key = (TYPES[owner] if name == '<init>' else name, signature)
            value = compiled[owner].get(key, '')
            assert value, (owner, key)
            if owner != 'class' or name == '<init>':
                assert 'public' in value.split() and 'static' not in value.split(), (owner, key)
    native = re.findall(r'NativeMethod::from_raw_parts\(jni_str!\("([^"]+)"\),\s*'
                        r'jni_str!\("([^"]+)"\)', callbacks)
    assert len(native) == 2
    for key in native:
        tokens = set(compiled['class'].get(key, '').split())
        assert {'private', 'native'} <= tokens and 'static' not in tokens, key
    fields = re.findall(r'env\.get_field_id\(&class, jni_str!\("([^"]+)"\),\s*'
                        r'jni_sig!\("([^"]+)"\)\)', callbacks)
    assert len(fields) == 1 and fields[0][1] == 'J'
    field = compiled['class'].get(fields[0], '')
    assert 'private long ' in field and 'static' not in field.split()
    assert 'public ' in compiled['class'].get(('accept', '(Ljava/lang/Boolean;)V'), '')
    assert 'public ' in compiled['class'].get(('getAsBoolean', '()Z'), '')
    assert 'env.is_instance_of(reply, &*self.reply)?' in callbacks
    assert '-keep class '+TYPES['class']+' { *; }' in keep
    # The Back endpoint consumes a Kotlin-issued long token, not a Boolean approval.
    declarations = pairs(back_callbacks, 'class')
    assert len(declarations) == 3
    for name, signature in declarations:
        key = (TYPES['back_class'] if name == '<init>' else name, signature)
        assert key in compiled['back_class'], ('back', key)
    native = re.findall(r'NativeMethod::from_raw_parts\(jni_str!\("([^"]+)"\),\s*'
                        r'jni_str!\("([^"]+)"\)', back_callbacks)
    assert set(native) == {('current', '()Z'), ('publish', '(J)Z')}
    for key in native:
        tokens = set(compiled['back_class'].get(key, '').split())
        assert {'private', 'native'} <= tokens and 'static' not in tokens, key
    fields = re.findall(r'env\.get_field_id\(&class, jni_str!\("([^"]+)"\),\s*'
                        r'jni_sig!\("([^"]+)"\)\)', back_callbacks)
    assert fields == [('state', 'J')]
    assert 'private long ' in compiled['back_class'].get(fields[0], '')
    assert 'public ' in compiled['back_class'].get(('test', '(J)Z'), '')
    assert 'public ' in compiled['back_class'].get(('getAsBoolean', '()Z'), '')
    assert '-keep class '+TYPES['back_class']+' { *; }' in keep
    # Guard validation and calls must use the same exact signatures.
    for owner in ('window', 'mount', 'ticket'):
        for name, signature in pairs(mount, owner):
            if name == 'close':
                continue  # shared close_owned uses ()V; existing cleanup ABI remains checked
            assert mount.count('jni_str!("'+name+'")') >= 2, (owner, 'unbound call', name)
            assert mount.count('jni_sig!("'+signature+'")') >= 2, (owner, 'wrong call descriptor', name)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--javap', required=True)
    p.add_argument('--classpath', required=True)
    p.add_argument('--source', type=Path, required=True)
    p.add_argument('--keep', type=Path, required=True)
    a = p.parse_args()
    compiled = {key: methods(subprocess.check_output([a.javap, '-p', '-s', '-classpath', a.classpath, name], text=True))
                for key, name in TYPES.items()}
    source = a.source.read_text()
    callbacks = a.source.with_name('leave_callbacks.rs').read_text()
    keep = a.keep.read_text()
    back_callbacks = a.source.with_name('back_callbacks.rs').read_text()
    verify(source, callbacks, compiled, keep, back_callbacks)
    for changed in [source.replace('jni_str!("canMount")', 'jni_str!("isReady")'),
                    source.replace('jni_sig!("(Landroid/widget/FrameLayout;)Z")', 'jni_sig!("(Landroid/view/View;)Z")'),
                    source.replace('jni_str!("consume")', 'jni_str!("consumed")')]:
        try: verify(changed, callbacks, compiled, keep, back_callbacks)
        except AssertionError: pass
        else: raise AssertionError('mismatched actual mount/ticket binding was accepted')
    for field in ['state', 'complete']:
        changed = callbacks.replace('jni_str!("'+field+'")', 'jni_str!("retired_'+field+'")')
        try: verify(source, changed, compiled, keep, back_callbacks)
        except AssertionError: pass
        else: raise AssertionError('mismatched callback binding was accepted')
    for bad in ['public native void complete(boolean);', 'private static native void complete(boolean);']:
        changed = {key: dict(value) for key, value in compiled.items()}
        changed['class'][('complete', '(Z)V')] = bad
        try: verify(source, callbacks, changed, keep, back_callbacks)
        except AssertionError: pass
        else: raise AssertionError('mismatched callback qualifiers were accepted')
    for bad_source, bad_keep in [
        (back_callbacks.replace('(J)Z', '(I)Z'), keep),
        (back_callbacks.replace('jni_str!("state")', 'jni_str!("stale")'), keep),
        (back_callbacks, keep.replace('-keep class '+TYPES['back_class']+' { *; }', '')),
    ]:
        try: verify(source, callbacks, compiled, bad_keep, bad_source)
        except AssertionError: pass
        else: raise AssertionError('mismatched Back token/owner/keep binding was accepted')
    # The current diagnostic endpoint is notice-only on the existing consumed ticket.
    for bad in ['(J)Z', '(I)V']:
        changed = source.replace('jni_sig!("(I)Z")', 'jni_sig!("'+bad+'")')
        try: verify(changed, callbacks, compiled, keep, back_callbacks)
        except AssertionError: pass
        else: raise AssertionError('mismatched admission failure ABI was accepted')
    changed = {key: dict(value) for key, value in compiled.items()}
    changed['ticket'][('reportAdmissionFailure', '(I)Z')] = 'public static boolean reportAdmissionFailure(int);'
    try: verify(source, callbacks, changed, keep, back_callbacks)
    except AssertionError: pass
    else: raise AssertionError('static admission failure endpoint was accepted')
    print('PASS current emitted mount/ticket/leave/Back/reply JNI ABI; three new admission mismatch controls plus ten existing controls')
    print('Scope: no linked native methods, R8, mounted Android editor, checkpoint or provider execution.')


if __name__ == '__main__':
    main()
