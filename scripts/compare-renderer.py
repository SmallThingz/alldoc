#!/usr/bin/env python3
"""Isolated host s-vs3 renderer builds and timings with observed host conditions.

Build requires an explicitly prepared scratch source root and fresh native build
namespace; packaged jniLibs and previous experiments are never destinations.
The writable vendor projection must contain only private regular files/directories:
no symlinks, hardlinked files or shared mounts. Preflight checks links; the caller
must supply an exclusively owned tree without bind mounts or concurrent writers.
Both profiles use the native host target and explicitly disable incremental builds.
The opt-in extend command builds only s-vello3 using a verified completed cache,
an independently identified external producer, and retained opt3 baseline files.
Fixture tools: python-docx, python-pptx, openpyxl and Pillow.
"""
import argparse
import datetime
import fcntl
import hashlib
import importlib.metadata
import importlib.util
import io
import json
import math
import os
from pathlib import Path
import resource
import shutil
import stat
import statistics
import struct
import subprocess
import sys
import time
import tomllib
import zipfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parent.parent
MANIFEST = Path('native/render/core/Cargo.toml')
NATIVE_CACHE = Path('build/native/render')
RELEASE = {'opt-level': 3, 'lto': 'thin', 'codegen-units': 1, 'panic': 'unwind', 'strip': 'symbols',
           'package': {'merman-render': {'opt-level': 2}}}
MIXED = 's-vello3'
MIXED_RELEASE = {**RELEASE, 'opt-level': 's',
                 'package': {'merman-render': {'opt-level': 2}, 'vello_cpu': {'opt-level': 3}}}
LINK_INVARIANTS = ('recipe', 'linker', 'link_inputs', 'tools', 'configure_inputs',
                   'headers_before', 'source_authority', 'graphviz_config')
KINDS = {'docx': 1, 'pptx': 2, 'xlsx': 3}


def host_observation():
    """Record host conditions without admitting, rejecting or interrupting work."""
    observed = {"sampledMonotonic": time.monotonic(), "logicalCpuCount": os.cpu_count(), "errors": []}
    for name, read in (
        ("loadAverage", lambda: list(os.getloadavg())),
        ("allowedCpus", lambda: sorted(os.sched_getaffinity(0))),
    ):
        try:
            observed[name] = read()
        except OSError as error:
            observed[name] = None
            observed["errors"].append(f"{name}: {error}")
    return observed


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2) + '\n')


def native_builder(root):
    spec = importlib.util.spec_from_file_location('alldoc_native_build', root / 'native/render/build.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def fixtures(directory):
    from docx import Document
    from pptx import Presentation
    from pptx.util import Inches
    from openpyxl import Workbook
    from openpyxl.styles import Font, PatternFill
    directory.mkdir(parents=True, exist_ok=True)
    asset_names = ('sample.docx', 'sample.pptx', 'sample.xlsx')
    corpus = [directory / name for name in (*asset_names, 'report.docx', 'review.pptx', 'measurements.xlsx')]
    for name in asset_names:
        shutil.copyfile(ROOT / 'app/src/androidTest/assets/office' / name, directory / name)
    stamp = datetime.datetime(2026, 1, 1, tzinfo=datetime.timezone.utc)
    doc = Document()
    doc.core_properties.created = stamp
    doc.core_properties.modified = stamp
    doc.add_heading('Field notes and measurements', 0)
    for i in range(100):
        if i % 20 == 0:
            doc.add_heading(f'Section {i // 20 + 1}', 1)
        p = doc.add_paragraph()
        p.add_run(f'Observation {i + 1}. ').bold = True
        p.add_run(('Café field notes compare dimensions, material and conditions. '
                   'A second reading checks the result and records remaining questions. ') * 3)
    table = doc.add_table(rows=21, cols=4)
    for row, cells in enumerate(table.rows):
        for column, cell in enumerate(cells.cells):
            cell.text = f'{row * 4 + column}: measured value'
    doc.save(directory / 'report.docx')
    deck = Presentation()
    deck.core_properties.created = stamp
    deck.core_properties.modified = stamp
    for i in range(15):
        slide = deck.slides.add_slide(deck.slide_layouts[1])
        slide.shapes.title.text = f'Field observations {i + 1}'
        slide.placeholders[1].text = '\n'.join(f'Sample {j + 1}: dimensions, material and measured conditions.' for j in range(7))
        box = slide.shapes.add_textbox(Inches(0.6), Inches(6.7), Inches(8), Inches(0.4))
        box.text = f'Progress review — section {i + 1} of 15'
    deck.save(directory / 'review.pptx')
    book = Workbook()
    book.properties.created = stamp
    book.properties.modified = stamp
    sheet = book.active
    sheet.title = 'Measurements'
    sheet.append(['Sample'] + [f'Reading {i}' for i in range(1, 12)])
    for row in range(240):
        sheet.append([f'Sample {row + 1}'] + [round((row + 1) * (column + 2) / 7, 2) for column in range(11)])
    for cell in sheet[1]:
        cell.font = Font(bold=True, color='FFFFFF')
        cell.fill = PatternFill('solid', fgColor='264653')
    sheet.print_title_rows = '1:1'
    sheet.page_setup.orientation = 'landscape'
    sheet.page_setup.paperSize = sheet.PAPERSIZE_A4
    sheet.page_setup.fitToWidth = 1
    sheet.page_setup.fitToHeight = 0
    sheet.sheet_properties.pageSetUpPr.fitToPage = True
    book.save(directory / 'measurements.xlsx')
    # Normalize only this invocation's explicit corpus; stale files are preserved.
    for path in corpus:
        with zipfile.ZipFile(path) as archive:
            entries = [(item.filename, archive.read(item)) for item in archive.infolist()]
        with zipfile.ZipFile(path, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
            for name, data in entries:
                if path == directory / 'measurements.xlsx' and name == 'docProps/core.xml':
                    # openpyxl overwrites modified at save time; normalize only our generated workbook.
                    ET.register_namespace('dcterms', 'http://purl.org/dc/terms/')
                    core = ET.fromstring(data)
                    for field in ('created', 'modified'):
                        element = core.find('{http://purl.org/dc/terms/}' + field)
                        if element is None:
                            raise RuntimeError('Generated workbook is missing its ' + field + ' timestamp')
                        element.text = stamp.isoformat().replace('+00:00', 'Z')
                    data = ET.tostring(core, encoding='utf-8')
                item = zipfile.ZipInfo(name, (2026, 1, 1, 0, 0, 0))
                item.compress_type = zipfile.ZIP_DEFLATED
                archive.writestr(item, data)
    return {str(path): digest(path) for path in sorted(corpus)}


def identity(path):
    return {'path': str(path.resolve()), 'sha256': digest(path), 'bytes': path.stat().st_size,
            'mode': path.stat().st_mode & 0o777}


def retain(source, destination, expected=None):
    before = identity(source)
    if expected is not None and any(before[k] != expected[k] for k in ('bytes', 'sha256')):
        raise RuntimeError('Native artifact differs from producer receipt: ' + str(source))
    with source.open('rb') as src, destination.open('xb') as dst:
        shutil.copyfileobj(src, dst)
    destination.chmod(source.stat().st_mode & 0o777)
    kept = identity(destination)
    if any(kept[k] != before[k] for k in ('bytes', 'sha256')) or identity(source) != before:
        raise RuntimeError('Native artifact changed during retention: ' + str(source))
    return kept


def check_projection(root):
    """prepare() may overwrite or prune any vendor member, including hidden files."""
    vendor = root / 'native/render/vendor'
    try:
        info = vendor.lstat()
    except FileNotFoundError:
        return
    if not stat.S_ISDIR(info.st_mode):
        raise RuntimeError('Writable projection must be a private directory: ' + str(vendor))
    def fail(error):
        raise error
    for directory, dirs, files in os.walk(vendor, followlinks=False, onerror=fail):
        for name in (*dirs, *files):
            path = Path(directory) / name
            info = path.lstat()
            if not (stat.S_ISDIR(info.st_mode) or
                    (stat.S_ISREG(info.st_mode) and info.st_nlink == 1)):
                raise RuntimeError('Writable projection contains an alias or special file: ' + str(path))


def profile_environment(root, profile, jobs, *, recorded=None):
    if profile not in ('3', 's'):
        raise ValueError('Only the explicit 3 and s profiles are supported')
    config = tomllib.loads((root / MANIFEST).read_text())
    if config.get('profile', {}).get('release') != RELEASE:
        raise RuntimeError('Release settings or merman-render=2 override changed')
    env = os.environ.copy()
    if recorded is not None:
        # Restore only the compiler/tool selectors already bound by the completed run.
        for key in ('CARGO_HOME', 'RUSTC', 'RUSTUP_TOOLCHAIN', 'CARGO_BUILD_JOBS'):
            if key in recorded:
                env[key] = recorded[key]
            else:
                env.pop(key, None)
    for key in list(env):
        if key.startswith('CARGO_PROFILE_') or 'RUSTFLAGS' in key or key in (
                'RUSTC_WRAPPER', 'RUSTC_WORKSPACE_WRAPPER', 'CARGO_BUILD_RUSTC',
                'CARGO_BUILD_RUSTC_WRAPPER', 'CARGO_BUILD_RUSTC_WORKSPACE_WRAPPER',
                'CARGO_BUILD_TARGET', 'CARGO_BUILD_TARGET_DIR', 'CARGO_BUILD_INCREMENTAL'):
            env.pop(key)
    # Parent/registry configs must not introduce unrecorded compiler or package-profile overrides.
    cargo_home = Path(env.get('CARGO_HOME', str(Path.home() / '.cargo')))
    configs = [base / '.cargo' / name for base in (root, *root.parents) for name in ('config', 'config.toml')]
    configs += [cargo_home / name for name in ('config', 'config.toml')]
    reviewed = (ROOT / '.cargo/config.toml').read_bytes()
    for path in configs:
        if path.exists() and path.read_bytes() != reviewed:
            raise RuntimeError('Unreviewed Cargo configuration: ' + str(path))
    env['CARGO_PROFILE_RELEASE_OPT_LEVEL'] = profile
    env['CARGO_INCREMENTAL'] = '0'
    env['CARGO_TARGET_DIR'] = str(root / NATIVE_CACHE / 'target')
    env['CARGO_NET_OFFLINE'] = 'true'
    if jobs is not None:
        env['CARGO_BUILD_JOBS'] = str(jobs)
    return env


def accept_native(builder, native, env, *, mixed=False, executed=None, retained_profile=None):
    if (native.get('abi') != 'host' or native.get('producer') != 'normal' or
            native.get('diagnostic_enabled') is not False or native.get('requested_features') != [] or
            set(native.get('binaries', {})) != {'liballrender.so', 'liballrun.so'}):
        raise RuntimeError('Expected the canonical normal host producer')
    link = native['native_link']
    arguments = link['link_arguments']
    if not arguments or not arguments[-1].startswith('-Wl,-Map,'):
        raise RuntimeError('Missing final native link map')
    if mixed:
        if ({k: v for k, v in env.items() if k.startswith('CARGO_PROFILE_')} != {'CARGO_PROFILE_RELEASE_OPT_LEVEL': 's'} or
                env.get('CARGO_INCREMENTAL') != '0' or executed is None or
                native.get('executed_producer') != executed or link.get('executed_producer') != executed or
                native.get('builder_sha256') != executed['script']['sha256']):
            raise RuntimeError('Mixed profile executed producer identity differs')
    elif 'executed_producer' in link:
        raise RuntimeError('Unexpected external producer binding in baseline')
    base = builder.cargo_command(None, False, {**link, 'link_arguments': arguments[:-1]},
                                **({'host_vello_cpu_opt3': True} if mixed else {}))
    if native['cargo_argv'] != base + ['-C', 'link-arg=' + arguments[-1]]:
        raise RuntimeError('Canonical host Cargo/link command differs')
    if retained_profile is not None:
        if mixed:
            raise RuntimeError('New mixed receipts require a reproducible context environment')
        # Schema2 did not retain PATH/all compiler-context fields. Do not invent
        # them: verify its hash-pinned command and existing map/binary binding.
        profile, context = retained_profile, link['map_context_sha256']
    else:
        profile, context = builder.link_map_context(base, native['sources_sha256'], link, env)
    binding = link['map_bindings'].get(profile)
    if (link['map_context_sha256'] != context or binding is None or
            binding['native_link']['map_context_sha256'] != context or
            binding['binaries'] != {'liballrender.so': native['binaries']['liballrender.so']}):
        raise RuntimeError('Producer link binding does not match the requested profile environment')
    return profile


def accept_retained_baseline(builder, native, record, sources):
    if native['sources_sha256'] != sources:
        raise RuntimeError('Retained baseline source binding differs')
    for name, expected in native['binaries'].items():
        if any(record['files'][name][k] != expected[k] for k in ('bytes', 'sha256')):
            raise RuntimeError('Retained baseline binary binding differs')
    return accept_native(builder, native, None, retained_profile=record['profileBinding'])


def build(args):
    root = args.build_root.resolve(strict=True)
    if root == ROOT or (root / 'native/render').resolve().is_relative_to(ROOT / 'native/render'):
        raise RuntimeError('Use a prepared isolated source root, not the production checkout')
    for relative in ('native', 'native/render', 'build', 'build/native', '.cargo'):
        if not (root / relative).resolve().is_relative_to(root):
            raise RuntimeError('Scratch build path escapes the isolated root: ' + relative)
    for relative in (NATIVE_CACHE, Path('build/native/dot-candidate')):
        if os.path.lexists(root / relative):
            raise RuntimeError('Preserving existing native build namespace: ' + str(root / relative))
    if digest(root / 'native/render/build.py') != digest(ROOT / 'native/render/build.py'):
        raise RuntimeError('Scratch canonical builder differs from the reviewed builder')
    check_projection(root)
    # Validate before creating output or invoking the canonical producer.
    environments = {p: profile_environment(root, p, args.jobs) for p in ('3', 's')}
    output = args.output_dir.resolve()
    output.mkdir(parents=True, exist_ok=False)
    corpus = fixtures(output / 'fixtures')
    builder = native_builder(root)  # Only pure command/context helpers; never prepare() here.
    profiles, sources, invariant = {}, None, None
    for profile in ('3', 's'):
        if profiles:
            check_projection(root)
        directory = output / ('profile-' + profile)
        directory.mkdir()
        env = environments[profile]
        command = [sys.executable, str(root / 'native/render/build.py'), '--host',
                   '--cargo-target-dir', env['CARGO_TARGET_DIR'], '--link-map-prefix', str(directory / 'link')]
        for option in ('jobs', 'merman_source_root', 'diagram_source_root', 'cmake'):
            value = getattr(args, option, None)
            if value is not None:
                command += ['--' + option.replace('_', '-'), str(value)]
        # Bind the invocation even if the canonical producer fails before writing its receipt.
        with (directory / 'request.json').open('x') as stream:
            json.dump({'command': command, 'release': {**RELEASE, 'opt-level': profile}}, stream, indent=2)
        with (directory / 'producer.log').open('x') as log:
            subprocess.run(command, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
        receipt_path = root / NATIVE_CACHE / 'receipt-host.json'
        native = json.loads(receipt_path.read_text())
        profile_key = accept_native(builder, native, env)
        current = {k: native['native_link'][k] for k in
                   ('recipe', 'link_inputs', 'tools', 'configure_inputs', 'headers_before', 'source_authority', 'graphviz_config')}
        if sources is not None and (native['sources_sha256'] != sources or current != invariant):
            raise RuntimeError('Native sources, C inputs, toolchain or link configuration changed between profiles')
        sources, invariant = native['sources_sha256'], current
        files = {}
        for name, expected in native['binaries'].items():
            if name not in ('liballrender.so', 'liballrun.so'):
                raise RuntimeError('Unexpected canonical host artifact')
            files[name] = retain(root / NATIVE_CACHE / 'host' / name, directory / name, expected)
        for name, filename, source, expected in (
            ('receipt', 'receipt.json', receipt_path, None),
            ('buildLog', 'build.log', root / NATIVE_CACHE / 'build-host.log', None),
            ('map', None, Path(native['native_link']['map']['path']), native['native_link']['map']),
            ('dependencyReceipt', 'dependency.json', Path(native['native_link']['dependency_build']['path']), native['native_link']['dependency_build']),
        ):
            # The requested map prefix is already inside the immutable profile directory.
            if name == 'map' and source.resolve().parent != directory:
                raise RuntimeError('Canonical map was not retained in the requested profile directory')
            files[name] = identity(source) if name == 'map' else retain(source, directory / filename, expected)
            if expected is not None and any(files[name][k] != expected[k] for k in ('bytes', 'sha256')):
                raise RuntimeError('Native evidence identity mismatch: ' + name)
        profiles[profile] = {'files': files, 'command': command, 'profileBinding': profile_key,
                             'release': {**RELEASE, 'opt-level': profile},
                             'compilerEnvironment': {k: v for k, v in env.items() if k.startswith('CARGO_PROFILE_') or
                                 k in ('CARGO_HOME', 'CARGO_TARGET_DIR', 'CARGO_BUILD_JOBS', 'CARGO_NET_OFFLINE', 'CARGO_INCREMENTAL', 'RUSTC', 'RUSTUP_TOOLCHAIN')}}
        with (directory / 'profile.json').open('x') as stream:
            json.dump(profiles[profile], stream, indent=2)
    receipt = {'schema': 2, 'sourceRoot': str(root), 'sources': sources, 'fixtures': corpus, 'profiles': profiles,
               'target': 'same-source host comparison; no shipped ARM64 or phone equivalence',
               'fixtureTools': {name: importlib.metadata.version(name) for name in ('python-docx', 'python-pptx', 'openpyxl', 'Pillow')}}
    with (output / 'build.json').open('x') as stream:
        json.dump(receipt, stream, indent=2)
    verify(receipt)
    print(str(output / 'build.json'), flush=True)


def verify(receipt):
    mixed = receipt.get('schema') == 3
    if mixed:
        parent_ref = receipt['parentReceipt']
        if identity(Path(parent_ref['path'])) != parent_ref:
            raise RuntimeError('Original comparison receipt changed')
        parent = json.loads(Path(parent_ref['path']).read_text())
        if parent.get('schema') != 2:
            raise RuntimeError('Extension requires an original schema2 baseline')
        verify(parent)
        if (set(receipt['profiles']) != {'3', MIXED} or
                receipt.get('measurementProfiles') != [MIXED, '3'] or
                any(receipt[key] != parent[key] for key in ('sourceRoot', 'sources', 'fixtures', 'fixtureTools')) or
                receipt['profiles']['3'] != parent['profiles']['3']):
            raise RuntimeError('Extension changed its original sources, corpus or opt3 baseline')
    elif receipt.get('schema') != 2 or set(receipt['profiles']) != {'3', 's'}:
        raise RuntimeError('Expected a canonical 3/s comparison receipt')
    root = Path(receipt['sourceRoot'])
    for path, expected in receipt['sources'].items():
        if digest(root / path) != expected:
            raise RuntimeError('Native source changed: ' + path)
    for path, expected in receipt['fixtures'].items():
        if digest(Path(path)) != expected:
            raise RuntimeError('Benchmark fixture changed: ' + path)
    for profile, record in receipt['profiles'].items():
        if record['release'] != (MIXED_RELEASE if profile == MIXED else {**RELEASE, 'opt-level': profile}):
            raise RuntimeError('Unexpected comparison profile')
        for item in record['files'].values():
            actual = identity(Path(item['path']))
            if actual != item:
                raise RuntimeError('Retained profile evidence changed: ' + item['path'])
    if mixed:
        record = receipt['profiles'][MIXED]
        native = json.loads(Path(record['files']['receipt']['path']).read_text())
        previous = json.loads(Path(parent['profiles']['s']['files']['receipt']['path']).read_text())
        if (native['sources_sha256'] != parent['sources'] or
                any(native['native_link'][k] != previous['native_link'][k] for k in LINK_INVARIANTS)):
            raise RuntimeError('Mixed source or native dependency input differs')
        executed = record['executedProducer']
        if (executed.get('storage_root') != str(root.resolve()) or
                executed.get('storage_argv') != ['python3', executed['storage_hook']['path'], '--root', str(root.resolve())]):
            raise RuntimeError('Executed storage check namespace differs')
        for key, file_key in (('script', 'producerScript'), ('storage_hook', 'storageHook')):
            if any(executed[key][k] != record['files'][file_key][k] for k in ('bytes', 'sha256')):
                raise RuntimeError('Retained executed producer identity differs')
        builder = native_builder(ROOT)  # Pure command/context verification only.
        binding = accept_native(builder, native, record['contextEnvironment'], mixed=True, executed=executed)
        if binding != record['profileBinding']:
            raise RuntimeError('Mixed profile binding differs')
        for name, expected in native['binaries'].items():
            if any(record['files'][name][k] != expected[k] for k in ('bytes', 'sha256')):
                raise RuntimeError('Mixed binary differs from canonical receipt')


def extend(args):
    """One new producer invocation; the original source tree and evidence stay pinned."""
    if args.variant != MIXED:
        raise ValueError('Only the explicit s-vello3 extension is supported')
    parent_path = args.build_receipt.resolve(strict=True)
    parent_ref = identity(parent_path)
    parent = json.loads(parent_path.read_text())
    if parent.get('schema') != 2:
        raise RuntimeError('Extension requires an original schema2 baseline')
    verify(parent)
    root = Path(parent['sourceRoot']).resolve(strict=True)
    if root == ROOT or (root / 'native/render').resolve().is_relative_to(ROOT / 'native/render'):
        raise RuntimeError('Use a prepared isolated source root, not the production checkout')
    for relative in ('native', 'native/render', 'build', 'build/native', '.cargo', NATIVE_CACHE,
                     NATIVE_CACHE / 'target', Path('build/native/dot-candidate')):
        path = root / relative
        if not path.is_dir() or path.is_symlink() or not path.resolve().is_relative_to(root):
            raise RuntimeError('Missing or escaped completed-cache directory: ' + str(path))
    check_projection(root)
    previous_record = parent['profiles']['s']
    previous = json.loads(Path(previous_record['files']['receipt']['path']).read_text())
    live_path = root / NATIVE_CACHE / 'receipt-host.json'
    if (not live_path.is_file() or live_path.is_symlink() or
            json.loads(live_path.read_text()) != previous):
        raise RuntimeError('Mutable cache is not the receipt-bound completed s producer')
    env = profile_environment(root, 's', None, recorded=previous_record['compilerEnvironment'])
    builder = native_builder(ROOT)
    # Original schema2 lacks some context environment fields; preserve its stored
    # binding and verify retained identities rather than guessing the old PATH.
    if accept_retained_baseline(builder, previous, previous_record, parent['sources']) != previous_record['profileBinding']:
        raise RuntimeError('Completed cache profile binding differs')
    baseline = parent['profiles']['3']
    native3 = json.loads(Path(baseline['files']['receipt']['path']).read_text())
    if accept_retained_baseline(builder, native3, baseline, parent['sources']) != baseline['profileBinding']:
        raise RuntimeError('Retained opt3 baseline binding differs')
    target = str((root / NATIVE_CACHE / 'target').resolve())
    if previous.get('cargo_target_dir') != target or env['CARGO_TARGET_DIR'] != target:
        raise RuntimeError('Completed Cargo target differs')
    old_command = previous_record['command']
    if old_command[:3] != [sys.executable, str(root / 'native/render/build.py'), '--host']:
        raise RuntimeError('Original producer command differs')
    tail = old_command[3:]
    allowed = {'--cargo-target-dir', '--link-map-prefix', '--jobs', '--merman-source-root', '--diagram-source-root', '--cmake'}
    if len(tail) % 2 or len(set(tail[::2])) != len(tail[::2]) or not set(tail[::2]) <= allowed:
        raise RuntimeError('Unexpected original producer options')
    options = dict(zip(tail[::2], tail[1::2]))
    if options.get('--cargo-target-dir') != target or '--link-map-prefix' not in options:
        raise RuntimeError('Original target/map binding differs')
    output = args.output_dir.resolve()
    if output.is_relative_to(root) or output.is_relative_to(parent_path.parent):
        raise RuntimeError('Extension evidence must be outside original source/evidence trees')
    output.mkdir(parents=True, exist_ok=False)
    directory = output / ('profile-' + MIXED)
    directory.mkdir()
    executed = builder.executed_producer_identity(root)
    files = {key: retain(Path(executed[part]['path']), directory / filename, executed[part])
             for key, part, filename in (('producerScript', 'script', 'executed-build.py'),
                                         ('storageHook', 'storage_hook', 'workspace-storage.py'))}
    command = [sys.executable, executed['script']['path'], '--host', '--host-vello-cpu-opt3']
    options['--link-map-prefix'] = str(directory / 'link')
    for key, value in options.items():
        command += [key, value]
    with (directory / 'request.json').open('x') as stream:
        json.dump({'command': command, 'cwd': str(root), 'release': MIXED_RELEASE,
                   'parentReceipt': parent_ref, 'executedProducer': executed,
                   'contextEnvironment': builder.compiler_context_environment(env)}, stream, indent=2)
    # Exactly one canonical producer call. No retry or fallback to rebuilding the baseline.
    with (directory / 'producer.log').open('x') as log:
        subprocess.run(command, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
    native = json.loads(live_path.read_text())
    binding = accept_native(builder, native, env, mixed=True, executed=executed)
    if (native['sources_sha256'] != parent['sources'] or
            any(native['native_link'][k] != previous['native_link'][k] for k in LINK_INVARIANTS)):
        raise RuntimeError('Mixed source or native dependency input differs')
    if builder.executed_producer_identity(root) != executed:
        raise RuntimeError('Executed producer changed during extension')
    for name, expected in native['binaries'].items():
        files[name] = retain(root / NATIVE_CACHE / 'host' / name, directory / name, expected)
    link = native['native_link']
    for name, filename, source, expected in (
        ('receipt', 'receipt.json', live_path, None),
        ('buildLog', 'build.log', root / NATIVE_CACHE / 'build-host.log', None),
        ('map', None, Path(link['map']['path']), link['map']),
        ('dependencyReceipt', 'dependency.json', Path(link['dependency_build']['path']), link['dependency_build']),
    ):
        if name == 'map' and source.resolve().parent != directory:
            raise RuntimeError('Mixed map escaped its fresh evidence directory')
        files[name] = identity(source) if name == 'map' else retain(source, directory / filename, expected)
        if expected is not None and any(files[name][k] != expected[k] for k in ('bytes', 'sha256')):
            raise RuntimeError('Mixed evidence identity differs: ' + name)
    record = {'files': files, 'command': command, 'profileBinding': binding, 'release': MIXED_RELEASE,
              'executedProducer': executed, 'contextEnvironment': builder.compiler_context_environment(env)}
    receipt = {**parent, 'schema': 3, 'parentReceipt': parent_ref,
               'profiles': {'3': parent['profiles']['3'], MIXED: record},
               'measurementProfiles': [MIXED, '3']}
    verify(receipt)
    with (directory / 'profile.json').open('x') as stream:
        json.dump(record, stream, indent=2)
    with (output / 'build.json').open('x') as stream:
        json.dump(receipt, stream, indent=2)
    print(str(output / 'build.json'), flush=True)


def decode(path):
    from PIL import Image
    data = path.read_bytes()
    magic = data[:4]
    if len(data) < 32 or magic not in (b'ZFR1', b'ZFR2', b'ZFR4', b'ZFR5'):
        raise RuntimeError('Invalid full-page renderer receipt')
    has_text = magic in (b'ZFR4', b'ZFR5')
    has_shadow = magic == b'ZFR5'
    maximum = 16 * 1024 * 1024 if has_shadow else 16 * 1024 * 1024 + 9252 + (128 * 1024 if has_text else 0)
    if len(data) > maximum:
        raise RuntimeError('Renderer receipt exceeds its existing output budget')
    kind, width, height, page, pages, note, size = struct.unpack_from('<7I', data, 4)
    offset, text_size, shadow_size = 32, 0, 0
    regions = None
    if magic != b'ZFR1':
        header = 44 if has_shadow else 40 if has_text else 36
        if len(data) < header:
            raise RuntimeError('Truncated renderer receipt')
        count, = struct.unpack_from('<I', data, 32)
        if count != 0xffffffff and count > 64:
            raise RuntimeError('Invalid raster-region count')
        if has_text:
            text_size, = struct.unpack_from('<I', data, 36)
            if text_size > 128 * 1024:
                raise RuntimeError('Bundled selection exceeds its existing receipt budget')
        if has_shadow:
            shadow_size, = struct.unpack_from('<I', data, 40)
            if shadow_size == 0:
                raise RuntimeError('Empty authored shadow coverage')
        offset = header + (0 if count == 0xffffffff else count * 16)
        if offset > len(data):
            raise RuntimeError('Truncated raster-region metadata')
        if count != 0xffffffff:
            regions = data[header:offset]
            for at in range(header, offset, 16):
                left, top, right, bottom = struct.unpack_from('<4f', data, at)
                if not (all(math.isfinite(x) for x in (left, top, right, bottom)) and
                        0 <= left < right <= 1 and 0 <= top < bottom <= 1):
                    raise RuntimeError('Invalid raster-region bounds')
    if kind != 1 or not (1 <= width <= 2800 and 1 <= height <= 2800 and width * height <= 8_000_000 and 0 <= page < pages <= 1024) or offset + note + size + text_size + shadow_size != len(data):
        raise RuntimeError('Renderer rejected workload or returned invalid metadata: ' + data[offset:offset + min(note, 512)].decode(errors='replace'))
    image_start = offset + note
    with Image.open(io.BytesIO(data[image_start:image_start + size])) as image:
        if image.size != (width, height):
            raise RuntimeError('PNG dimensions differ from receipt')
        pixels = hashlib.sha256(image.convert('RGBA').tobytes()).hexdigest()
    result = {'width': width, 'height': height, 'page': page, 'pages': pages, 'pixels': pixels,
              'note': data[offset:image_start].hex(),
              'rasterRegions': regions.hex() if regions is not None else None}
    text_start = image_start + size
    if text_size:
        text = data[text_start:text_start + text_size]
        if text[:4] not in (b'ZFT1', b'ZFT2', b'ZFT3'):
            raise RuntimeError('Invalid bundled selection receipt')
        result['pageText'] = hashlib.sha256(text).hexdigest()
    if has_shadow:
        shadow = data[text_start + text_size:]
        if len(shadow) < 33 or shadow[:8] != b'\x89PNG\r\n\x1a\n' or shadow[12:16] != b'IHDR' or shadow[24:26] != bytes((8, 6)):
            raise RuntimeError('Shadow coverage must be an RGBA8 PNG')
        with Image.open(io.BytesIO(shadow)) as image:
            if image.size != (width, height):
                raise RuntimeError('Shadow dimensions differ from receipt')
            result['shadowPixels'] = hashlib.sha256(image.convert('RGBA').tobytes()).hexdigest()
    return result


def measure(args):
    run_id = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S.%fZ') + '-' + str(os.getpid())
    output = args.output_dir.resolve()
    output.mkdir(parents=True, exist_ok=False)
    final = output / 'timings.json'
    partial = output / 'timings.partial.json'
    results = []
    conditions = {'driverSha256': digest(Path(__file__)), 'hostAdmission': 'none; observations only',
                  'hostBefore': host_observation()}
    save(partial, {'runId': run_id, 'status': 'running', 'conditions': conditions, 'results': results})
    try:
        measure_run(args, run_id, results, conditions)
    except BaseException as failure:
        final.unlink(missing_ok=True)
        conditions['hostAfter'] = host_observation()
        save(partial, {'runId': run_id, 'status': 'failed', 'conditions': conditions, 'error': f'{type(failure).__name__}: {failure}', 'results': results})
        raise
    partial.unlink(missing_ok=True)


def measure_run(args, run_id, results, conditions):
    output_dir = args.output_dir.resolve()
    receipt = json.loads(args.build_receipt.read_text())
    verify(receipt)
    labels = receipt['measurementProfiles'] if receipt['schema'] == 3 else ['s', '3']
    candidate, baseline = labels
    conditions['measurementProfiles'] = labels
    env = os.environ.copy()
    env.pop('CRAFT_FONTS_DIR', None)
    env.update(LC_ALL='C.UTF-8')
    conditions['rayonNumThreads'] = env.get('RAYON_NUM_THREADS')
    run_index = 0
    def run(profile, source, side, page):
        nonlocal run_index
        run_index += 1
        output = output_dir / ('receipt-' + str(run_index))
        files = receipt['profiles'][profile]['files']
        command = [files['liballrun.so']['path'], str(os.getpid()),
                   files['liballrender.so']['path'], str(KINDS[source.suffix[1:]]),
                   str(source.resolve()), str(output.resolve()), str(side), str(page)]
        host_before = host_observation()
        before = resource.getrusage(resource.RUSAGE_CHILDREN)
        start = time.perf_counter_ns()
        try:
            # Blocking wait avoids Python timeout polling quantizing short timings.
            result = subprocess.run(command, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            wall = time.perf_counter_ns() - start
            after = resource.getrusage(resource.RUSAGE_CHILDREN)
            host_after = host_observation()
            if result.returncode != 0:
                raise RuntimeError(f'{source.name}, profile {profile}: renderer exit {result.returncode}')
            decoded = decode(output)
            if decoded['page'] != page or max(decoded['width'], decoded['height']) > side:
                raise RuntimeError('Renderer returned the wrong page or output size')
            return {'wallNs': wall, 'cpuNs': round(((after.ru_utime + after.ru_stime) - (before.ru_utime + before.ru_stime)) * 1e9), 'image': decoded,
                    'host': {'before': host_before, 'after': host_after}}
        finally:
            output.unlink(missing_ok=True)
    for filename in receipt['fixtures']:
        source = Path(filename)
        for side in (1400, 128):
            first = {profile: run(profile, source, side, 0) for profile in labels}
            if first[candidate]['image'] != first[baseline]['image']:
                raise RuntimeError('First-page profile output mismatch: ' + filename)
            pages = [0, 1] if first[candidate]['image']['pages'] > 1 else [0]
            for page in pages:
                reference = first[candidate]['image'] if page == 0 else run(candidate, source, side, page)['image']
                trials = {profile: [] for profile in labels}
                for trial in range(args.trials):
                    for profile in (labels if trial % 2 == 0 else list(reversed(labels))):
                        measured = run(profile, source, side, page)
                        if measured['image'] != reference:
                            raise RuntimeError(f'Renderer output mismatch: {filename}, page {page}, profile {profile}')
                        trials[profile].append({key: measured[key] for key in ('wallNs', 'cpuNs', 'host')})
                row = {'fixture': filename, 'side': side, 'page': page, 'firstProcess': first if page == 0 else None,
                       'trials': trials, 'median': {profile: {key: statistics.median(t[key] for t in values) for key in ('wallNs', 'cpuNs')}
                                                   for profile, values in trials.items()}}
                results.append(row)
                save(output_dir / 'timings.partial.json', {'runId': run_id, 'status': 'running', 'conditions': conditions, 'results': results})
    verify(receipt)
    conditions['hostAfter'] = host_observation()
    save(output_dir / 'timings.json', {'runId': run_id, 'status': 'complete', 'conditions': conditions, 'build': receipt, 'trials': args.trials, 'results': results,
                                'limits': 'Host process/render timings, not disk-cold or UI/cache/Android performance; host observations qualify comparisons and do not invalidate completed measurements automatically.'})
    print(str(output_dir / 'timings.json'))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    make = commands.add_parser('build', help='Build only; no benchmark or packaged library changes')
    make.add_argument('--build-root', type=Path, required=True, help='Prepared isolated source tree with fresh native build namespaces')
    make.add_argument('--output-dir', type=Path, required=True, help='New directory for immutable profile evidence')
    make.add_argument('--jobs', type=int, help='Explicit Cargo job count; otherwise use the inherited environment or Cargo default')
    make.add_argument('--merman-source-root', type=Path)
    make.add_argument('--diagram-source-root', type=Path)
    make.add_argument('--cmake')
    extra = commands.add_parser('extend', help='Build only s-vello3 from a receipt-bound completed host cache')
    extra.add_argument('--build-receipt', type=Path, required=True)
    extra.add_argument('--variant', choices=(MIXED,), required=True)
    extra.add_argument('--output-dir', type=Path, required=True, help='New directory outside original source/evidence trees')
    timed = commands.add_parser('measure', help='Measure normally and record observed host conditions')
    timed.add_argument('--build-receipt', type=Path, required=True)
    timed.add_argument('--output-dir', type=Path, required=True, help='New directory; previous measurements remain untouched')
    timed.add_argument('--trials', type=int, choices=range(7, 31), default=7)
    args = parser.parse_args()
    if args.command == 'build' and args.jobs is not None and args.jobs < 1:
        parser.error('--jobs must be positive')
    if not sys.platform.startswith('linux'):
        parser.error('Run on the Linux build host')
    for name in ('merman_source_root', 'diagram_source_root'):
        value = getattr(args, name, None)
        if value is not None:
            setattr(args, name, value.resolve(strict=True))
    if getattr(args, 'cmake', None) and '/' in args.cmake:
        args.cmake = str(Path(args.cmake).resolve(strict=True))
    # Separate adapter ownership lock: the canonical subprocess owns its own native build.lock.
    if args.command == 'extend':
        lock = Path(json.loads(args.build_receipt.read_text())['sourceRoot']) / '.compare-renderer.lock'
    else:
        lock = args.build_root / '.compare-renderer.lock' if args.command == 'build' else args.build_receipt.with_suffix('.lock')
    with lock.open('a') as held:
        fcntl.flock(held, fcntl.LOCK_EX | fcntl.LOCK_NB)
        {'build': build, 'extend': extend, 'measure': measure}[args.command](args)


if __name__ == '__main__':
    main()
