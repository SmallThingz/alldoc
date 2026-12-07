"""Host controls of the actual Gradle shared-library/staging validator.

JAVA_HOME=... GRADLE_HOME=... python3 android_app_library.py
Synthetic ELF bytes are not a linked app, Android package or runtime evidence.
"""
import hashlib
import os
from pathlib import Path
import struct
import subprocess
import tempfile


def main():
    source = (Path(__file__).resolve().parents[1] / 'android/build.gradle').read_text()
    def actual(name, end):
        start = 'final class ' + name + ' {'
        assert source.count(start) == 1
        return source[source.index(start):source.index(end, source.index(start))]
    classes = actual('AppLibraryInput', '\nfinal class NativeUiBridgeInput')
    classes += actual('StockAdapterInputs', '\nStockAdapterInputs.verify')
    # Source linkage control, distinct from executing the Android staging task.
    assert 'def original = AppLibraryInput.verify(source)' in source
    assert "new File(destination, 'arm64-v8a/liballdoc_app.so')" in source
    assert 'AppLibraryInput.verifyStaged(staged, original)' in source
    assert 'StockAdapterInputs.verifyLibrary(staged, saf, pdf)' in source
    data = bytearray(512)
    data[:7] = b'\x7fELF\x02\x01\x01'
    struct.pack_into('<HHIQQQIHHHHHH', data, 16, 3, 183, 1, 0, 64, 0, 0, 64, 56, 3, 0, 0, 0)
    struct.pack_into('<IIQQQQQQ', data, 64, 1, 5, 0, 0, 0, 512, 512, 16384)
    struct.pack_into('<IIQQQQQQ', data, 120, 2, 6, 384, 384, 0, 32, 32, 8)
    struct.pack_into('<IIQQQQQQ', data, 176, 0x6474e551, 6, 0, 0, 0, 0, 0, 16)
    struct.pack_into('<QQQQ', data, 384, 0x6ffffffb, 1, 0, 0)
    cases = {}
    def mutate(name, offset, fmt, value):
        changed = bytearray(data)
        struct.pack_into(fmt, changed, offset, value)
        cases[name] = changed
    cases['truncated'] = data[:60]
    for name, offset, fmt, value in [
        ('wrong-magic', 0, '<I', 0), ('elf32', 4, 'B', 1), ('big-endian', 5, 'B', 2),
        ('wrong-version', 20, '<I', 2), ('x86', 18, '<H', 62), ('executable', 16, '<H', 2),
        ('entrypoint', 24, '<Q', 256), ('header-size', 52, '<H', 0),
        ('overflow-phoff', 32, '<Q', 0xffffffffffffffff), ('phoff-inside-header', 32, '<Q', 8),
        ('ph-count', 56, '<H', 65535), ('ph-size', 54, '<H', 48), ('no-ph', 56, '<H', 0),
        ('segment-overflow', 72, '<Q', 0xffffffffffffffff), ('segment-truncated', 96, '<Q', 513),
        ('file-larger-than-memory', 104, '<Q', 511), ('unaligned', 112, '<Q', 4096),
        ('nonpower-alignment', 112, '<Q', 24576), ('address-mismatch', 80, '<Q', 1),
        ('write-execute', 68, '<I', 7), ('executable-stack', 180, '<I', 7),
        ('interpreter', 176, '<I', 3), ('pie-flag', 392, '<Q', 0x08000000),
        ('dynamic-no-null', 400, '<Q', 1), ('dynamic-length', 152, '<Q', 17),
        ('no-dynamic', 120, '<I', 4), ('duplicate-dynamic', 176, '<I', 2),
        ('no-load', 64, '<I', 4),
        ('zero-file-backed-load', 96, '<Q', 0),
        ('dynamic-address-mismatch', 136, '<Q', 385),
        ('dynamic-outside-load', 96, '<Q', 384),
        ('virtual-range-overflow', 80, '<Q', 0x7fffffffffff0000),
    ]: mutate(name, offset, fmt, value)
    # Keep alignment valid: this case isolates virtual-address overflow.
    struct.pack_into('<Q', cases['virtual-range-overflow'], 104, 0x20000)
    struct.pack_into('<Q', cases['virtual-range-overflow'], 136, 0x7fffffffffff0000 + 384)
    with tempfile.TemporaryDirectory(prefix='alldoc-library-') as tmp:
        work = Path(tmp)
        for name, value in cases.items(): (work / (name + '.so')).write_bytes(value)
        original = work / 'liballdoc_app.so'
        original.write_bytes(data)
        (work / 'staged.so').write_bytes(data)
        changed = bytearray(data); changed[500] ^= 1
        (work / 'changed.so').write_bytes(changed)
        for name, marker in [('owned', 'owned-pdf-input'), ('resumed', 'document-activity.resumed')]:
            (work / (name + '.so')).write_bytes(data + b'\0alldoc.require.' + marker.encode() + b'.v1\0')
        script = work / 'check.groovy'
        script.write_text('import org.gradle.api.GradleException\n' + classes + r'''
int count = 0
def pass = { name, Closure check -> check(); println('PASS ' + name); count++ }
def refuse = { name, Closure check ->
    boolean rejected = false
    try { check() } catch (GradleException expected) { rejected = true }
    assert rejected: 'accepted ' + name
    println('PASS rejected ' + name); count++
}
def dir = new File(args[0])
def original = AppLibraryInput.verify(new File(dir, 'liballdoc_app.so'))
pass('ARM64 shared fixture') { assert original == [bytes: 512L, sha256: args[1]] }
pass('exact staged copy') { AppLibraryInput.verifyStaged(new File(dir, 'staged.so'), original) }
args.drop(2).each { name -> refuse(name) { AppLibraryInput.verify(new File(dir, name + '.so')) } }
refuse('missing') { AppLibraryInput.verify(new File(dir, 'missing.so')) }
refuse('changed same-size staged copy') { AppLibraryInput.verifyStaged(new File(dir, 'changed.so'), original) }
['owned', 'resumed'].each { name ->
    pass(name + ' fixture has shared-library shape') { AppLibraryInput.verify(new File(dir, name + '.so')) }
    refuse(name + ' marker still cannot package') {
        StockAdapterInputs.verifyLibrary(new File(dir, name + '.so'), null, null)
    }
}
assert count == args.size() - 2 + 8
println("PASS ${count} actual Gradle ELF/content controls; source linkage checked, no APK/staging-task/runtime evidence")
''')
        subprocess.run([str(Path(os.environ['JAVA_HOME'])/'bin/java'), '-cp',
                        str(Path(os.environ['GRADLE_HOME'])/'lib/*'), 'groovy.ui.GroovyMain',
                        str(script), str(work), hashlib.sha256(data).hexdigest(), *cases], check=True)


if __name__ == '__main__':
    main()
