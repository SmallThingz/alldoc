#!/usr/bin/env python3
"""SOURCE ONLY: one admitted phase02 from the exact closed, empty-output phase01."""
import argparse
import copy
import fcntl
import hashlib
import json
import os
from pathlib import Path
import sys
import types

sys.dont_write_bytecode = True
HERE = Path(__file__).resolve().parent
SCOPE = 'primary-0fe-closed-empty-stage-phase02-source'
GUARD = dict(path='/workspace/alldoc/.work/source-proposals/primary-0fe-current-app-consumer-prep-20261204/input_guard.py',
             bytes=15328, sha256='6f182541a80348751f08f54c283c7acf3158fd990add392aa88e98850726ebfd')


def verified_source(row):
    path = Path(row['path'])
    if not path.is_file() or path.resolve(strict=True) != path:
        raise RuntimeError('Physical pinned source required')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read(row['bytes'] + 1)
        after = os.fstat(stream.fileno())
    named = path.stat()
    keys = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    if (len(raw) != row['bytes'] or hashlib.sha256(raw).hexdigest() != row['sha256'] or
            not all(getattr(before, k) == getattr(after, k) == getattr(named, k) for k in keys)):
        raise RuntimeError('Pinned source buffer changed')
    return raw


def load_module(name, row):
    # Load the exact verified buffer, not a stale .pyc. No bytecode/cache writes.
    module = types.ModuleType(name)
    module.__file__ = row['path']
    sys.modules[name] = module
    exec(compile(verified_source(row), row['path'], 'exec'), module.__dict__)
    return module


def approve(args, g):
    council_pin = g.argument_pin(args.acceptance, args.acceptance_sha256)
    council = g.read(council_pin)
    source_pin = g.pin(HERE/'SOURCE-PINS.json')
    source = g.read(source_pin)
    g.require(council['decision'] == 'ACCEPT' and council['scope'] == SCOPE and
              council['sourceManifest'] == source_pin and council['sha256']['SOURCE-PINS.json'] == source_pin['sha256'],
              'Exact continuation source council required')
    for name, row in source['bundle'].items():
        g.require(g.verify(row)['sha256'] == council['sha256'][name], 'Continuation source differs: '+name)
    binding_pin = g.argument_pin(HERE/'CONTINUATION.json', args.bindings_sha256)
    g.require(binding_pin == source['bundle']['CONTINUATION.json'], 'Continuation binding differs')
    binding = g.read(binding_pin)
    inputs_pin = g.argument_pin(args.inputs, args.inputs_sha256)
    g.require(inputs_pin == source['bundle']['ACTUAL-INPUTS.json'], 'Exact phase02 input sidecar required')
    inputs = g.read(inputs_pin)
    g.require(inputs['scope'] == SCOPE and inputs['continuationBindings'] == binding_pin and
              inputs['baseActualInputs'] == binding['baseActualInputs'] and
              inputs['sourceIdentity'] == binding['sourceIdentity'] and
              inputs['compile'] is None and inputs['outputByteProof'] is None,
              'Continuation input source/output boundaries differ')
    old_args = copy.copy(args)
    old_args.acceptance = Path(binding['baseCouncil']['path'])
    old_args.acceptance_sha256 = binding['baseCouncil']['sha256']
    old_args.actual_inputs = Path(binding['baseActualInputs']['path'])
    old_args.actual_inputs_sha256 = binding['baseActualInputs']['sha256']
    b, old_council = g.approved(old_args)
    g.require(old_council == binding['baseCouncil'] and b['sealedBindings'] == binding['baseBindings'] and
              g.pin(Path(binding['baseBindings']['path']).parent/'SOURCE-PINS.json') == binding['baseSourceManifest'] and
              b['actualInputPin'] == binding['baseActualInputs'] and b['sourceIdentity'] == binding['sourceIdentity'] and
              b['buildPhase'] == binding['priorPhase'] and b['actualStageMaterialization'] == binding['materialization'] and
              b['actualStageRelease'] == binding['materializationRelease'] and
              b['actualScopedInputs'] == binding['scopedInputs'], 'Original stage/source authority differs')
    original = g.read(binding['priorResolvedBindings'])
    g.require(original == b, 'Baseline actual source/config is no longer the admitted phase01 configuration')
    b['buildPhase'] = binding['newPhase']
    env = b['command']['environment']
    env['ALLDOC_NATIVE_UI_TRACE_DIR'] = b['buildPhase']
    env['TMPDIR'] = b['buildPhase']+'/jvm-tmp'
    env['JAVA_TOOL_OPTIONS'] = '-Djava.io.tmpdir='+env['TMPDIR']
    b['baseActualInputPin'] = b['actualInputPin']
    b['actualInputPin'] = inputs_pin
    b['continuation'] = dict(sourceManifest=source_pin, council=council_pin, bindings=binding_pin,
                             actualInputs=inputs_pin, baseActualInputs=binding['baseActualInputs'],
                             closure=binding['priorClosure'], stageAuthority='ORIGINAL_MATERIALIZATION_NOT_THIS_BRIDGE')
    return b, binding, council_pin, source_pin


def prior_state(g, binding):
    closure = g.read(binding['priorClosure'])
    phase = Path(binding['priorPhase'])
    rows = closure['phaseFiles']
    g.require(len(rows) == closure['fileMembershipCount'] == 12 and
              len({r['path'] for r in rows}) == 12 and all(Path(r['path']).parent == phase for r in rows),
              'Original phase catalogue differs')
    expected = {Path(r['path']).name for r in rows} | {'jvm-tmp'}
    g.require(phase.resolve(strict=True) == phase and {p.name for p in phase.iterdir()} == expected,
              'Original phase membership changed')
    retained = [g.guarded(row) for row in rows]
    tmp = phase/'jvm-tmp'; state = tmp.stat(); wanted = binding['priorTemporaryDirectory']
    g.require(tmp.is_dir() and tmp.resolve(strict=True) == tmp and not list(tmp.iterdir()) and
              state.st_dev == wanted['device'] and state.st_ino == wanted['inode'] and
              state.st_mode == wanted['mode'] and state.st_mtime_ns == wanted['mtimeNs'], 'Original empty temporary directory changed')
    result = g.read(closure['phaseResult']); release = g.read(closure['phaseRelease'])
    terminal = g.read(result['terminal']); after = g.read(closure['guardsAfter'])
    by_name = {Path(r['path']).name:r for r in rows}
    processes = g.read(by_name['PROCESS-READBACK-AFTER.json'])
    g.require(result['status'] == 'FAILED_NO_AUTOMATIC_RETRY' and result['exitCode'] == result['gradleExitCode'] ==
              terminal['exitCode'] == 1 and result['terminal'] == by_name['ACTUAL-TERMINAL.json'] and
              release['released'] is True and release['result'] == closure['phaseResult'] and
              result['guardsAfter'] == closure['guardsAfter'] == by_name['GUARDS-AFTER.json'] and after['matches'] is True and
              processes['observed'] == processes['unreadablePids'] == [] and
              result['sourceIdentity'] == binding['sourceIdentity'], 'Original failed transaction is not closed')
    log = Path(by_name['command.log']['path']).read_text(errors='replace')
    g.require(not any(line.startswith('> Task ') for line in log.splitlines()), 'Original attempt reached task bodies')
    return dict(files=retained, baseActualInputs=g.guarded(binding['baseActualInputs']),
                materialization=g.guarded(binding['materialization']), materializationRelease=g.guarded(binding['materializationRelease']),
                scopedInputs=g.guarded(binding['scopedInputs']), temporary=dict(device=state.st_dev, inode=state.st_ino, mode=state.st_mode,
                mtimeNs=state.st_mtime_ns), closure=g.verify(binding['priorClosure']))


def materialization_and_roots(g, binding, b, require_empty):
    prior = g.read(binding['materialization']); release = g.read(binding['materializationRelease'])
    scoped = g.read(binding['scopedInputs'])
    g.require(prior['status'] == 'PRIMARY_0FE_APP_STAGE_MATERIALIZED' and prior['exitCode'] == 0 and
              prior['bindings'] == binding['baseBindings'] and prior['council'] == binding['baseCouncil'] and
              prior['sourceIdentity'] == scoped['sourceIdentity'] == b['sourceIdentity'] and
              prior['scopedInputs'] == binding['scopedInputs'] and len(scoped['files']) == prior['inputCount'] == 1494 and
              scoped['projectCommit'] == b['projectCommit'] and scoped['projectTree'] == b['projectTree'] and
              prior['native4'] == b['native4'] and prior['actualUiSourceReceipt'] == b['actualUiSourceReceipt'] and
              release['released'] is True and release['result'] == binding['materialization'] and
              g.read(prior['guardsAfter'])['matches'] is True,
              'Original Mat/scoped/source authority differs; bridge did not materialize')
    closure = g.read(binding['priorClosure'])
    roots = []
    for row in closure['emptyOutputReadback']:
        path = Path(row['path']); info = path.stat()
        key = next((k for k in ('appOutput','uiOutput') if b[k] == str(path)), None)
        g.require(key is not None and path.is_dir() and path.resolve(strict=True) == path and
                  info.st_dev == row['device'] == prior['outputRoots'][key]['device'] and
                  info.st_ino == row['inode'] == prior['outputRoots'][key]['inode'], 'Output root identity changed')
        if require_empty:
            g.require(not list(path.iterdir()), 'Continuation only admits still-empty output roots')
        roots.append(dict(path=str(path), device=info.st_dev, inode=info.st_ino))
    g.require({r['path'] for r in roots} == {b['appOutput'],b['uiOutput']}, 'Exact APP/UI output roots required')
    return roots


def own_snapshot(g, source_pin, council_pin):
    source = g.read(source_pin)
    return dict(source=g.guarded(source_pin), council=g.guarded(council_pin),
                bundle=[g.guarded(row) for row in source['bundle'].values()])


def main(args):
    g = load_module('input_guard', GUARD)
    b, binding, council, source_pin = approve(args, g)
    core = load_module('primary0fe_retained_core', binding['baseDriver'])
    phase = Path(binding['newPhase']); original = Path(binding['priorPhase'])
    g.require(phase != original and phase.parent == original.parent and not os.path.lexists(phase), 'Absent sibling phase02 required')
    result = dict(status='FAILED_NO_AUTOMATIC_RETRY', exitCode=1, gradleExitCode=None,
                  sourceIdentity=b['sourceIdentity'], continuation=b['continuation'],
                  scope='COMPILE_ONLY_UI_APP_KOTLIN_JAVA_JAR', originalFailurePreserved=True,
                  apkProduced=False, testsExecuted=False, signingExecuted=False, runtimeVerified=False)
    before = staged = prior = own = roots = resolved = proof = None
    owned = False
    with Path(b['lock']).open('rb') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            prior = prior_state(g, binding)
            roots = materialization_and_roots(g, binding, b, True)
            ui = g.ui_receipt(args, b)
            processes = core.compiler_processes()
            g.require(processes['observed'] == processes['unreadablePids'] == [], 'Observed/unreadable compiler admission')
            g.require(not os.path.lexists(phase) and phase.parent.resolve(strict=True) == phase.parent, 'Fresh physical sibling required')
            phase.mkdir(mode=0o700); owned = True
            (phase/'jvm-tmp').mkdir(mode=0o700)
            resolved = g.emit(phase, 'RESOLVED-BINDINGS.json', b)
            resource = g.resource_admission(args, b, 'compile-ui-app', phase, resolved)
            b['resolvedBindingPin'] = resolved
            g.emit(phase, 'LOCK.json', dict(pid=os.getpid(), acquired=True, mode='LOCK_EX|LOCK_NB',
                council=council, continuation=b['continuation'], resourceAdmission=resource, resolvedBindings=resolved))
            before = g.snapshot(b); staged = g.staged_inputs(b); own = own_snapshot(g, source_pin, council)
            g.emit(phase, 'GUARDS-BEFORE.json', dict(guards=before, stagedInputs=staged, prior=prior, own=own, roots=roots))
            compiled, proof = core.compile_once(b, phase, council, resource, ui, binding['materialization'], lock.fileno())
            result.update(compiled)
        except BaseException as error:
            result['firstFailure'] = type(error).__name__+': '+str(error)
        finally:
            try:
                if owned and before is not None:
                    try:
                        after = g.snapshot(b); after_staged = g.staged_inputs(b)
                        after_prior = prior_state(g, binding); after_own = own_snapshot(g, source_pin, council)
                        after_roots = materialization_and_roots(g, binding, b, False)
                        matches = (after == before and after_staged == staged and after_prior == prior and
                                   after_own == own and after_roots == roots and g.verify(resolved) == resolved)
                        result['guardsAfter'] = g.emit(phase, 'GUARDS-AFTER.json', dict(guards=after, stagedInputs=after_staged,
                            prior=after_prior, own=after_own, roots=after_roots, matches=matches))
                        if not matches:
                            result.update(status='GUARD_CLOSURE_FAILURE', guardError='Original/source/stage/bridge/root identity changed')
                    except BaseException as error:
                        result.update(status='GUARD_CLOSURE_FAILURE', guardError=repr(error))
                if proof is not None and 'firstFailure' not in result and 'guardError' not in result:
                    try:
                        result['actualProvenance'] = core.actual_provenance(b, phase, result, proof, ui, binding['materialization'])
                        result['continuationProvenance'] = g.emit(phase, 'CONTINUATION-PROVENANCE.json',
                            dict(baseActualProvenance=result['actualProvenance'], continuation=b['continuation'],
                                 sourceIdentity=b['sourceIdentity'], originalMaterialization=binding['materialization'],
                                 stageProducedBy='ORIGINAL_MATERIALIZER_NOT_THIS_CONTINUATION',
                                 scope='SOURCE_COMPILED_NOT_RUNTIME_NOT_APK'))
                        result['status'] = 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK'
                    except BaseException as error:
                        result['firstFailure'] = repr(error)
                if owned:
                    terminal_path = phase/'ACTUAL-TERMINAL.json'
                    if terminal_path.is_file():
                        result['terminal'] = g.pin(terminal_path)
                        result['gradleExitCode'] = g.read(result['terminal'])['exitCode']
                    success = (result['status'] == 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK' and
                               result['gradleExitCode'] == 0 and 'firstFailure' not in result and 'guardError' not in result)
                    result['exitCode'] = 0 if success else 1
                    if not success and result['status'] == 'SOURCE_COMPILED_NOT_RUNTIME_NOT_APK':
                        result['status'] = 'FAILED_NO_AUTOMATIC_RETRY'
                    g.emit(phase, 'RESULT.json', result)
            finally:
                fcntl.flock(lock, fcntl.LOCK_UN)
                if owned:
                    g.emit(phase, 'LOCK-RELEASED.json', dict(pid=os.getpid(), released=True,
                        result=g.pin(phase/'RESULT.json') if (phase/'RESULT.json').is_file() else None))
    print(json.dumps(dict(phase=str(phase), **result)))
    return result['exitCode']


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--bindings-sha256', required=True)
    parser.add_argument('--inputs', type=Path, required=True)
    parser.add_argument('--inputs-sha256', required=True)
    parser.add_argument('--resource-admission', type=Path, required=True)
    parser.add_argument('--resource-admission-sha256', required=True)
    raise SystemExit(main(parser.parse_args()))
