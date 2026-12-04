"""Fresh0fe source bindings. SOURCE ONLY until actual late data and admission exist."""
import copy
import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import time

HERE = Path(__file__).resolve().parent
ROOT = Path('/workspace/alldoc')
SCOPE = 'primary-0fe-current-app-source'


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def pin(path):
    path = Path(path)
    require(path.is_file() and path.resolve(strict=True) == path, 'Nonphysical file: ' + str(path))
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        first = os.fstat(fd)
        require(stat.S_ISREG(first.st_mode), 'Regular input required')
        digest = hashlib.sha256()
        count = 0
        while True:
            data = os.read(fd, 65536)
            if not data:
                break
            digest.update(data)
            count += len(data)
        last = os.fstat(fd)
    finally:
        os.close(fd)
    named = path.stat()
    fields = ('st_dev', 'st_ino', 'st_size', 'st_mode', 'st_mtime_ns', 'st_ctime_ns')
    require(count == first.st_size and all(getattr(first, k) == getattr(last, k) == getattr(named, k) for k in fields),
            'Input changed during read: ' + str(path))
    return dict(path=str(path), bytes=count, sha256=digest.hexdigest())


def verify(row):
    actual = pin(row['path'])
    require(all(actual[k] == row[k] for k in ('path', 'bytes', 'sha256')), 'Pin differs: ' + row['path'])
    return actual


def guarded(row):
    actual = verify(row)
    info = Path(row['path']).stat()
    return dict(actual, device=info.st_dev, inode=info.st_ino, mode=stat.S_IMODE(info.st_mode), mtimeNs=info.st_mtime_ns)


def read(row):
    path = Path(row['path'])
    require(path.is_file() and path.resolve(strict=True) == path, 'Expected physical JSON receipt')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read(4194305)
        after_fd = os.fstat(stream.fileno())
    after_name = path.stat()
    keys = ('st_dev', 'st_ino', 'st_size', 'st_mtime_ns', 'st_ctime_ns')
    require(all(getattr(before, key) == getattr(after_fd, key) == getattr(after_name, key) for key in keys),
            'JSON receipt changed while read')
    require(len(raw) <= 4194304 and len(raw) == row['bytes'] and
            hashlib.sha256(raw).hexdigest() == row['sha256'], 'Exact JSON byte buffer differs')
    return json.loads(raw)


def emit(directory, name, value):
    path = Path(directory) / name
    with path.open('x') as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write('\n')
        stream.flush()
        os.fsync(stream.fileno())
    fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
    return pin(path)


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def argument_pin(path, expected):
    actual = pin(path.resolve(strict=True))
    require(actual['sha256'] == expected, 'Argument SHA differs: ' + str(path))
    return actual


def approved(args):
    acceptance = argument_pin(args.acceptance, args.acceptance_sha256)
    council = read(acceptance)
    source_pin = pin(HERE / 'SOURCE-PINS.json')
    source = read(source_pin)
    require(council['decision'] == 'ACCEPT' and council['scope'] == SCOPE and
            council['sourceManifest'] == source_pin, 'Exact source council required')
    for name, row in source['bundle'].items():
        require(verify(row)['sha256'] == council['sha256'].get(name), 'Council bundle differs: ' + name)
    require(council['sha256'].get('SOURCE-PINS.json') == source_pin['sha256'], 'Source manifest differs')
    b = read(source['bundle']['BINDINGS.json'])
    require(b['state'] == 'SOURCE_PREP_NOT_RUNTIME_BOUND' and b['scope'] == SCOPE and
            b['requestedTasks'] == [':app:compileDebugKotlin', ':app:compileDebugJavaWithJavac',
                                    ':app:bundleDebugClassesToCompileJar'], 'Wrong source scope')
    actual_pin = argument_pin(args.actual_inputs, args.actual_inputs_sha256)
    actual = read(actual_pin)
    require(actual['schema'] == 1 and actual['scope'] == SCOPE and
            actual['sourceManifest'] == source_pin and actual['compile'] is None and actual['outputByteProof'] is None,
            'Actual inputs must bind this source; output cells are not input prerequisites')
    cut = actual['appCut']
    require(isinstance(cut, dict) and len(cut['checkpoint']) == 40 and len(cut['tree']) == 40 and
            all(c in '0123456789abcdef' for c in cut['checkpoint']+cut['tree']) and
            cut['checkpoint'] != '9aac9002bf694bea50b103fb5ba82dd96a100ca5', 'Fresh published APP cut required')
    publication = read(cut['publication'])
    require(publication['localCommit'] == cut['checkpoint'] and publication['tree'] == cut['tree'],
            'Actual publication receipt/cut differs')
    history = actual['historyAdoption']
    require(isinstance(history, dict), 'Actual closed two-receiver adoption required for this cut')
    post = history['postimage']
    require(all(post[k] == b['historyReceiverContract']['requiredAdoptedPost'][k] for k in ('bytes', 'sha256')) and
            post['path'] == str(ROOT / b['historyReceiverContract']['path']), 'History postimage differs')
    verify(post)
    adoption_pin, adoption_release_pin = history['adoptionResult'], history['adoptionRelease']
    adoption, released = read(adoption_pin), read(adoption_release_pin)
    adoption_terminal_pin = history['adoptionTerminal']
    adoption_terminal = read(adoption_terminal_pin)
    require(adoption['status'] == 'CANONICAL_HISTORY_EXACT_TWO_RECEIVERS_ADOPTED' and
            adoption['adopted'] is True and adoption['guardsPreserved'] is True and
            all(adoption['canonicalPostimage'][k] == post[k] for k in ('path', 'bytes', 'sha256')) and
            released['released'] is True and released['adoption'] == adoption_pin and
            adoption_terminal['exitCode'] == 0 and adoption_terminal['adoption'] == adoption_pin and
            adoption_terminal['lockRelease'] == adoption_release_pin,
            'Actual History adoption/postimage/terminal/release joins differ')
    pack_pin, pack_release_pin = history['appPackResult'], history['appPackRelease']
    pack, pack_release = read(pack_pin), read(pack_release_pin)
    terminal_pin = pack['terminal']
    terminal = read(terminal_pin)
    require(pack_release['released'] is True and pack_release['result'] == pack_pin and
            pack_release['terminal'] == terminal_pin and pack_release['closureError'] is None and
            type(terminal['exitCode']) is int and pack['gradleExitCode'] == terminal['exitCode'] and
            type(pack['exitCode']) is int,
            'Preceding APP attempt must be closed with known terminal; failed APP01 is valid history')
    for key in ('uiReceipt', 'uiQualification', 'uiInventory', 'custodyMapping'):
        require(isinstance(actual[key], dict), 'Unbound actual input: ' + key)
        read(actual[key])
    b.update(projectCommit=cut['checkpoint'], projectTree=cut['tree'], actualAppSourceCut=cut,
             actualHistoryAdoption=history, actualUiSourceReceipt=actual['uiReceipt'],
             uiSourceQualification=actual['uiQualification'], uiInventory=actual['uiInventory'],
             actualUiNoticeProof=actual['uiNoticeProof'], actualCustodyMapping=actual['custodyMapping'],
             actualStageMaterialization=actual.get('stageResult'), actualStageRelease=actual.get('stageRelease'),
             actualScopedInputs=actual.get('scopedInputs'), actualInputPin=actual_pin,
             sourceCouncil=acceptance, sealedBindings=source['bundle']['BINDINGS.json'])
    inventory = read(b['uiInventory'])
    require(inventory['tree'] == b['uiTree'] and len(inventory['files']) == 1441, 'Actual full UI inventory differs')
    profile = read(b['uiProductionProfile'])
    b['uiProductionSources'] = profile['paths']
    require(len(b['uiProductionSources']) == len(set(b['uiProductionSources'])) == 420 and
            all(name in inventory['files'] and name.endswith('.kt') for name in b['uiProductionSources']),
            'Exact maintained UI420 profile including qualified application sources required')
    # This identity contains only shared source/profile/roots, never stage RESULT,
    # compile outputs, resource/keeper bookkeeping or phase-dependent actual-input pin.
    b['sourceIdentity'] = digest(dict(appCut=cut, historyAdoption=history, uiReceipt=b['actualUiSourceReceipt'],
        uiQualification=b['uiSourceQualification'], uiInventory=b['uiInventory'], uiNoticeProof=b['actualUiNoticeProof'],
        uiManifest=b['uiManifest'], ownedPatch=b['ownedPatch'], uiTree=b['uiTree'], uiSource=b['uiSource'],
        native4=b['native4'], nativeAssociation=b['legacyDonorMap'], qaProfile=b['qaProfile'],
        production=b['requiredProductionWitnesses'], timingSource=b['requiredTimingSourceWitnesses'],
        uiProductionProfile=b['uiProductionProfile'], stage=b['stage'], appOutput=b['appOutput'], uiOutput=b['uiOutput']))
    return b, acceptance


def resource_admission(args, b, mode, phase, resolved):
    receipt = argument_pin(args.resource_admission, args.resource_admission_sha256)
    r = read(receipt)
    require(r['executionAdmission'] is True and r['scope'] == SCOPE and r['mode'] == mode and
            r['phase'] == str(phase) and r['bindings'] == b['sealedBindings'] and
            r['actualInputs'] == b['actualInputPin'] and r['resolvedBindings'] == resolved and
            r['sourceIdentity'] == b['sourceIdentity'] and
            0 < r['validForSeconds'] <= 300 and 0 <= time.time() - r['observedAtUnix'] <= r['validForSeconds'],
            'Fresh phase/input-specific resource admission differs')
    require(set(r['additionalBytesRequired']) == {'/workspace/alldoc', '/dev/shm'}, 'Root and SHM ledgers required')
    for path, amount in r['additionalBytesRequired'].items():
        require(type(amount) is int and amount >= 0, 'Resource amount must be a nonnegative integer, not bool')
        require(shutil.disk_usage(path).free >= amount, 'Free space below accepted phase ledger: ' + path)
    require(Path('/sys/fs/cgroup/memory.max').read_text().strip() == str(r['memoryMaxBytes']), 'Cgroup identity differs')
    return receipt


def ui_receipt(args, b):
    actual = b['actualUiSourceReceipt']
    r = read(actual)
    require(str(Path(actual['path']).parent) == b['uiSource'] and r['sourceDirectory'] == b['uiSource'] and
            r['state'] == 'VERIFIED_BUILD_INPUTS' and r['sourceProjectionTree'] == b['uiTree'] and
            r['sourcePinSha256'] == b['uiManifest']['sha256'] and r['codePatchSha256'] == b['ownedPatch']['sha256'] and
            r['buildInputs'] == 1387 and r['allSourceFiles'] == 1441 and r['buildOrRuntimeQualification'] is False,
            'Actual Sol0fe source header differs')
    q = read(b['uiSourceQualification'])
    require(q['sourceReceipt'] == actual and q['fullHashReadback'] == b['uiInventory'] and
            q['sourceDirectory'] == b['uiSource'] and q['sourceProjectionTree'] == b['uiTree'] and
            q['buildInputs'] == 1387 and q['sourceFiles'] == 1441 and q['allDocNamespaceFiles'] == 18 and
            q['noticeSources'] == 26 and q['bootstrap']['exitCode'] == q['notices']['exitCode'] == 0 and
            q['compilerInvoked'] is False and q['sdkInvoked'] is False and q['appProduced'] is False and
            q['notices']['stdout'] == verify(b['actualUiNoticeProof']), 'Actual projection/notice qualification differs')
    for step in ('bootstrap', 'notices'):
        verify(q[step]['stdout']); verify(q[step]['stderr'])
    return actual


def custody(b):
    data = read(b['actualCustodyMapping'])
    require(data['scope'] == SCOPE and data['closed'] is True and
            set(data['roles']) == {'old9aacRoot', 'oldCbaf', 'test05', 'native4', 'currentProtected'},
            'Exact supplied current keeper roles required, not historical fixed counts')
    keepers = data['keepers']
    require(keepers and len({r['path'] for r in keepers}) == len(keepers), 'Unique actual keeper membership required')
    require(set().union(*(set(paths) for paths in data['roles'].values())) == {r['path'] for r in keepers} and
            all(data['roles'].values()), 'Keeper membership must exactly cover declared roles')
    return dict(mapping=verify(b['actualCustodyMapping']), keepers=[guarded(r) for r in keepers],
                proofPins=[verify(r) for r in data['proofPins']])


def snapshot(b):
    own_manifest = pin(HERE / 'SOURCE-PINS.json')
    own_bundle = [guarded(r) for r in read(own_manifest)['bundle'].values()]
    ui = []
    for name, expected in read(b['uiInventory'])['files'].items():
        require(not name.startswith('/') and '..' not in Path(name).parts, 'Unsafe UI inventory path')
        actual = pin(Path(b['uiSource']) / name)
        require(actual['bytes'] == expected['bytes'] and actual['sha256'] == expected['sha256'], '0fe source differs: ' + name)
        ui.append(guarded(actual))
    return dict(heldNative=[guarded(r) for r in b['heldNative3']], native4=[guarded(r) for r in b['native4']],
        uiSource=dict(files=len(ui), physicalMetadataAndContentSha256=digest(ui)), uiManifest=guarded(b['uiManifest']),
        patch=guarded(b['ownedPatch']), custody=custody(b), references=[verify(r) for r in b['immutableReferences']],
        actualInput=guarded(b['actualInputPin']), publication=verify(b['actualAppSourceCut']['publication']),
        sourceIdentity=b['sourceIdentity'], packet=guarded(own_manifest), bundle=own_bundle)


def staged_inputs(b):
    scoped = b['actualScopedInputs']
    require(scoped == pin(Path(b['stage']) / 'SCOPED-INPUTS.json'), 'Actual scoped input pin differs')
    inventory = read(scoped)
    require(inventory['projectCommit'] == b['projectCommit'] and inventory['projectTree'] == b['projectTree'] and
            inventory['sourceIdentity'] == b['sourceIdentity'], 'Stage authority differs')
    result = [verify(row) for row in inventory['files']]
    required_witnesses(b, inventory['files'])
    return result


def required_witnesses(b, rows):
    names = {r['relativePath']: r for r in rows}
    for name, expected in dict(b['requiredProductionWitnesses'], **b['requiredTimingSourceWitnesses']).items():
        require(name in names and all(names[name][key] == expected[key] for key in ('bytes', 'sha256')),
                'Required adopted APP witness differs: ' + name)
    name = b['historyReceiverContract']['path']
    require(name in names and all(names[name][key] == b['historyReceiverContract']['requiredAdoptedPost'][key]
                for key in ('bytes', 'sha256')), 'Cut/stage lacks actual adopted two-receiver test source')


def common_args(parser):
    parser.add_argument('--acceptance', type=Path, required=True)
    parser.add_argument('--acceptance-sha256', required=True)
    parser.add_argument('--actual-inputs', type=Path, required=True)
    parser.add_argument('--actual-inputs-sha256', required=True)
    parser.add_argument('--resource-admission', type=Path, required=True)
    parser.add_argument('--resource-admission-sha256', required=True)
