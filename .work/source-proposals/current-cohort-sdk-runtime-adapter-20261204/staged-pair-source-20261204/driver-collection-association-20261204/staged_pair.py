"""Finite two-closed-stage packaging join. Producer codec below is byte-exact; no import-time I/O."""
import hashlib
import json
import os
from pathlib import Path


def require(ok, message):
    if not ok:
        raise RuntimeError(message)



SLOT_BYTES = {'process': 16384, 'terminal': 16384, 'result': 65536, 'release': 16384}



def read_critical(row):
    """Read one matched pinned buffer; reject torn/truncated/oversized/bad-padding frames."""
    path = Path(row['path'])
    require(path.is_file() and path.resolve(strict=True) == path and row['bytes'] in set(SLOT_BYTES.values()),
            'Exact bounded physical critical slot required')
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno()); raw = stream.read(max(SLOT_BYTES.values())+1)
        after_fd = os.fstat(stream.fileno())
    after = path.stat()
    keys = ('st_dev','st_ino','st_size','st_mtime_ns','st_ctime_ns')
    require(all(getattr(before,k)==getattr(after_fd,k)==getattr(after,k) for k in keys) and
            len(raw)==row['bytes'] and hashlib.sha256(raw).hexdigest()==row['sha256'], 'Critical pinned buffer changed')
    size = int.from_bytes(raw[:8],'big')
    require(0 < size <= len(raw)-40 and hashlib.sha256(raw[40:40+size]).digest()==raw[8:40] and
            raw[40+size:] == b'\0'*(len(raw)-40-size), 'Invalid critical length/digest/padding')
    value = json.loads(raw[40:40+size].decode('utf-8'))
    require(isinstance(value,dict) and value.get('status') != 'RESERVED_NOT_AN_EVENT', 'Reserved/non-object slot is not an event')
    return value


def qualify_collected_driver(item, fields, stage, binding_pin, command_pin, parent_pid, receipt):
    """Join explicit original-record fields to the verified stage and framed driver identity."""
    roles = {'driverExitCode', 'driverPid', 'stage', 'bindings', 'command'}
    require(stage in ('APP', 'TEST') and type(parent_pid) is int and parent_pid > 0,
            'Exact framed driver parentPid and stage required')
    require(isinstance(item, dict) and isinstance(item.get('record'), dict)
            and type(item.get('driverExitCode')) is int and item['driverExitCode'] == 0,
            'UNBOUND exact original driver collection/observed exit: '+stage)
    require(isinstance(fields, dict) and set(fields) == roles
            and all(isinstance(path, list) and path and all(isinstance(key, str) and key for key in path)
                    for path in fields.values()), 'UNBOUND exact driver identity field mappings: '+stage)
    record = receipt(item['record'])
    values = {}
    for role, path in fields.items():
        value = record
        for key in path:
            require(isinstance(value, dict) and key in value, 'Original driver field absent: '+role)
            value = value[key]
        values[role] = value
    require(type(values['driverExitCode']) is int and values['driverExitCode'] == item['driverExitCode'] == 0,
            'Independently collected driver exit differs: '+stage)
    require(type(values['driverPid']) is int and values['driverPid'] == parent_pid,
            'Original collected driver PID differs from framed terminal.parentPid: '+stage)
    require(values['stage'] == stage and values['bindings'] == binding_pin and values['command'] == command_pin,
            'Original collected driver stage/bindings/command differs: '+stage)


def qualify(actual, class_binding, profile, receipt, read, verify_artifact, evidence):
    """Return the unchanged TEST result after two framed closures and their exact source/role joins."""
    require(actual['packagingKind'] == 'STAGED_TWO_CLOSED_COMMANDS', 'Explicit staged packaging kind required')

    def critical(row, role, stage):
        require(isinstance(row, dict) and row['bytes'] == SLOT_BYTES[role]
                and Path(row['path']).name == role.upper()+'.json', 'Wrong staged critical slot role')
        value = read_critical(row)  # Decodes the same physical buffer whose complete pin was checked.
        evidence[row['path']] = {k: row[k] for k in ('path', 'bytes', 'sha256')}
        require(value['stage'] == stage, 'Foreign APP/TEST critical event')
        return value

    def contexts(result):
        before, after, app_before, app_after = (receipt(result[k]) for k in
            ('context', 'contextAfter', 'appContext', 'appContextAfter'))
        for value in (before, after):
            require(value['scope'] == 'TEST_PACKAGING_TASK_CONTEXT_NOT_COMPILER_EXECUTION'
                    and value['matchesSuccessfulCompilerContext'] is True and value['compilerInvocation'] is False
                    and value['sourcePins'] == profile['sourcePins']
                    and value['compileResult'] == class_binding['compileResult'], 'TEST packaging context differs')
        require(all(after[k] == before[k] for k in ('sources', 'arguments', 'javaTaskConfiguration')),
                'TEST packaging pre/post context differs')
        for value in (app_before, app_after):
            require(value['scope'] == 'APP_PACKAGING_TASK_CONTEXT_NOT_COMPILER_EXECUTION'
                    and value['matchesSuccessfulCompilerContext'] is True and value['compilerInvocation'] is False
                    and value['sourceOverlay'] == profile['appSourceOverlay']
                    and value['compileResult'] == class_binding['compileResult'], 'APP packaging context differs')
        require(app_before['javaTaskConfiguration'] == app_after['javaTaskConfiguration']
                and {k:v for k,v in app_before['kotlinTaskConfiguration'].items() if k != 'moment'} ==
                    {k:v for k,v in app_after['kotlinTaskConfiguration'].items() if k != 'moment'},
                'APP packaging pre/post context differs')

    def closed(stage, release_pin):
        release = critical(release_pin, 'release', stage)
        require(release['status'] == 'ACTUAL_STAGE_UNLOCK_RECORDED' and release['released'] is True
                and release['knownChildClosed'] is True and release['errors'] == []
                and isinstance(release['bulkRelease'], dict), 'Incomplete or failed stage release: '+stage)
        result_pin, terminal_pin = release['result'], release['terminal']
        result = critical(result_pin, 'result', stage)
        terminal = critical(terminal_pin, 'terminal', stage)
        binding_pin, command_pin = actual['stagedBindings'][stage], actual['stagedCommands'][stage]
        b, command = receipt(binding_pin), receipt(command_pin)
        council = receipt(actual['stagedSourceCouncils'][stage])
        require(council['decision'] == 'ACCEPT' and council['scope'] == 'current71-staged-unsigned-packaging'
                and council['bindings'] == binding_pin and council['command'] == command_pin
                and {row['path'] for row in council['code']} == set(b['execution']['codePaths']),
                'Exact actual stage source council/B/C differs: '+stage)
        for row in council['code']:
            read(row)
        require(b['execution']['stage'] == stage and command['stage'] == stage and command['bindings'] == binding_pin
                and command['argv'][-1:] == [':app:assembleDebug' if stage == 'APP' else ':app:assembleDebugAndroidTest']
                and Path(release_pin['path']).parent == Path(b['execution']['criticalDirectory'])
                and Path(result_pin['path']).parent == Path(release_pin['path']).parent
                and Path(terminal_pin['path']).parent == Path(release_pin['path']).parent,
                'Stage source/critical directory/task identity differs: '+stage)
        require(terminal['status'] == 'OBSERVED_CHILD_TERMINAL' and terminal['observedFromActualChild'] is True
                and terminal['exitCode'] == result['gradleExitCode'] == result['exitCode'] == 0
                and terminal['bindings'] == result['bindings'] == binding_pin and result['command'] == command_pin
                and result['terminal'] == terminal_pin and result['classData'] == b['classData'] == class_binding
                and result['sourcePins'] == b['sourcePins'] == profile['sourcePins']
                and result['classBytesPreserved'] is True and result['bulkReceiptErrors'] == []
                and result['combinedGradlePass'] is False and result['signed'] is False
                and result['sdkQualified'] is False and result['runtimeVerified'] is False,
                'Actual successful class-preserving stage closure differs: '+stage)
        expected = ('APP_UNSIGNED_ASSEMBLED_NOT_SIGNED_NOT_SDK_NOT_RUNTIME' if stage == 'APP' else
                    'STAGED_APP_TEST_UNSIGNED_APKS_ASSEMBLED_NOT_SIGNED_NOT_SDK_NOT_RUNTIME')
        require(result['status'] == expected, 'Stage-specific result status differs: '+stage)
        bulk = receipt(release['bulkRelease'])
        ordinary = receipt(result['phaseResult'])
        guards = receipt(result['guardsAfter'])
        require(bulk['released'] is True and bulk['result'] == result_pin and bulk['terminal'] == terminal_pin
                and bulk['phaseResult'] == result['phaseResult'] and bulk['classBytesPreserved'] is True
                and all(result.get(k) == value for k,value in ordinary.items())
                and guards['matches'] is True and isinstance(guards['state'], dict) and guards['state'],
                'Root frames cannot replace complete normal phase result/guard/release: '+stage)
        contexts(result)
        qualify_collected_driver(actual['driverCollections'][stage], actual['driverCollectionFields'][stage],
                                 stage, binding_pin, command_pin, terminal['parentPid'], receipt)
        return dict(result=result, resultPin=result_pin, terminalPin=terminal_pin,
                    releasePin=release_pin, binding=b, release=release)

    app = closed('APP', actual['appCheckpoint'])
    test = closed('TEST', actual['packagingRelease'])
    ar, tr, tb = app['result'], test['result'], test['binding']
    require(test['resultPin'] == actual['packagingResult'] and test['terminalPin'] == actual['packagingTerminal']
            and tr['guardsAfter'] == actual['packagingGuards'], 'SDK TEST frame/guard inputs differ')
    require(tb['appCheckpoint'] == actual['appCheckpoint']
            and tb['appNativeQualification'] == actual['appNativeQualification']
            and tb['appNativeQualificationCouncil'] == actual['appNativeQualificationCouncil'],
            'TEST binding names a foreign APP checkpoint/native proof')
    lifecycle = receipt(tb['preStageReceipt'])
    lifecycle_council = receipt(tb['preStageCouncil'])
    require(lifecycle_council['decision'] == 'ACCEPT'
            and lifecycle_council['scope'] == 'current71-failed-output-lifecycle'
            and lifecycle_council['receipt'] == tb['preStageReceipt']
            and lifecycle_council['classData'] == lifecycle['classData'] == tb['classDataPin'] == profile['classData']
            and lifecycle_council['stage'] == lifecycle['stage'] == 'TEST'
            and lifecycle['status'] == 'CLOSED_FAILED_OUTPUT_LIFECYCLE'
            and lifecycle['released'] is True and lifecycle['errors'] == []
            and lifecycle['sourcePins'] == profile['sourcePins']
            and lifecycle['appCheckpoint'] == lifecycle_council['appCheckpoint'] == actual['appCheckpoint'],
            'TEST lifecycle receipt/council and APP checkpoint differ')
    native = receipt(actual['appNativeQualification'])
    native_council = receipt(actual['appNativeQualificationCouncil'])
    require(native_council['decision'] == 'ACCEPT'
            and native_council['scope'] == 'current71-app-checkpoint-native-payload'
            and native_council['proof'] == actual['appNativeQualification']
            and native_council['appCheckpoint'] == actual['appCheckpoint']
            and native['status'] == 'QUALIFIED_UNSIGNED_APP_NATIVE4_PAYLOAD' and native['errors'] == []
            and native['appCheckpoint'] == actual['appCheckpoint']
            and native['app'] == ar['app'] and native['appMetadata'] == ar['appMetadata']
            and native['native4'] == actual['native4'] == tb['native4'] == app['binding']['native4'],
            'Actual APP APK native4 proof/association differs; Native12 storage is not this proof')
    checkpoint = dict(release=actual['appCheckpoint'], result=app['resultPin'], app=ar['app'],
                      appMetadata=ar['appMetadata'], nativeQualification=actual['appNativeQualification'])
    require(tr['appCheckpoint'] == checkpoint and tr['pairMode'] == 'TWO_INDEPENDENT_CLOSED_COMMANDS'
            and tr['appByteEqualityAfterTest'] is True
            and tr['app'] == ar['app'] == actual['unsignedRoles']['target']
            and tr['appMetadata'] == ar['appMetadata'] == actual['appMetadata']
            and tr['test'] == actual['unsignedRoles']['tests'] and tr['testMetadata'] == actual['testMetadata'],
            'Two-stage pair/checkpoint/role/normal AGP joins differ')
    for row in (tr['app'], tr['test'], tr['appMetadata'], tr['testMetadata']):
        verify_artifact(row)
    return tr  # Original staged status and combinedGradlePass:false are deliberately preserved.

