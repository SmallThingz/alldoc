"""Timer-only adapter of pinned d12a materialization. Called under the runner's sole lock."""
import json
import os
from pathlib import Path
import runpy
import stat
from guard_roles import HERE, emit, pin, read, require, verify


def prepare(bindings, name, acceptance):
    arm = bindings['arms'][name]
    stage, output = Path(arm['stage']), Path(arm['appOutput'])
    require(not os.path.lexists(stage) and not os.path.lexists(output), 'Refuse preexisting arm source/output')
    base = read(bindings['baseSource'])
    require(base['stagingRoot'] == bindings['baseStage'] and base['publishedCommit'] == bindings['baseCommit'],
            'f8 source authority differs')
    verify(bindings['recipeCode']['materializer'])
    legacy = runpy.run_path(bindings['recipeCode']['materializer']['path'])
    source = dict(base)
    source.update(stagingRoot=str(stage), run=arm['phase'], oldStage=bindings['baseStage'],
                  sharedAppBuild=str(output), sourceView='immutable f8 plus exact private Pages-only overlay; fresh qualification', effectivePrivateUiBuild=arm['uiOutput'],
                  bindings=pin(HERE / 'BINDINGS.json'), timerArm=name)
    files, old = [], []
    overlay = arm['overlay']
    require(overlay['target'] == 'app/src/main/java/app/smallthingz/alldoc/ui/NativeReaderPages.kt',
            'Only Pages may differ from f8')
    verify(overlay['source'])
    for original in base['files']:
        relative = original['relativePath']
        donor = Path(bindings['baseStage']) / relative
        expected = original['expected']
        actual = legacy['file_record'](donor)
        legacy['verify_pin'](actual, expected, donor)
        require(actual['mode'] == expected['mode'], 'f8 input mode differs')
        physical = legacy['physical'](donor)
        require(physical['bytes'] == expected['bytes'], 'Physical f8 input size differs')
        old.append(dict(relativePath=relative, path=str(donor), **expected))
        row = dict(original, target=str(stage / relative), donor=dict(path=str(donor),
                   sha256=expected['sha256'], **physical))
        if original['method'] != 'private-svg-checkout':
            row.update(method='hardlink-immutable', origin='immutable-f8-input')
        if relative == overlay['target']:
            require(all(expected[k] == overlay['preimage'][k] for k in ('bytes', 'sha256')),
                    'Pages f8 preimage differs')
            row.update(method='exclusive-copy', origin='private-timer-overlay',
                       expected=dict(overlay['postimage'], mode=expected['mode']), donor=overlay['source'])
        files.append(row)
    require(sum(r['origin'] == 'private-timer-overlay' for r in files) == 1, 'Require one new Pages leaf')
    source.update(files=files, inputCount=len(files), oldStageInputs=old,
                  androidSvgDonor=str(Path(bindings['baseStage']) / 'upstream/androidsvg'))
    config = HERE / 'arms' / name
    config.mkdir(parents=True, exist_ok=False)
    emit(config, 'SOURCE-PINS.json', source)
    resource = dict(sourcePins=pin(config / 'SOURCE-PINS.json'), sourceEstimate=dict(
        copiedInputRoundedBytes=((overlay['postimage']['bytes'] + 4095) // 4096) * 4096))
    emit(config, 'RESOURCE.json', resource)
    output.mkdir(mode=0o700)
    require(output.resolve() == output, 'Private APP output alias')
    # Retain the maintained stage/old-close/producer checks; no old APP build alias survives.
    function = legacy['stage']
    function.__globals__.update(PROPOSAL=config, SOURCE=config / 'SOURCE-PINS.json',
                                RESOURCE=config / 'RESOURCE.json', PROOF_HELPER=Path(bindings['proofHelper']['path']))
    function(source, resource, acceptance)
    # The maintained materializer verifies its old R6 alias. Rewire ONLY that new symlink,
    # before any task, to independent mutable UI packaging output; retained Kotlin stays read-only.
    ui_output = Path(arm['uiOutput'])
    require(not os.path.lexists(ui_output), 'Fresh UI output already exists')
    ui_output.mkdir(mode=0o700)
    alias = stage / 'build/native-ui'
    require(alias.is_symlink() and os.readlink(alias) == source['newUiBuild'], 'Only own just-created R6 alias may change')
    alias.unlink()
    alias.symlink_to(ui_output, target_is_directory=True)
    emit(config, 'OUTPUT-WIRING.json', dict(stage=str(stage),appOutput=str(output),
         uiOutput=str(ui_output),retainedKotlinDestination=bindings['uiProducer']['physicalDestination'],
         freshAlias=str(alias),oldAliasTarget=source['newUiBuild'],oldFilesModified=False))
    for relative, physical in bindings['prerequisiteAliases'].items():
        alias, destination = stage / relative, Path(physical)
        require(not os.path.lexists(alias) and destination.is_dir() and destination.resolve() == destination,
                'Read-only prerequisite alias differs')
        alias.parent.mkdir(parents=True, exist_ok=True)
        alias.symlink_to(destination, target_is_directory=True)
    # Use exact existing fixture files as task inputs; no new extraction or test source edits.
    kotlin = [r for r in bindings['focusedSources'] if r['path'].endswith('.kt')]
    java = [r for r in bindings['focusedSources'] if r['path'].endswith('.java')]
    require(len(kotlin) == 10 and len(java) == 3, 'Require exact13-source Timer closure')
    for row in bindings['focusedSources']: verify(row)
    focused = read(bindings['focusedMaps'][name])
    require(focused['checkout'] == str(stage) and focused['phase'] == arm['phase'] and
            focused['kotlinSources'] == kotlin and focused['javaSources'] == java,
            'Static exact focused map differs from materialization')
    return dict(source=pin(config / 'SOURCE-PINS.json'), materialization=pin(config / 'MATERIALIZATION.json'),
                focused=bindings['focusedMaps'][name], wiring=pin(config / 'OUTPUT-WIRING.json'), arm=name, acceptance=acceptance)
