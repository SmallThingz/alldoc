"""Emit exact selected initializer/launcher bodies with explicit host doubles.

The host driver checks launcher types and control flow using the selected
service registration adapter and controlled window and pump callbacks.
Usage: service_init_contract.py PATCHED_CORE OUTPUT_DIRECTORY
Compile with Rust edition 2024, --test, external-document-picker and
window-configuration. Enable android-document-ingress for the managed profile. Negative cfgs:
type_escape (E0521), type_send (E0277), type_projection (E0277).
"""
from pathlib import Path
import hashlib
import json
import sys


def section(text, start, end):
    assert text.count(start) == 1, start
    pos = text.index(start)
    return text[pos:text.index(end, pos)]


def emit(core, out):
    app = Path(__file__).resolve().parents[1]
    config = json.loads((app/'upstream.json').read_text())
    digests = {f['path']: f['post']['sha256'] for patch in config['patches']
               for f in patch['files'] if f['post']}
    names = ['crates/native-ui/src/android/launch.rs',
             'crates/native-ui/src/android/launch/documents.rs',
             'crates/native-ui/src/android.rs']
    for name in names:
        assert hashlib.sha256((core/name).read_bytes()).hexdigest() == digests[name], name
    launch = (core/names[0]).read_text()
    api = section(launch, '#[cfg(feature = "android-document-ingress")]\npub fn run_with_resumed_document_flows<',
                  '/// Like [`run`], but constructs state')
    service = section(launch, 'pub fn run_with_service<', '/// Bind the final packaged DocumentActivity')
    delivery = section(launch, 'fn run_initializing_delivery<', 'fn run_initializing_owned<')
    api = service + delivery + api
    aliases = [s for s in (core/names[1]).read_text().splitlines() if 'type InstallService<' in s]
    assert len(aliases) == 1
    assert 'run_with_resumed_document_flows_and_service_init' in (core/names[2]).read_text()
    root = (app/'src/lib.rs').read_text()
    start = section(root, 'fn start() -> Result<(), native_ui::android::LaunchError> {\n    use native_ui::android::ActivityActivation;',
                    '\n#[cfg(all(target_os = "android", not(feature = "external-document-picker")))]')
    installer = section(root, '    fn install_managed_editor(',
                        '\n    #[cfg(all(target_os = "android", feature = "managed-document-editor"))]')
    fixtures = app/'tests/fixtures'
    support = (fixtures/'service_init.rs').read_text().replace('/*SELECTED_RUNNERS*/', api).replace('/*INSTALL_ALIAS*/', aliases[0])
    adapter = (fixtures/'service_init_app.rs').read_text().replace('/*ACTUAL_START*/', start).replace('/*ACTUAL_INSTALL*/', installer)
    out.mkdir()
    (out/'initializer.rs').write_text(support)
    (out/'app-launcher.rs').write_text(support+adapter)
    (out/'manifest.json').write_text(json.dumps({
        'core': config['core'], 'patches': [p['sha256'] for p in config['patches']],
        'sources': {str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in
                    [*(core/n for n in names), app/'src/lib.rs', *fixtures.glob('service_init*.rs')]},
        'scope': __doc__,
    }, indent=2)+'\n')


if __name__ == '__main__':
    emit(Path(sys.argv[1]), Path(sys.argv[2]))
