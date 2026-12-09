"""Exercise the actual Gradle input validators without applying Android plugins.

Usage: JAVA_HOME=... GRADLE_HOME=... python3 android_bridge.py CORE_BRIDGE_DIR SAF_JAR PDF_JAR [PREVIOUS_PDF_JAR]
This is a host artifact-pairing test, not a library link, APK, R8 or Android run.
"""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from zipfile import ZipFile


def main(args):
    if len(args) not in (3, 4):
        raise SystemExit(__doc__)
    bridge, saf, pdf = map(lambda p: Path(p).resolve(strict=True), args[:3])
    previous = Path(args[3]).resolve(strict=True) if len(args) == 4 else None
    root = Path(__file__).resolve().parents[1]
    source = (root / "android/build.gradle").read_text()
    def actual_class(name, end):
        marker = "final class " + name + " {"
        assert source.count(marker) == 1
        return source[source.index(marker):source.index(end, source.index(marker))]
    classes = actual_class("NativeUiBridgeInput", "\ndef bridgeOutput")
    classes += actual_class("StockAdapterInputs", "\nStockAdapterInputs.verify")
    with tempfile.TemporaryDirectory(prefix="alldoc-bridge-") as tmp:
        work = Path(tmp)
        jar, rules = bridge / "native-ui-android-bridge.jar", bridge / "consumer-rules.pro"
        with ZipFile(jar) as archive:
            entries = [(i.filename, archive.read(i)) for i in archive.infolist() if not i.is_dir()]
        classes_only = [(n, b) for n, b in entries if n.endswith(".class")]
        assert classes_only
        def variant(name, values):
            dest = work / name
            with ZipFile(dest, "x") as archive:
                for path, data in values:
                    archive.writestr(path, data)
            return dest
        # Reordering/ZIP metadata is explicitly outside the class-payload identity.
        variant("reordered.jar", list(reversed(entries)))
        victim = classes_only[0][0]
        variant("modified.jar", [(n, b[:-1] + bytes([b[-1] ^ 1]) if n == victim else b) for n, b in entries])
        variant("missing-class.jar", [(n, b) for n, b in entries if n != victim])
        variant("extra.jar", entries + [("unexpected.txt", b"not a class")])
        variant("duplicate.jar", entries + [classes_only[0]])
        variant("bad-manifest.jar", [(n, b + b"Class-Path: unreviewed.jar\r\n\r\n" if n == "META-INF/MANIFEST.MF" else b) for n, b in entries])
        (work / "bad-rules.pro").write_bytes(rules.read_bytes() + b"\n")
        (work / "bad-sdk.jar").write_bytes(b"not a supplied adapter")
        with ZipFile(pdf) as archive:
            pdf_entries = [(i.filename, archive.read(i)) for i in archive.infolist() if not i.is_dir()]
        pdf_rules = "META-INF/proguard/smallthingz-alldoc-pdf.pro"
        rule_bytes = dict(pdf_entries)[pdf_rules]
        assert b"createOwned()" in rule_bytes and b"openOwned(int)" in rule_bytes
        variant("missing-owned-keep.jar", [(n, b.replace(b"    int openOwned(int);\n", b"") if n == pdf_rules else b) for n, b in pdf_entries])
        assert (work / "missing-owned-keep.jar").read_bytes() != pdf.read_bytes()

        marker = lambda name: b"\0alldoc." + name + b".v1\0"
        saf_marker = marker(b"require.saf-document")
        pdf_marker = marker(b"capability.pdf-reader")
        resumed_marker = marker(b"require.document-activity.resumed")
        (work / "default.so").write_bytes(b"fixture: pairing scanner only")
        (work / "saf.so").write_bytes(b"x" * 65527 + saf_marker)
        (work / "pdf.so").write_bytes(saf_marker + pdf_marker)
        # Two valid capabilities in the first chunk must not hide a resumed marker
        # that crosses the second boundary. These files are scanner fixtures, not ELFs.
        (work / "resumed.so").write_bytes((saf_marker + pdf_marker).ljust(2 * 65536 - 7, b"x") + resumed_marker)
        (work / "owned-pdf.so").write_bytes((saf_marker + pdf_marker).ljust(2 * 65536 - 7, b"x") + marker(b"require.owned-pdf-input"))
        owned_page = (saf_marker + pdf_marker + resumed_marker + marker(b"capability.pdf-page")
                      + marker(b"require.owned-pdf-input"))
        (work / "managed-owned-page.so").write_bytes(owned_page)
        (work / "managed-owned-zoom.so").write_bytes(owned_page.ljust(65530, b"x") + marker(b"capability.pdf-zoom"))
        (work / "managed-owned-metadata.so").write_bytes(owned_page.replace(marker(b"capability.pdf-page"), b""))
        # The task-level controls below extract classes. Compile the full companion
        # script as well so errors in its Android packaging DSL are not missed.
        (work / "managed-editor.gradle").write_bytes((root / "android/managed-editor.gradle").read_bytes())
        program = '''import org.gradle.api.GradleException
''' + classes + r'''
int controls = 0
def pass = { String name, Closure run -> run(); println("PASS " + name); controls++ }
def refuse = { String name, Closure run ->
    boolean rejected = false
    try { run() } catch (GradleException expected) { rejected = true }
    assert rejected: "accepted invalid input: " + name
    println("PASS rejected " + name); controls++
}
def dir = new File(args[0]); def bridge = new File(args[1]); def rules = new File(args[2])
def saf = new File(args[3]); def pdf = new File(args[4])
pass('complete managed packaging script compiles with Gradle imports') {
    def imports = getClass().classLoader.getResource('default-imports.txt').getText('UTF-8')
    new GroovyClassLoader(getClass().classLoader).withCloseable { loader ->
        loader.parseClass(imports + '\n' + new File(dir, 'managed-editor.gradle').getText('UTF-8'), 'ManagedPackaging.groovy')
    }
}
pass('matching core') { NativeUiBridgeInput.verify(bridge, rules) }
pass('ZIP order is not class identity') { NativeUiBridgeInput.verify(new File(dir, 'reordered.jar'), rules) }
['modified.jar', 'missing-class.jar', 'extra.jar', 'duplicate.jar', 'bad-manifest.jar', 'absent.jar'].each { name ->
    refuse(name) { NativeUiBridgeInput.verify(new File(dir, name), rules) }
}
refuse('changed rules') { NativeUiBridgeInput.verify(bridge, new File(dir, 'bad-rules.pro')) }
pass('matching optional adapters') { StockAdapterInputs.verify(saf, pdf) }
pass('feature-off adapters') { StockAdapterInputs.verify(null, null) }
refuse('wrong SAF') { StockAdapterInputs.verify(new File(dir, 'bad-sdk.jar'), pdf) }
refuse('wrong PDF') { StockAdapterInputs.verify(saf, new File(dir, 'bad-sdk.jar')) }
refuse('missing owned-open keep rule') { StockAdapterInputs.verify(saf, new File(dir, 'missing-owned-keep.jar')) }
if (args.size() == 6) {
    refuse('previous valid PDF adapter') { StockAdapterInputs.verify(saf, new File(args[5])) }
}
pass('base library, no adapters') { StockAdapterInputs.verifyLibrary(new File(dir, 'default.so'), null, null) }
pass('SAF marker crosses read boundary') { StockAdapterInputs.verifyLibrary(new File(dir, 'saf.so'), saf, null) }
refuse('missing required SAF') { StockAdapterInputs.verifyLibrary(new File(dir, 'saf.so'), null, null) }
refuse('SAF on base library') { StockAdapterInputs.verifyLibrary(new File(dir, 'default.so'), saf, null) }
pass('PDF capability plus both adapters') { StockAdapterInputs.verifyLibrary(new File(dir, 'pdf.so'), saf, pdf) }
pass('PDF remains optional') { StockAdapterInputs.verifyLibrary(new File(dir, 'pdf.so'), saf, null) }
refuse('PDF jar without capability') { StockAdapterInputs.verifyLibrary(new File(dir, 'saf.so'), saf, pdf) }
refuse('PDF jar without SAF') { StockAdapterInputs.verifyLibrary(new File(dir, 'pdf.so'), null, pdf) }
refuse('late resumed marker cannot use stock launcher') {
    try { StockAdapterInputs.verifyLibrary(new File(dir, 'resumed.so'), saf, pdf) }
    catch (GradleException expected) {
        assert expected.message.contains('requires the resumed DocumentActivity'): expected.message
        throw expected
    }
}
refuse('late owned-PDF marker cannot omit producer package') {
    try { StockAdapterInputs.verifyLibrary(new File(dir, 'owned-pdf.so'), saf, pdf) }
    catch (GradleException expected) {
        assert expected.message.contains('requires the app-owned PDF producer'): expected.message
        throw expected
    }
}
pass('managed page and owned input markers require the paired adapters') {
    assert StockAdapterInputs.verifyLibrary(new File(dir, 'managed-owned-page.so'), saf, pdf, true) ==
        ['ownedPdf', 'pdf', 'pdfPage', 'saf', 'resumedDocument'] as Set
}
pass('zoom capability split across scanner reads') {
    assert StockAdapterInputs.verifyLibrary(new File(dir, 'managed-owned-zoom.so'), saf, pdf, true) ==
        ['ownedPdf', 'pdf', 'pdfPage', 'pdfZoom', 'saf', 'resumedDocument'] as Set
}
refuse('owned input without raster pages') { StockAdapterInputs.verifyLibrary(new File(dir, 'managed-owned-metadata.so'), saf, pdf, true) }
refuse('owned input without the managed PDF adapter') { StockAdapterInputs.verifyLibrary(new File(dir, 'managed-owned-page.so'), saf, null, true) }
assert controls == (args.size() == 6 ? 30 : 29)
println("PASS ${controls} actual Gradle validator controls; scanner fixtures are not ELF/link or Android runtime evidence")
'''
        script = work / "controls.groovy"
        script.write_text(program)
        java = Path(os.environ["JAVA_HOME"]) / "bin/java"
        gradle = Path(os.environ["GRADLE_HOME"]) / "lib"
        subprocess.run([str(java), "-cp", str(gradle / "*"), "groovy.ui.GroovyMain", str(script),
                        str(work), str(jar), str(rules), str(saf), str(pdf)] + ([str(previous)] if previous else []), check=True)


if __name__ == "__main__":
    main(sys.argv[1:])
