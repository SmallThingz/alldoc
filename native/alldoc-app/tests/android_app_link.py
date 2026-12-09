"""Actual Groovy gate and Gradle staging-method host controls.

Synthetic ELF/receipt inputs, no Cargo/NDK/AGP/APK/device. Only the closed bridge
artifact gate is stubbed for the isolated Task controls; its production class is
unchanged. Gradle supplies the real FileSystemOperations sync implementation.
"""
import copy
import hashlib
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile


def encoded(value):
    return (json.dumps(value, sort_keys=True, indent=2) + '\n').encode()


def fingerprint(value):
    return {'bytes': len(value), 'sha256': hashlib.sha256(value).hexdigest()}


def main():
    app = Path(__file__).resolve().parents[1]
    source = (app / 'android/build.gradle').read_text()
    def actual(start, end):
        assert source.count(start) == 1
        return source[source.index(start):source.index(end, source.index(start))]
    classes = actual('final class AppLibraryInput {', '\nfinal class NativeUiBridgeInput')
    classes += actual('final class StockAdapterInputs {', '\nStockAdapterInputs.verify')
    task = actual('abstract class StageAppLibrary extends DefaultTask {', '\nandroid {')
    for call in ['getLinkReceipt().fileValue(appReceipt)', 'getPreparedSources().fileValue(preparedSourceReceipt)',
                 'getUpstreamInputs().fileValue(selectedUpstreamInputs)', 'getAppRevision().set(selectedAppRevision)']:
        assert call in source
    assert task.index('AppLinkInput.verify(') < task.index('fileSystem.sync') < task.index('AppLinkInput.verifyUnchanged(')
    config = json.loads((app / 'upstream.json').read_bytes())
    revision = 'a' * 40  # Fixture selection, not an actual built revision.
    libraries = []
    for key, patches, path in [('core', 'patches', 'third_party/native-ui-rust'),
                                ('components', 'components_patches', 'third_party/native-ui-components')]:
        series = config[patches]
        libraries.append({'path': path, 'patched_tree': series[-1]['tree'] if series else config[key]['tree'],
                          'patches': [s['sha256'] for s in series]})
    prepared = {'app': revision, 'core': config['core'], 'components': config['components'], 'libraries': libraries,
                'manifest_sha256': fingerprint(b'fixture manifest')['sha256'],
                'lock_sha256': fingerprint(b'fixture lock')['sha256']}
    data = bytearray(512)
    data[:7] = b'\x7fELF\x02\x01\x01'
    struct.pack_into('<HHIQQQIHHHHHH', data, 16, 3, 183, 1, 0, 64, 0, 0, 64, 56, 3, 0, 0, 0)
    struct.pack_into('<IIQQQQQQ', data, 64, 1, 5, 0, 0, 0, 512, 512, 16384)
    struct.pack_into('<IIQQQQQQ', data, 120, 2, 6, 384, 384, 0, 32, 32, 8)
    struct.pack_into('<IIQQQQQQ', data, 176, 0x6474e551, 6, 0, 0, 0, 0, 0, 16)
    link = {'schema': 1, 'abi': 'arm64-v8a', 'binary': fingerprint(data), 'features': [],
            'inputs': {'app': revision, 'app_tree': 'b' * 40, 'content_sha256': 'c' * 64,
                       'preparation': fingerprint(encoded(prepared)), 'manifest': fingerprint(b'fixture manifest'),
                       'lock': fingerprint(b'fixture lock'),
                       'libraries': [dict(item, content_sha256='d' * 64) for item in libraries]},
            'scope': 'synthetic host control only; not a build receipt'}
    with tempfile.TemporaryDirectory(prefix='alldoc-app-link-') as tmp:
        work = Path(tmp)
        for name, value in [('link.json', link), ('prepared.json', prepared), ('upstream.json', config)]:
            (work / name).write_bytes(encoded(value))
        (work / 'liballdoc_app.so').write_bytes(data)
        cases = {}
        def change(name, path, value):
            bad = copy.deepcopy(link); target = bad
            for part in path[:-1]: target = target[part]
            target[path[-1]] = value
            cases[name] = encoded(bad)
        for name, path, value in [
            ('foreign-launcher', ['managed_activity'], {}), ('schema', ['schema'], 2), ('abi', ['abi'], 'x86_64'), ('app', ['inputs', 'app'], 'e' * 40),
            ('binary-hash', ['binary', 'sha256'], 'f' * 64), ('binary-size', ['binary', 'bytes'], 513),
            ('preparation-hash', ['inputs', 'preparation', 'sha256'], 'f' * 64),
            ('preparation-size', ['inputs', 'preparation', 'bytes'], 0),
            ('manifest', ['inputs', 'manifest', 'sha256'], '0' * 64), ('lock', ['inputs', 'lock', 'sha256'], '0' * 64),
            ('app-tree', ['inputs', 'app_tree'], ''), ('content-hash', ['inputs', 'content_sha256'], None),
            ('negative-size', ['inputs', 'manifest', 'bytes'], -1), ('missing-library', ['inputs', 'libraries'], []),
            ('duplicate-library', ['inputs', 'libraries'], [link['inputs']['libraries'][0]] * 2),
            ('core-tree', ['inputs', 'libraries', 0, 'patched_tree'], '0' * 40),
            ('sdk-tree', ['inputs', 'libraries', 1, 'patched_tree'], '0' * 40),
            ('patch-order', ['inputs', 'libraries', 1, 'patches'], list(reversed(libraries[1]['patches']))),
            ('library-content', ['inputs', 'libraries', 0, 'content_sha256'], 'short'),
            ('duplicate-feature', ['features'], ['external-document-picker'] * 2),
            ('unknown-feature', ['features'], ['terminal']), ('owned-feature', ['features'], ['external-pdf-owned-input']),
            ('missing-picker', ['features'], ['external-pdf-reader']),
            ('missing-pdf', ['features'], ['external-document-picker', 'external-pdf-page']),
            ('missing-page', ['features'], ['external-document-picker', 'external-pdf-reader', 'external-pdf-zoom']),
            ('wrong-feature-kind', ['features'], 'external-document-picker'),
            ('feature-without-marker', ['features'], ['external-document-picker']), ('wrong-input-kind', ['inputs'], []),
        ]: change(name, path, value)
        cases.update({'not-json': b'{', 'not-object': b'[]', 'invalid-utf8': b'{"key":"\xff"}',
                      'oversized': b' ' * (1024 * 1024 + 1)})
        for name, raw in cases.items(): (work / (name + '.json')).write_bytes(raw)
        script = work / 'check.groovy'
        script.write_text('''import org.gradle.api.*
import org.gradle.api.tasks.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import javax.inject.Inject
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
''' + classes + '''
// Test boundary only; production NativeUiBridgeInput is unchanged.
final class NativeUiBridgeInput {
    static void verify(File jar, File rules) {
        assert jar.text == 'fixture bridge'; assert rules.text == 'fixture rules'
    }
}
''' + task + r'''
abstract class ObservedStage extends StageAppLibrary {
    FileSystemOperations operations
    @Override FileSystemOperations getFileSystem() { operations }
}
def dir = new File(args[0]), revision = args[1]
def link = new File(dir, 'link.json'), prepared = new File(dir, 'prepared.json'), upstream = new File(dir, 'upstream.json')
def library = new File(dir, 'liballdoc_app.so')
def binary = AppLibraryInput.verify(library)
int count = 0
def pass = { String name, Closure check -> check(); println('PASS ' + name); count++ }
def refuse = { String name, Closure check ->
    boolean denied = false
    try { check() } catch (GradleException expected) { denied = true }
    assert denied: 'accepted ' + name
    println('PASS rejected ' + name); count++
}
def verify = { File receipt = link, Set markers = [] as Set ->
    AppLinkInput.verify(receipt, prepared, upstream, revision, binary, markers)
}
refuse('ordinary library in the managed launcher') {
    AppLinkInput.verify(link, prepared, upstream, revision, binary, [] as Set, true)
}
def binding = verify()
pass('same library selected revision preparation and graph') { assert binding.binary == binary && binding.app == revision }
args.drop(2).each { name -> refuse(name) { verify(new File(dir, name + '.json')) } }
refuse('missing receipt') { verify(new File(dir, 'absent.json')) }
refuse('marker not declared') { verify(link, ['saf'] as Set) }
refuse('owned marker remains unsupported') { verify(link, ['ownedPdf'] as Set) }
refuse('resumed marker remains unsupported') { verify(link, ['resumedDocument'] as Set) }
refuse('caller chose another revision') { AppLinkInput.verify(link, prepared, upstream, 'e' * 40, binary, [] as Set) }
byte[] originalLink = link.bytes, originalPrepared = prepared.bytes, originalUpstream = upstream.bytes
try {
    def data = new JsonSlurper().parse(link)
    data.features = ['external-document-picker', 'external-pdf-reader']
    link.text = JsonOutput.toJson(data)
    pass('picker/PDF feature and marker profile') { verify(link, ['saf', 'pdf'] as Set) }
    refuse('metadata receipt with raster marker') { verify(link, ['saf', 'pdf', 'pdfPage'] as Set) }
    data.features += 'external-pdf-page'; data.features.sort()
    link.text = JsonOutput.toJson(data)
    pass('Fit-only feature profile') { verify(link, ['saf', 'pdf', 'pdfPage'] as Set) }
    refuse('Fit-only receipt with zoom marker') { verify(link, ['saf', 'pdf', 'pdfPage', 'pdfZoom'] as Set) }
    data.features += 'external-pdf-zoom'; data.features.sort()
    link.text = JsonOutput.toJson(data)
    refuse('raster receipt with metadata-only markers') { verify(link, ['saf', 'pdf'] as Set) }
    refuse('zoom receipt with Fit-only markers') { verify(link, ['saf', 'pdf', 'pdfPage'] as Set) }
    pass('page/zoom transitive feature profile') { verify(link, ['saf', 'pdf', 'pdfPage', 'pdfZoom'] as Set) }
    data = new JsonSlurper().parseText(new String(originalLink, 'UTF-8'))
    data.scope = 'same link facts but different file'
    link.text = JsonOutput.toJson(data)
    pass('changed receipt alone remains individually well-formed') { verify() }
    refuse('receipt replacement during staging') { AppLinkInput.verifyUnchanged(link, prepared, upstream, revision, binary, [] as Set, binding) }
    link.bytes = originalLink
    prepared.text = '{}'
    refuse('changed preparation') { verify() }
    prepared.bytes = originalPrepared
    def foreign = new JsonSlurper().parse(prepared); foreign.libraries[1].patched_tree = '0' * 40
    prepared.text = JsonOutput.toJson(foreign)
    def paired = new JsonSlurper().parseText(new String(originalLink, 'UTF-8'))
    paired.inputs.preparation = [bytes: prepared.length(), sha256:
        java.security.MessageDigest.getInstance('SHA-256').digest(prepared.bytes).encodeHex().toString()]
    link.text = JsonOutput.toJson(paired)
    refuse('self-consistent receipt for foreign prepared graph') { verify() }
    link.bytes = originalLink; prepared.bytes = originalPrepared
    def wrong = new JsonSlurper().parse(upstream); wrong.core.revision = '0' * 40
    upstream.text = JsonOutput.toJson(wrong)
    refuse('different selected upstream') { verify() }
} finally { link.bytes = originalLink; prepared.bytes = originalPrepared; upstream.bytes = originalUpstream }

// Actual Task method + Gradle sync, without AGP/daemon/linker/device.
def project = org.gradle.testfixtures.ProjectBuilder.builder().withProjectDir(new File(dir, 'project'))
    .withGradleUserHomeDir(new File(dir, 'gradle-home')).build()
try {
    def stage = project.tasks.create('controlledStage', ObservedStage)
    def originalOperations = project.services.get(FileSystemOperations)
    int syncCalls = 0
    Closure afterSync = {}
    stage.operations = java.lang.reflect.Proxy.newProxyInstance(FileSystemOperations.classLoader,
        [FileSystemOperations] as Class[], { proxy, method, arguments ->
            def result = method.invoke(originalOperations, arguments)
            if (method.name == 'sync') { syncCalls++; afterSync() }
            result
        } as java.lang.reflect.InvocationHandler)
    def bridge = new File(dir, 'fixture.jar'); bridge.text = 'fixture bridge'
    def rules = new File(dir, 'fixture.pro'); rules.text = 'fixture rules'
    stage.library.fileValue(library); stage.linkReceipt.fileValue(link)
    stage.preparedSources.fileValue(prepared); stage.upstreamInputs.fileValue(upstream)
    stage.appRevision.set(revision); stage.bridgeJar.fileValue(bridge); stage.bridgeRules.fileValue(rules)
    def output = new File(dir, 'staged'); output.mkdirs(); stage.outputDirectory.fileValue(output)
    def previous = new File(output, 'existing'); previous.text = 'prior output'
    stage.linkReceipt.fileValue(new File(dir, 'binary-hash.json'))
    refuse('task refuses receipt before sync') { stage.stage() }
    pass('previous output preserved on preflight refusal') { assert syncCalls == 0 && previous.text == 'prior output' }
    stage.linkReceipt.fileValue(link)
    pass('task syncs exact library with matching binding') {
        stage.stage(); assert syncCalls == 1
        AppLibraryInput.verifyStaged(new File(output, 'arm64-v8a/liballdoc_app.so'), binary)
        assert !previous.exists()
    }
    afterSync = {
        def changed = new JsonSlurper().parse(link); changed.scope = 'changed after real sync'
        link.text = JsonOutput.toJson(changed)
    }
    refuse('task rechecks receipt after real sync') { stage.stage() }
    link.bytes = originalLink
    afterSync = {
        def changed = new File(output, 'arm64-v8a/liballdoc_app.so')
        byte[] bytes = changed.bytes; bytes[500] ^= 1; changed.bytes = bytes
    }
    refuse('task rejects changed staged bytes') { stage.stage() }
    pass('source and original metadata remain unchanged') {
        assert AppLibraryInput.verify(library) == binary
        assert link.bytes == originalLink && prepared.bytes == originalPrepared && upstream.bytes == originalUpstream
    }
} finally { org.gradle.testfixtures.internal.ProjectBuilderImpl.stop(project) }
assert count == args.size() - 2 + 25
println("PASS ${count} host app-link/staging-method controls; synthetic artifacts and stubbed bridge gate, no Android acceptance")
''')
        gradle = Path(os.environ['GRADLE_HOME'])
        subprocess.run([str(Path(os.environ['JAVA_HOME']) / 'bin/java'), '-Xmx128m',
                        '--add-opens=java.base/java.lang=ALL-UNNAMED', '-Djava.io.tmpdir=' + str(work),
                        '-cp', str(gradle / 'lib/*') + os.pathsep + str(gradle / 'lib/plugins/*'),
                        'groovy.ui.GroovyMain', str(script), str(work), revision, *cases], check=True)


if __name__ == '__main__':
    main()
