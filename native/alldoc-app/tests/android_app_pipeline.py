"""Actual build-helper receipt -> actual Gradle Task, with simulated link inputs.

The source/tool preconditions and Cargo producer are controlled test boundaries.
No Cargo/rustc/NDK/AGP or Android is run. Synthetic receipts/artifacts are deleted
with the temporary directory, not retained as evidence of a successful app link.
"""
import contextlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from unittest.mock import patch

APP = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(APP.parent))
import app_build_receipt as producer
from test_verify_elf import shared_elf, shared_refusals


def encoded(value):
    return (json.dumps(value, sort_keys=True, indent=2) + '\n').encode()


def main():
    source = (APP / 'android/build.gradle').read_text()
    def actual(start, end):
        assert source.count(start) == 1
        return source[source.index(start):source.index(end, source.index(start))]
    classes = actual('final class AppLibraryInput {', '\nfinal class NativeUiBridgeInput')
    classes += actual('final class StockAdapterInputs {', '\nStockAdapterInputs.verify')
    task = actual('abstract class StageAppLibrary extends DefaultTask {', '\nandroid {')
    with tempfile.TemporaryDirectory(prefix='alldoc-app-pipeline-') as tmp:
        root = Path(tmp); prepared = root / 'prepared'; prepared.mkdir()
        repo = root / 'controlled-source'; repo.mkdir()
        manifest = prepared / producer.APP / 'Cargo.toml'; manifest.parent.mkdir(parents=True)
        manifest.write_text('[features]\n')
        lock = manifest.with_name('Cargo.lock'); lock.write_text('version=4\n')
        revision = 'a' * 40
        config = json.loads((APP / 'upstream.json').read_text())
        libraries = []
        for key, series, path in [('core', 'patches', 'third_party/native-ui-rust'),
                                  ('components', 'components_patches', 'third_party/native-ui-components')]:
            patches = config[series]
            libraries.append({'path': path, 'patched_tree': patches[-1]['tree'] if patches else config[key]['tree'],
                              'patches': [p['sha256'] for p in patches]})
        stamp = prepared / 'prepared-sources.json'
        stamp.write_bytes(encoded({'app': revision, 'core': config['core'], 'components': config['components'],
                                  'libraries': libraries, 'manifest_sha256': producer.identity(manifest)['sha256'],
                                  'lock_sha256': producer.identity(lock)['sha256']}))
        inputs = {'app': revision, 'app_tree': 'b' * 40, 'content_sha256': 'c' * 64,
                  'libraries': [dict(item, content_sha256='d' * 64) for item in libraries],
                  'manifest': producer.identity(manifest), 'lock': producer.identity(lock),
                  'preparation': producer.identity(stamp)}
        fixture = root / 'fixture.so'; fixture.write_bytes(shared_elf())
        # A real subprocess emits controlled Cargo-shaped observations. It does
        # not invoke Cargo or a compiler; the output is a structural fixture.
        fake = root / 'simulated-cargo'
        fake.write_text('#!' + sys.executable + '\n' + '''import json, os, pathlib, shutil, sys
out = pathlib.Path(os.environ['CARGO_TARGET_DIR']) / 'aarch64-linux-android/release/liballdoc_app.so'
out.parent.mkdir(parents=True)
shutil.copyfile(pathlib.Path(__file__).with_name('fixture.so'), out)
print(json.dumps({'reason':'compiler-artifact', 'manifest_path':sys.argv[sys.argv.index('--manifest-path')+1],
 'target':{'name':'alldoc_app','crate_types':['cdylib','rlib']},'profile':{'test':False},
 'features':[],'filenames':[str(out)],'fresh':False}))
print(json.dumps({'reason':'build-finished','success':True}))
''')
        fake.chmod(0o755)
        tools = {name: {'path': str(fake if name == 'cargo' else root / ('not-run-' + name)),
                        'version': 'controlled test boundary'} for name in ('cargo', 'rustc', 'linker')}
        output = root / 'output'
        with contextlib.chdir(prepared), patch.dict(producer.PREP, git=lambda _, _show, spec:
                (producer.ROOT / spec.split(':', 1)[1]).read_bytes()), \
                patch.object(producer, 'inputs', return_value=inputs), \
                patch.object(producer, 'tools', return_value=tools), \
                patch.object(producer, 'link_configuration', return_value={}):
            result = producer.build(repo, prepared, revision, output, [], os.environ, root / 'not-run-linker')
        assert json.loads((output / 'app-link.json').read_text()) == result
        assert result['binary'] == producer.identity(output / 'liballdoc_app.so')
        print('PASS actual helper serialized its simulated-link result', flush=True)
        (root / 'upstream.json').write_bytes(encoded(config))
        for name, data in shared_refusals().items():
            invalid = root / (name + '.so'); invalid.write_bytes(data)
            try:
                producer.verify_elf(invalid, 'arm64-v8a', executable=False)
            except RuntimeError:
                pass
            else:
                raise AssertionError('producer accepted ' + name)
        script = root / 'pipeline.groovy'
        script.write_text('''import org.gradle.api.*
import org.gradle.api.tasks.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import javax.inject.Inject
''' + classes + '''
// Only the artifact bridge gate is a host boundary; actual adapters and Task run.
final class NativeUiBridgeInput {
    static void verify(File jar, File rules) { assert jar.text == 'fixture'; assert rules.text == 'fixture' }
}
''' + task + r'''
def root = new File(args[0]), revision = args[1]
def project = org.gradle.testfixtures.ProjectBuilder.builder().withProjectDir(new File(root, 'project'))
    .withGradleUserHomeDir(new File(root, 'gradle-home')).build()
try {
    def stage = project.tasks.create('pipelineStage', StageAppLibrary)
    def bridge = new File(root, 'bridge.jar'); bridge.text = 'fixture'
    def rules = new File(root, 'rules.pro'); rules.text = 'fixture'
    def library = new File(root, 'output/liballdoc_app.so')
    stage.library.fileValue(library); stage.bridgeJar.fileValue(bridge); stage.bridgeRules.fileValue(rules)
    stage.linkReceipt.fileValue(new File(root, 'output/app-link.json'))
    stage.preparedSources.fileValue(new File(root, 'prepared/prepared-sources.json'))
    stage.upstreamInputs.fileValue(new File(root, 'upstream.json')); stage.appRevision.set(revision)
    def output = new File(root, 'staged'); stage.outputDirectory.fileValue(output)
    stage.stage()
    def copied = new File(output, 'arm64-v8a/liballdoc_app.so')
    assert copied.bytes == library.bytes
    println('PASS actual helper receipt reaches actual Gradle-injected task and sync')
    def refused = { String name, Closure call ->
        boolean rejected = false
        try { call() } catch (GradleException expected) { rejected = true }
        assert rejected: 'accepted ' + name
        println('PASS rejected ' + name)
    }
    stage.appRevision.set('e' * 40)
    refused('foreign selected revision') { stage.stage() }
    stage.appRevision.set(revision)
    byte[] previous = copied.bytes
    byte[] changed = library.bytes; changed[500] ^= 1; library.bytes = changed
    refused('library no longer matches helper result') { stage.stage() }
    assert copied.bytes == previous
    args.drop(2).each { name ->
        refused(name) { AppLibraryInput.verify(new File(root, name + '.so')) }
    }
    println('PASS ' + (args.size() - 2) + ' same invalid shared-library shapes refused by producer and stager')
} finally { org.gradle.testfixtures.internal.ProjectBuilderImpl.stop(project) }
''')
        gradle = Path(os.environ['GRADLE_HOME'])
        subprocess.run([str(Path(os.environ['JAVA_HOME']) / 'bin/java'), '-Xmx128m',
            '--add-opens=java.base/java.lang=ALL-UNNAMED', '-Djava.io.tmpdir=' + str(root),
            '-cp', str(gradle / 'lib/*') + os.pathsep + str(gradle / 'lib/plugins/*'),
            'groovy.ui.GroovyMain', str(script), str(root), revision, *shared_refusals()], check=True)
    print('PASS temporary simulated-link artifacts removed; no actual app link or Android acceptance')


if __name__ == '__main__':
    main()
