"""Optional retirement of successful direct SDK outputs under the driver's generation lock."""
from contextlib import ExitStack
import errno
import hashlib
import json
import os
from pathlib import Path
import stat

import sdk_recipes as r


def _physical(path):
    p = Path(path)
    r.need(p.is_absolute() and p.resolve(strict=True) == p and str(p) == str(path),
           'Physical canonical path required')
    return p


def _generation(node):
    r.need(stat.S_ISREG(node.st_mode) and node.st_uid == os.getuid() and node.st_nlink == 1
           and node.st_mode & 0o022 == 0,
           'Owned single-link regular output required')
    return dict(device=node.st_dev, inode=node.st_ino, bytes=node.st_size, mode=node.st_mode,
                uid=node.st_uid, gid=node.st_gid, nlink=node.st_nlink, mtimeNs=node.st_mtime_ns, ctimeNs=node.st_ctime_ns)


def _directory(stack, path, private=False):
    fd = os.open(_physical(path), os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    stack.callback(os.close, fd)
    node = os.fstat(fd)
    r.need(os.path.samestat(node, path.lstat()) and node.st_uid == os.getuid()
           and node.st_mode & (0o077 if private else 0o022) == 0, 'Unsafe output directory')
    return fd


def _check_bytes(stream, row):
    stream.seek(0)
    digest = hashlib.sha256()
    for block in iter(lambda: stream.read(1024 * 1024), b''):
        digest.update(block)
    r.need(digest.hexdigest() == row['sha256'], 'Output digest differs')


def _held_output(stack, row):
    path = _physical(row['path'])
    parent = _directory(stack, path.parent)
    fd = os.open(path.name, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW, dir_fd=parent)
    stream = stack.enter_context(os.fdopen(fd, 'rb'))
    generation = _generation(os.fstat(fd))
    r.need(type(row['bytes']) is int and generation['bytes'] == row['bytes'], 'Output size differs')
    _check_bytes(stream, row)
    r.need(_generation(os.fstat(fd)) == generation
           and _generation(path.lstat()) == generation, 'Changed output bytes or generation')
    return parent, stream, generation


def output_generation(row):
    """Producer captures the closed output before its context is published."""
    with ExitStack() as stack:
        return _held_output(stack, row)[2]


def _require_closed(binding, stage, result, context, launch):
    r.need(result['kind'] == context['kind'] == launch['kind'] == binding['kind'] == r.KIND
           and result['status'] == 'DIRECT_SDK_STAGE_CLOSED0' and result['errors'] == []
           and type(result['exitCode']) is int and result['exitCode'] == 0 and result['guardsMatch'] is True
           and result['stage'] == context['stage'] == launch['stage'] == stage
           and result['cohort'] == context['cohort'] == launch['cohort'] == binding['cohort']
           and launch['sourceFiles'] == context['sourceFiles'] == binding['sourceFiles']
           and context['predecessorReceipts'] == launch['predecessors'], 'Foreign or incomplete closure')


def _closed(binding, stage, read_closed):
    result, context = read_closed(binding['predecessors'][stage], stage, binding['cohort'])
    launch = r.read(result['bindings'])
    _require_closed(binding, stage, result, context, launch)
    return launch, context, result


def _edge(context, name, receipts):
    r.need(context['predecessorReceipts'][name] == receipts[name], 'Mixed predecessor chain: ' + name)


def _output(context, launch, role, relative, row):
    origin = Path(launch['phase'])
    r.need(context['role'] == role and context['derivedOutputPhase'] == str(origin)
           and origin.is_absolute() and str(origin / relative) == row['path']
           and set(row) == {'path', 'bytes', 'sha256'}, 'Not the exact original derived output')
    return context['retirementGenerations'][row['path']]


def _input_rows(role, program, dex, assembled, unsigned, launches):
    jar = program['program']['file']
    generations = {jar['path']: _output(program, launches[0], role, 'program.jar', jar)}
    files = dex['dexFiles']
    r.need(dex['program']['file'] == assembled['program']['file'] == jar
           and assembled['role'] == role and assembled['unsigned']['file'] == unsigned
           and assembled['looseDexFiles'] == files and files
           and set(files) == {'classes.dex'} | {f'classes{i}.dex' for i in range(2, len(files)+1)}
           and {n for n in assembled['unsigned']['entries'] if n.endswith('.dex')} == set(files),
           'Programme/DEX/inspected assembly membership differs')
    for name, row in files.items():
        member = assembled['unsigned']['entries'][name]
        r.need(all(member[k] == row[k] for k in ('bytes', 'sha256')), 'Inspected DEX member differs')
        generations[row['path']] = _output(dex, launches[1], role, 'dex/' + name, row)
    return [jar, *files.values()], generations


def _aligned_row(role, sign, launch, unsigned, apk):
    carry = sign['fullZipPayloadCarry'][role]
    r.need(set(sign['signedRoles']) == set(sign['fullZipPayloadCarry']) == {role}
           and carry['unsigned'] == apk['file'] == unsigned and carry['signed'] == sign['signedRoles'][role]
           and carry['signed']['path'] == str(Path(launch['phase']) / (role.lower()+'-signed.apk'))
           and carry['v2'] is True and carry['v3'] is True
           and carry['certificateSha256'] == launch['signing']['certificateSha256'] ==
           '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
           and apk['entries'] and carry['allZipEntries'] == apk['entries'], 'Own SIGN/cert/ALL carry required')
    row = carry['aligned']
    return row, _output(sign, launch, role, role.lower()+'-aligned.apk', row)


def _paths(value):
    """Walk metadata only, including literal compiler friend/class paths and map keys."""
    if isinstance(value, dict):
        for key, child in value.items():
            yield from _paths(key)
            yield from _paths(child)
    elif isinstance(value, (list, tuple)):
        for child in value:
            yield from _paths(child)
    elif isinstance(value, str):
        if value.startswith('/'):
            yield value
        argument = value.partition('=')[2] if '=' in value else value
        for entry in argument.split(os.pathsep):
            for item in entry.split(','):
                if item.removeprefix('@').startswith('/'):
                    yield item.removeprefix('@')


def _protected(binding, cohort, launches):
    # Read only named metadata schemas. Pins in these records describe source/compiled inputs.
    yield from _paths(cohort)
    yield from _paths(r.read(cohort['sourceSnapshot']))
    for role, item in cohort['roles'].items():
        producer = item['producer']
        if role == 'APP' and producer.get('kind') == 'ORIGINAL_POST_ADOPTION_FULL_APP_KOTLIN_DIRECTORY':
            app_binding = r.read(producer['appBinding'])
            closure = r.read(app_binding['closure'])
            yield from _paths(app_binding)
            yield from _paths(closure)
            metadata = [closure['sourceInputs'], closure['result']]
        elif role == 'TEST' and producer.get('kind') == 'ORIGINAL_POST_ADOPTION_FULL_TEST_KOTLIN_DIRECTORY':
            closure = r.read(producer['closure'])
            yield from _paths(closure)
            metadata = [producer['inputManifest'], producer['start'], producer['collection'],
                        producer['appBinding'], closure['result']]
        else:
            metadata = [producer[k] for k in ('bindings', 'inputManifest', 'result')]
        for pin in metadata:
            yield from _paths(r.read(pin))
        if role in ('APP', 'TEST'):
            yield from _paths(r.read(item['javaAssociation']))
    seen = set()
    for launch in [binding, *launches]:
        yield from _paths({key: value for key, value in launch.items()
                           if key not in ('phase', 'environment')})
        proofs = [x['currentSourceAssociation'] for x in launch.get('program', {}).get('projects', [])]
        proofs.extend(x['currentOriginAssociation'] for x in launch.get('resources', {}).values())
        for role, graph in launch.get('runtime', {}).items():
            if role in ('APP', 'TEST'):
                proofs.append(graph['externalJoin' if role == 'APP' else 'externalDelta'])
        for proof in proofs:
            identity = (proof['path'], proof['sha256'])
            if identity not in seen:
                seen.add(identity)
                yield from _paths(r.read(proof))


def _require_unreserved(parents, paths, ancestor_ids, physical):
    r.need(not parents.intersection(paths) and not physical.intersection(ancestor_ids),
           'Protected input, directory or physical alias')


def _exclude_reserved(target, paths, physical):
    # Compare names, resolved aliases and physical identities of the target and its ancestors.
    p = Path(target)
    parents = {p, *p.parents}
    ancestor_ids = {(node.st_dev, node.st_ino) for node in (q.stat() for q in parents)}
    _require_unreserved(parents, paths, ancestor_ids, physical)


def _stage_names(binding, stage):
    inputs = stage == 'RETIRE_INPUTS'
    r.need(stage == binding['stage'] and stage in
           ('RETIRE_INPUTS', 'RETIRE_ALIGNED_APP', 'RETIRE_ALIGNED_TEST'), 'Unknown retirement stage')
    names = ['INSPECT_UNSIGNED', 'APP', 'TEST']
    producers = []
    if inputs:
        for role in ('APP', 'TEST'):
            names.extend(('PLAN_'+role, 'D8_'+role, 'PROGRAM_'+role))
            producers.extend(('PROGRAM_'+role, 'D8_'+role))
    else:
        role = stage.rsplit('_', 1)[1]
        names.append('SIGN_APP')
        if role == 'TEST':
            names.append('SIGN_TEST')
        producers.append('SIGN_'+role)
    return inputs, names, producers


def _derive(binding, stage, read_closed):
    inputs, names, producers = _stage_names(binding, stage)
    receipts = binding['predecessors']
    r.need(set(names) == set(receipts), 'Unexpected or missing retirement predecessor')
    stages = {name: _closed(binding, name, read_closed) for name in names}
    inspect = stages['INSPECT_UNSIGNED'][1]
    pair = {role:receipts[role] for role in ('APP', 'TEST')}
    app, test = stages['APP'][1], stages['TEST'][1]
    r.need(inspect['signed'] is False and set(inspect['roles']) == set(pair)
           and inspect['pairCheckpoints'] == pair and test['appCheckpoint'] == pair['APP']
           and test['appProgrammeCheckpoint'] == app['programmeCheckpoint']
           and test['appProgrammeFile'] == app['program']['file'], 'Different inspected pair or APP classpath')
    targets, generations, reserved = [], {}, []
    for role, unsigned in inspect['roles'].items():
        launch, assembled, _ = stages[role]
        _edge(inspect, role, receipts)
        r.need(assembled['role'] == role and unsigned == assembled['unsigned']['file']
               and unsigned['path'] == str(Path(launch['phase']) / (role.lower()+'-unsigned.apk')),
               'Different inspected unsigned pair')
        r.verify(unsigned)
        reserved.extend((launch['phase'], unsigned['path']))
        reserved.extend(_paths(assembled['resources']))
        if not inputs:
            reserved.extend(_paths([assembled['program']['file'], assembled['looseDexFiles']]))
        if inputs:
            member_plan = 'PLAN_'+role
            d8, program = 'D8_'+role, 'PROGRAM_'+role
            _edge(assembled, member_plan, receipts)
            _edge(stages[member_plan][1], d8, receipts)
            _edge(stages[d8][1], program, receipts)
            r.need(assembled['programmeCheckpoint'] == receipts[program], 'Different programme checkpoint')
            if role == 'TEST':
                _edge(stages[d8][1], 'PROGRAM_APP', receipts)
                _edge(stages[d8][1], 'APP', receipts)
            rows, ids = _input_rows(role, stages[program][1], stages[d8][1], assembled, unsigned,
                                    (stages[program][0], stages[d8][0]))
            targets.extend(rows)
            generations.update(ids)
        elif 'SIGN_'+role in stages:
            sign_launch, sign, _ = stages['SIGN_'+role]
            _edge(sign, 'INSPECT_UNSIGNED', receipts)
            r.need(sign['inspectionCheckpoint'] == receipts['INSPECT_UNSIGNED'] and sign['pairCheckpoints'] == pair,
                   'Different signing inspection or pair')
            if role == 'TEST':
                _edge(sign, 'SIGN_APP', receipts)
            row, generation = _aligned_row(role, sign, sign_launch, unsigned, assembled['unsigned'])
            signed = sign['signedRoles'][role]
            r.verify(signed)
            reserved.append(signed['path'])
            if 'SIGN_'+role in producers:
                targets.append(row)
                generations[row['path']] = generation
            else:
                reserved.append(row['path'])
    r.need(len(generations) == len(targets), 'Duplicate derived output')
    if inputs:
        storage = inspect['derivedStorage']['INPUTS']
        r.need(storage['state'] == 'PRESENT_VERIFIED' and storage['files'] == sorted(targets, key=lambda x:x['path']),
               'Inspected raw input set differs')
    reserved = set(reserved)
    reserved.update(_protected(binding, r.read(binding['cohort']), [v[0] for v in stages.values()]))
    for _, _, result in stages.values():
        reserved.update(_paths(result))
    paths, physical = set(), set()
    for raw in reserved:
        p = Path(raw)
        paths.add(p)
        # Missing historical paths are still reserved by canonical name.
        try:
            paths.add(p.resolve(strict=False))
            node = p.stat()
        except OSError as exc:
            if exc.errno not in (errno.ENOENT, errno.ENOTDIR, errno.ENAMETOOLONG):
                raise
            continue
        physical.add((node.st_dev, node.st_ino))
    for row in targets:
        _exclude_reserved(_physical(row['path']), paths, physical)
    return sorted(targets, key=lambda x:x['path']), [receipts[n] for n in producers], generations


def derived_targets(binding, stage, read_closed):
    targets, producers, _ = _derive(binding, stage, read_closed)
    return targets, producers


def _require_captured(original, opened, named):
    # An atomic move may advance ctime. All other fields and both post-move views must match.
    r.need(opened == named and opened == dict(original, ctimeNs=opened['ctimeNs']),
           'Captured foreign entry: KEEP')


def _require_absent(directory_fd, name):
    try:
        os.stat(name, dir_fd=directory_fd, follow_symlinks=False)
    except FileNotFoundError:
        return
    raise ValueError('Expected absent directory entry: ' + name)


def _record(journal, event, row, captured, sync):
    raw = (json.dumps(dict(event=event, file=row, capture=captured), sort_keys=True)+'\n').encode()
    r.need(journal.write(raw) == len(raw), 'Short retirement journal write')
    sync(journal.fileno())


def _require_consumer(record, bindings_pin, command_pin, pid, stage, targets, producers, inspection, code):
    fields = {'kind', 'bindings', 'command', 'operatorPid', 'stage', 'targets', 'producerClosures',
              'inspectionClosure', 'code', 'knownExternalRawReaders', 'wholeKnownReaderSetReconciled',
              'futureRawReadPolicy'}
    r.need(set(record) == fields and record['command'] == command_pin
           and type(record['operatorPid']) is int and record['operatorPid'] > 0,
           'Different command, ambiguous reader assertion or non-actual operator')
    r.require_last_consumer(record, bindings_pin, pid, stage, targets, producers, inspection, code)


def retire_stage(binding, stage, phase, bindings_pin, read_closed, consumer_pin, command_pin):
    phase = _physical(phase)
    r.need(str(phase) == binding['phase'] and r.read(bindings_pin) ==
           {k:v for k, v in binding.items() if k != '_usedPredecessors'}
           and 'consumerClosure' not in binding, 'Current B/phase differs or cyclic consumer pin')
    targets, producers, generations = _derive(binding, stage, read_closed)
    _require_consumer(r.read(consumer_pin), bindings_pin, command_pin, os.getppid(), stage, targets,
                      producers, binding['predecessors']['INSPECT_UNSIGNED'], binding['sourceFiles'])
    protected = {_physical(row['path']) for row in (consumer_pin, command_pin, bindings_pin)}
    physical = {(node.st_dev, node.st_ino) for node in (p.stat() for p in protected)}
    for row in targets:
        _exclude_reserved(row['path'], protected, physical)
    with ExitStack() as stack:
        phase_fd = _directory(stack, phase, private=True)
        held = [_held_output(stack, row) for row in targets]
        for row, (_, _, observed) in zip(targets, held):
            r.need(observed == generations[row['path']] and observed['device'] == os.fstat(phase_fd).st_dev,
                   'Original producer generation or retirement filesystem differs')
        capture = phase/'retirement-capture'
        capture.mkdir(mode=0o700)
        capture_fd = _directory(stack, capture, private=True)
        plan = r.emit(phase/'RETIREMENT-PLAN.json', dict(bindings=bindings_pin, command=command_pin, stage=stage,
                      targets=targets, producerClosures=producers, consumerClosure=consumer_pin, generations=generations))
        marker_data = (json.dumps(plan, sort_keys=True)+'\n').encode()
        journal = stack.enter_context((phase/'RETIREMENT-JOURNAL.jsonl').open('xb', buffering=0))
        os.fsync(phase_fd)
        # Exclusive permanent markers bar replay from another retirement phase after a partial effect.
        marked = set()
        for parent, _, _ in held:
            marker = '.retirement-attempt'
            node = os.fstat(parent)
            directory_id = (node.st_dev, node.st_ino)
            if directory_id in marked:
                continue
            marker_fd = os.open(marker, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600, dir_fd=parent)
            stack.callback(os.close, marker_fd)
            r.need(os.write(marker_fd, marker_data) == len(marker_data), 'Short permanent attempt marker')
            os.fsync(marker_fd)
            os.fsync(parent)
            marked.add(directory_id)
        for i, (row, (parent, stream, original)) in enumerate(zip(targets, held)):
            fd = stream.fileno()
            path = Path(row['path'])
            name = str(i)
            captured = str(capture/name)
            _record(journal, 'BEFORE_CAPTURE', row, captured, os.fsync)
            r.need(os.path.samestat(path.parent.lstat(), os.fstat(parent))
                   and _generation(path.lstat()) == _generation(os.fstat(fd)) == original,
                   'Output moved or replaced before capture')
            # capture is freshly mkdir'ed, owner-only, with a single lock-holding writer.
            # A surprising pre-existing private name is always retained.
            _require_absent(capture_fd, name)
            os.rename(path.name, name, src_dir_fd=parent, dst_dir_fd=capture_fd)
            os.fsync(parent)
            os.fsync(capture_fd)
            moved = _generation(os.fstat(fd))
            _require_captured(original, moved, _generation(os.stat(name, dir_fd=capture_fd, follow_symlinks=False)))
            _check_bytes(stream, row)
            _record(journal, 'BEFORE_UNLINK', row, captured, os.fsync)
            r.need(_generation(os.stat(name, dir_fd=capture_fd, follow_symlinks=False)) ==
                   _generation(os.fstat(fd)) == moved, 'Captured generation changed: KEEP')
            os.unlink(name, dir_fd=capture_fd)
            os.fsync(capture_fd)
            r.need(os.fstat(fd).st_nlink == 0, 'Captured inode still linked')
            _require_absent(parent, path.name)
            _record(journal, 'UNLINK_COMPLETED', row, captured, os.fsync)
        for row, (parent, _, _) in zip(targets, held):
            path = Path(row['path'])
            r.need(os.path.samestat(_physical(path.parent).stat(), os.fstat(parent)), 'Output parent moved')
            _require_absent(parent, path.name)
    return dict(consumedDerivedRoles=targets, rawRolesPresent=False, parentsKept=True,
                consumerClosure=consumer_pin, producerClosures=producers,
                inspectionClosure=binding['predecessors']['INSPECT_UNSIGNED'], runtimeQualified=False,
                futureRawReadPolicy='NEW_PRODUCER_REQUIRED_NO_SILENT_MISSING_PIN')
