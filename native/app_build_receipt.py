"""Bind one successful Android app link to the pinned, prepared source view.

A build receipt is not a signature, artifact approval or runtime qualification.
Reuse the maintained source preparer and tool binding; never synthesize a result
from a same-name library left in a target cache.
"""
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import stat
import subprocess
import sys
import tomllib
from xml.etree import ElementTree as ET

from pdf_build_receipt import identity, tools, configuration
from verify_elf import verify_elf

ROOT = Path(__file__).resolve().parents[1]
PREP = runpy.run_path(str(ROOT / 'scripts/prepare-native-app'))
APP = PREP['APP']
TARGET = 'aarch64-linux-android'
FEATURES = {'external-document-picker', 'external-pdf-reader', 'external-pdf-page',
            'external-pdf-zoom', 'external-pdf-owned-input', 'managed-document-editor'}
FLAGS = '-C link-arg=-Wl,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384'


def tree(directory):
    """Read symlinked prepared leaves without ignoring hidden or extra inputs."""
    files, hashes = {}, {}
    def walk(folder, prefix, ancestors):
        st = folder.stat()
        key = (st.st_dev, st.st_ino)
        if key in ancestors:
            raise ValueError('cyclic prepared source link')
        for child in sorted(folder.iterdir()):
            name = prefix / child.name
            mode = child.stat().st_mode
            if stat.S_ISDIR(mode):
                walk(child, name, ancestors | {key})
            elif stat.S_ISREG(mode):
                data = child.read_bytes()
                files[name] = ('100755' if mode & stat.S_IXUSR else '100644', PREP['blob'](data))
                hashes[str(name)] = hashlib.sha256(data).hexdigest()
            else:
                raise ValueError(f'non-file prepared input: {name}')
    walk(Path(directory), Path(), set())
    return files, hashlib.sha256(json.dumps(hashes, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def inputs(repo, prepared, revision):
    """Verify bytes, not just the preparer's descriptive JSON or unchanged lock."""
    repo, prepared = Path(repo), Path(prepared)
    git = PREP['git']
    rev = git(repo, 'rev-parse', '--verify', revision + '^{commit}').strip().decode()
    stamp_path = prepared / 'prepared-sources.json'
    stamp = json.loads(stamp_path.read_text())
    config = json.loads(git(repo, 'show', f'{rev}:{APP}/upstream.json'))
    if stamp['app'] != rev or any(stamp[k] != config[k] for k in ('core', 'components')):
        raise ValueError('prepared app/upstream identity mismatch')
    expected = PREP['app_inputs'](repo, rev, owned_pdf='owned_pdf_sources' in stamp,
                                 managed_editor='managed_editor_sources' in stamp)
    source_manifest = git(repo, 'show', f'{rev}:{APP}/Cargo.toml')
    original_lock = git(repo, 'show', f'{rev}:{APP}/Cargo.lock')
    manifest, lock = prepared / APP / 'Cargo.toml', prepared / APP / 'Cargo.lock'
    if manifest.read_bytes() != PREP['manifest_variant'](source_manifest, config):
        raise ValueError('prepared manifest mismatch')
    PREP['verify_lock'](original_lock, lock.read_bytes(), config)
    for name, file in [('manifest', manifest), ('lock', lock)]:
        if identity(file)['sha256'] != stamp[name + '_sha256']:
            raise ValueError(f'prepared {name} stamp mismatch')
    expected[APP / 'Cargo.toml'] = ('100644', PREP['blob'](manifest.read_bytes()))
    expected[APP / 'Cargo.lock'] = ('100644', PREP['blob'](lock.read_bytes()))
    observed = {}
    for path in PREP['TREES']:
        files, _ = tree(prepared / path)
        observed.update({path / p: value for p, value in files.items()})
    for path in expected.keys() - observed.keys():
        # Extra exported fixtures/licenses/managed inputs have no generated siblings.
        file = prepared / path
        mode = file.stat().st_mode
        if file.is_symlink() or not stat.S_ISREG(mode):
            raise ValueError(f'unexpected exported input type: {path}')
        observed[path] = ('100755' if mode & stat.S_IXUSR else '100644', PREP['blob'](file.read_bytes()))
    if observed != expected:
        raise ValueError('prepared app source changed')
    expected_all = dict(observed)
    libraries = []
    for key, path, series in [('core', PREP['CORE'], 'patches'),
                              ('components', PREP['COMPONENTS'], 'components_patches')]:
        specs = config[series]
        expected_tree = specs[-1]['tree'] if specs else config[key]['tree']
        actual, content_hash = tree(prepared / path)
        if PREP['tree_id'](actual) != expected_tree:
            raise ValueError(f'prepared {key} source changed')
        expected_all.update({path / p: value for p, value in actual.items()})
        libraries.append({'path': str(path), 'patched_tree': expected_tree,
                          'patches': [s['sha256'] for s in specs], 'content_sha256': content_hash})
    if stamp['libraries'] != [{k: v for k, v in item.items() if k != 'content_sha256'} for item in libraries]:
        raise ValueError('prepared library stamp mismatch')
    if 'owned_pdf_sources' in stamp and stamp['owned_pdf_sources'] != {
            str(p): identity(prepared / p)['sha256'] for p in
            (*PREP['OWNED_PDF_FILES'], APP / 'android/owned-pdf-consumer-rules.pro')}:
        raise ValueError('managed input stamp mismatch')
    if 'managed_editor_sources' in stamp and stamp['managed_editor_sources'] != {
            str(p): identity(prepared / p)['sha256'] for p in PREP['MANAGED_EDITOR_FILES']}:
        raise ValueError('managed editor input stamp mismatch')
    expected_all[Path('prepared-sources.json')] = ('100644', PREP['blob'](stamp_path.read_bytes()))
    actual_all, content_hash = tree(prepared)
    if actual_all != expected_all:
        raise ValueError('unexpected prepared root inputs')
    return {'app': rev, 'app_tree': PREP['tree_id'](observed), 'content_sha256': content_hash, 'libraries': libraries,
            'manifest': identity(manifest), 'lock': identity(lock), 'preparation': identity(stamp_path)}


def features(manifest, requested):
    if len(requested) != len(set(requested)) or not set(requested) <= FEATURES:
        raise ValueError('unsupported or duplicate Android app features')
    declarations = tomllib.loads(Path(manifest).read_text())['features']
    result, pending = set(), list(requested)
    while pending:
        name = pending.pop()
        if name in result:
            continue
        # Validate the complete app-feature closure, not only requested roots.
        # Native editor linking is explicit. A picker/PDF alias cannot silently
        # opt into it, and this does not admit the editor to stock APK packaging.
        if name not in FEATURES or (name == 'managed-document-editor' and name not in requested):
            raise ValueError(f'unsupported inherited Android app feature: {name}')
        if name not in declarations:
            raise ValueError('missing feature declaration')
        result.add(name)
        pending.extend(x for x in declarations[name] if '/' not in x and not x.startswith('dep:'))
    return sorted(result)


def cargo_library(command, env, manifest, expected_features, target_dir):
    """Accept exactly this invocation's non-test app cdylib artifact event."""
    selected, finishes, invalid = [], [], False
    with subprocess.Popen(command, env=env, stdout=subprocess.PIPE, text=True) as child:
        for line in iter(lambda: child.stdout.readline(2 * 1024 * 1024), ''):
            try:
                row = json.loads(line)
                if not isinstance(row, dict):
                    raise ValueError('not a Cargo object')
                if row.get('reason') == 'compiler-artifact' and row.get('target', {}).get('name') == 'alldoc_app':
                    names = row.get('filenames', [])
                    library = [Path(p) for p in names if Path(p).name == 'liballdoc_app.so']
                    expected = Path(target_dir).resolve() / TARGET / 'release'
                    if (Path(row.get('manifest_path', '')).resolve() != Path(manifest).resolve()
                            or 'cdylib' not in row['target'].get('crate_types', [])
                            or row.get('profile', {}).get('test') is not False
                            or sorted(row.get('features', [])) != expected_features
                            or len(library) != 1 or library[0].resolve().parent not in (expected, expected / 'deps')
                            or row.get('fresh') is not False):
                        invalid = True
                    else:
                        selected.append(library[0])
                elif row.get('reason') == 'build-finished':
                    finishes.append(row.get('success') is True)
                elif row.get('reason') == 'compiler-message':
                    message = row.get('message', {}).get('rendered')
                    if message:
                        print(message, end='', file=sys.stderr)
            except (ValueError, TypeError, AttributeError):
                invalid = True  # Drain our process before refusing malformed output.
        if child.wait():
            raise subprocess.CalledProcessError(child.returncode, command)
    if invalid or finishes != [True] or len(selected) != 1:
        raise ValueError('Cargo did not report one freshly linked matching app cdylib')
    return selected[0].resolve(strict=True)


def link_configuration(prepared, env):
    # Cargo's path/patch config can redirect the selected local dependency even
    # with --locked. Never label that link as the authenticated prepared tree.
    if any(name.startswith('CARGO_PROFILE_') and value for name, value in env.items()):
        raise ValueError('unsupported app profile override')
    observed = configuration(prepared, env)
    for path in observed:
        data = tomllib.loads(Path(path).read_text())
        if set(data) & {'paths', 'patch', 'profile'}:
            raise ValueError('unsupported app source/profile Cargo override')
    return observed


def descriptor_tools(env, linker, enabled):
    """Bind the flags-only C archive to the same API-28 NDK as the app link."""
    if 'managed-document-editor' not in enabled:
        return {}
    if linker.name != 'aarch64-linux-android28-clang':
        raise ValueError('managed descriptor compiler must be the API-28 AArch64 NDK linker')
    env.pop('ALLDOC_DOC_JNI_INCLUDE', None)  # no parser JNI transport in this profile
    result = {}
    for key, path in [('ALLDOC_DOC_CC', linker), ('ALLDOC_DOC_AR', linker.parent / 'llvm-ar')]:
        env[key] = str(path)  # preserve argv[0]: NDK clang selects target/API by name
        result[key] = {'path': str(path), 'resolved_path': str(path.resolve(strict=True)),
                       **identity(path),
                       'version': subprocess.check_output([str(path), '--version'], env=env, text=True).strip()}
    return result


# Only the name-lookups done by the platform/VM. DocumentActivity's own
# private native methods are registered by the bound Activity, not dlsym.
MANAGED_EXPORTS = ('ANativeActivity_onCreate', 'Java_app_smallthingz_alldoc_core_DescriptorFlags_fcntlNative',
                'Java_app_smallthingz_alldoc_core_NativeFuzzy_matchesNative')


def managed_manifest(prepared):
    """Select the receiving Activity without adding a launcher or external intent filter."""
    android = 'http://schemas.android.com/apk/res/android'
    a = '{' + android + '}'
    root = ET.parse(prepared / APP / 'android/src/main/AndroidManifest.xml').getroot()
    activities = root.findall('./application/activity')
    if len(root.findall('application')) != 1 or len(activities) != 1 or root.findall('./application/activity-alias'):
        raise ValueError('managed manifest needs one existing launcher')
    activity = activities[0]
    filters = activity.findall('intent-filter')
    if (activity.get(a + 'name') != 'android.app.NativeActivity'
            or activity.get(a + 'exported') != 'true' or a + 'launchMode' in activity.attrib
            or [(m.get(a + 'name'), m.get(a + 'value')) for m in activity.findall('meta-data')]
            != [('android.app.lib_name', 'alldoc_app')]
            or len(filters) != 1 or len(filters[0]) != 2 or {(c.tag, c.get(a + 'name')) for c in filters[0]}
            != {('action', 'android.intent.action.MAIN'), ('category', 'android.intent.category.LAUNCHER')}):
        raise ValueError('review the changed Android launcher before selecting the managed receiver')
    activity.set(a + 'name', 'io.smallthingz.nativeui.DocumentActivity')
    activity.set(a + 'launchMode', 'singleTop')
    ET.register_namespace('android', android)
    return ET.tostring(root, encoding='utf-8', xml_declaration=True) + b'\n'


def managed_activity(prepared, staged, inspector, env):
    """Inspect the copied bytes; an ELF header or an occurrence of the JNI name is insufficient."""
    expected = {name.encode() for name in MANAGED_EXPORTS}
    found = set()
    with subprocess.Popen([str(inspector), '--dyn-syms', '--wide', str(staged)],
                          env=dict(env, LC_ALL='C'), stdout=subprocess.PIPE) as child:
        for line in child.stdout:
            cols = line.split()
            if (len(cols) >= 8 and cols[3:6] == [b'FUNC', b'GLOBAL', b'DEFAULT']
                    and cols[6].isdigit() and cols[6] != b'0'):
                name = cols[7].partition(b'@@')[0]
                if name in expected:
                    found.add(name)
        if child.wait():
            raise ValueError('cannot inspect managed Activity dynamic exports')
    if found != expected:
        raise ValueError('missing managed Activity dynamic function: ' + ', '.join(n.decode() for n in sorted(expected - found)))
    document = PREP['CORE'] / 'crates/native-ui/android/document'
    paths = (document / 'DocumentActivity.java', document / 'consumer-rules.pro',
             APP / 'android/managed-editor-consumer-rules.pro')
    manifest = staged.with_name('managed-AndroidManifest.xml')
    with manifest.open('xb') as out:
        out.write(managed_manifest(prepared))
    return {'inputs': {str(p): identity(prepared / p) for p in paths}, 'manifest': identity(manifest),
            'dynamic_functions': sorted(MANAGED_EXPORTS)}


def build(repo, prepared, revision, output, requested, env, linker):
    """Fresh output/target only. Failure leaves no accepted binary/receipt pair."""
    if not Path(output).is_absolute() or not Path(linker).is_absolute():
        raise ValueError('output and linker must be absolute')
    prepared, output, linker = Path(prepared).resolve(strict=True), Path(output).absolute(), Path(linker).absolute()
    if output.exists() or output.is_symlink() or not output.is_absolute():
        raise ValueError('app link output must be new')
    for source in (Path(repo).resolve(), prepared):
        if output == source or source in output.parents:
            raise ValueError('app link output must be outside source inputs')
    if any(p.is_symlink() for p in (output.parent, *output.parent.parents)):
        raise ValueError('symlinked app output parent')
    if Path.cwd().resolve() != prepared:
        raise ValueError('run the app builder from its prepared root')
    helper_names = ['native/build_app.py', 'native/app_build_receipt.py', 'native/pdf_build_receipt.py',
                    'native/prepare_pdf_source.py', 'native/verify_elf.py', 'scripts/prepare-native-app']
    helpers = {}
    for name in helper_names:
        data = (ROOT / name).read_bytes()
        if data != PREP['git'](repo, 'show', f'{revision}:{name}'):
            raise ValueError('app builder does not match selected revision')
        helpers[name] = identity(ROOT / name)
    before = inputs(repo, prepared, revision)
    manifest = prepared / APP / 'Cargo.toml'
    enabled = features(manifest, requested)
    if 'external-pdf-owned-input' in enabled and 'owned_pdf_sources' not in json.loads((prepared / 'prepared-sources.json').read_text()):
        raise ValueError('owned PDF feature needs the original owned source projection')
    if 'managed-document-editor' in enabled and 'managed_editor_sources' not in json.loads((prepared / 'prepared-sources.json').read_text()):
        raise ValueError('managed editor feature needs the original editor source projection')
    env = dict(env)
    for key in ('RUSTFLAGS', 'CARGO_ENCODED_RUSTFLAGS'):
        env.pop(key, None)
    env['RUSTFLAGS'] = FLAGS
    env['CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER'] = str(linker)
    env['CARGO_TARGET_DIR'] = str(output / 'target')
    env['CARGO_BUILD_BUILD_DIR'] = env['CARGO_TARGET_DIR']
    configs = link_configuration(prepared, env)
    selected_tools = tools(env, linker)
    c_tools = descriptor_tools(env, linker, enabled)
    inspector = linker.with_name('llvm-readelf') if 'managed-document-editor' in enabled else None
    inspector_id = identity(inspector) if inspector else None
    env['RUSTC'] = selected_tools['rustc']['path']
    command = [selected_tools['cargo']['path'], 'build', '--locked', '--offline', '--release',
               '--lib', '--no-default-features', '--target', TARGET, '-j', '1',
               '--manifest-path', str(manifest), '--message-format=json-render-diagnostics']
    if requested:
        command += ['--features', ','.join(sorted(requested))]
    output.mkdir(mode=0o700)
    try:
        artifact = cargo_library(command, env, manifest, enabled, output / 'target')
        if (inputs(repo, prepared, revision) != before or tools(env, linker) != selected_tools
                or descriptor_tools(env, linker, enabled) != c_tools
                or link_configuration(prepared, env) != configs
                or any(identity(ROOT / name) != value for name, value in helpers.items())):
            raise ValueError('app source, tool or Cargo configuration changed during link')
        verify_elf(artifact, 'arm64-v8a', executable=False)
        binary = identity(artifact)
        shutil.copy2(artifact, output / 'liballdoc_app.so')
        if identity(output / 'liballdoc_app.so') != binary or identity(artifact) != binary:
            raise ValueError('staged app library differs from Cargo output')
        receipt = {'schema': 1, 'abi': 'arm64-v8a', 'inputs': before, 'tools': selected_tools, 'helpers': helpers,
                   'cargo_configs': configs, 'command': command, 'features': enabled,
                   'descriptor_tools': c_tools,
                   'rustflags': FLAGS, 'binary': binary,
                   'scope': 'Successful app link/source binding only; not signing, full toolchain provenance, package or device acceptance.'}
        if inspector:
            staged = output / 'liballdoc_app.so'
            pairing = managed_activity(prepared, staged, inspector, env)
            if identity(staged) != binary or identity(inspector) != inspector_id:
                raise ValueError('managed Activity library or inspector changed during inspection')
            receipt['managed_activity'] = dict(pairing, inspector={'path': str(inspector), **inspector_id})
        if inputs(repo, prepared, revision) != before:
            raise ValueError('app source changed during staging')
        (output / 'app-link.json').write_text(json.dumps(receipt, sort_keys=True, indent=2) + '\n')
        return receipt
    except Exception:
        # Ordinary failures have drained our Cargo process. Interruptions remain
        # for owner reconciliation: never erase a potentially live compiler target.
        # This call alone created the output. Never touch another target cache.
        shutil.rmtree(output)
        raise
