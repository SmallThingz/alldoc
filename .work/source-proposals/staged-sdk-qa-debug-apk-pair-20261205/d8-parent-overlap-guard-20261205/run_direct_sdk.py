#!/usr/bin/env python3
"""Independent direct SDK producer; no operation occurs without exact actual bindings."""
from pathlib import Path
import argparse
import fcntl
import hashlib
import json
import os
import runpy
import signal
import stat
import subprocess
import sys
import time
import types
import zipfile
import zlib

import sdk_recipes as r
import derived_lifecycle as lifecycle
import d8_overlap_guard as d8g

SLOTS = {'PROCESS': 16384, 'TERMINAL': 16384, 'RESULT': 65536, 'RELEASE': 16384}
STAGES = ('PROGRAM_PLAN_APP', 'PROGRAM_APP', 'D8_APP', 'PLAN_APP', 'APP',
          'PROGRAM_PLAN_TEST', 'PROGRAM_TEST', 'D8_TEST', 'PLAN_TEST', 'TEST', 'INSPECT_UNSIGNED',
          'RETIRE_INPUTS', 'SIGN_APP', 'RETIRE_ALIGNED_APP',
          'SIGN_TEST', 'RETIRE_ALIGNED_TEST', 'INSPECT_SIGNED')
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
require = r.need
ROOT_ERROR_CODES = ('BODY_FAILED', 'POSTGUARD_FAILED', 'SHM_REPORT_FAILED', 'TERMINAL_FRAME_FAILED',
                    'RESULT_FRAME_FAILED', 'LOCK_GENERATION_FAILED', 'UNLOCK_FAILED', 'FD_CLOSE_FAILED',
                    'RELEASE_FRAME_FAILED')
RETAINED_FLOORS = dict(RootBytes=31719424, SHMBytes=16777216)
MAX_CHILDREN = 8
REQUIRED_PREDECESSORS = {
    'PROGRAM_PLAN_APP': set(), 'PROGRAM_PLAN_TEST': {'APP'},
    'PROGRAM_APP': {'PROGRAM_PLAN_APP'}, 'PROGRAM_TEST': {'PROGRAM_PLAN_TEST','APP'},
    'D8_APP': {'PROGRAM_APP'}, 'D8_TEST': {'PROGRAM_TEST','PROGRAM_APP','APP'},
    'PLAN_APP': {'D8_APP'}, 'PLAN_TEST': {'D8_TEST'},
    'APP': {'PLAN_APP'}, 'TEST': {'PLAN_TEST'},
    'INSPECT_UNSIGNED': {'APP','TEST'}, 'SIGN_APP': {'INSPECT_UNSIGNED'},
    'SIGN_TEST': {'INSPECT_UNSIGNED','SIGN_APP'},
    'INSPECT_SIGNED': {'APP','TEST','SIGN_APP','SIGN_TEST','INSPECT_UNSIGNED'},
    'RETIRE_INPUTS': {'PROGRAM_APP','D8_APP','PLAN_APP','APP','PROGRAM_TEST','D8_TEST','PLAN_TEST','TEST','INSPECT_UNSIGNED'},
    'RETIRE_ALIGNED_APP': {'SIGN_APP','APP','TEST','INSPECT_UNSIGNED'},
    'RETIRE_ALIGNED_TEST': {'SIGN_APP','SIGN_TEST','APP','TEST','INSPECT_UNSIGNED'},
}


def source_identity():
    return dict(driver=r.pin(Path(__file__).resolve()),recipes=r.pin(Path(r.__file__).resolve()),
                lifecycle=r.pin(Path(lifecycle.__file__).resolve()),
                d8Overlap=r.pin(Path(d8g.__file__).resolve()))


def predecessor(binding, stage):
    ref = binding['predecessors'][stage]
    result, context = closed_stage(ref, stage, binding['cohort'])
    used = binding.setdefault('_usedPredecessors', {})
    r.need(stage not in used or used[stage] == ref, 'Predecessor changed within stage')
    used[stage] = ref
    return result, context


def require_external_consumer_cli(stage, consumer_path, binding):
    """One-way DAG: B/C exist before the external consumer record, never mutually hashed."""
    r.need('consumerClosure' not in binding and 'consumerClosureSha256' not in binding,
           'Consumer record cannot be pinned by the B which it itself references')
    if stage.startswith('RETIRE_'):
        r.need(isinstance(consumer_path,str) and consumer_path and Path(consumer_path).is_absolute(),
               'Retirement requires an explicit external consumer-record path')
    else:
        r.need(consumer_path is None, 'External consumer record only applies to explicit retirement entry')
    return consumer_path


def operator_collection_expected(operator_pid, stage, bindings_pin, command_pin, consumer_pin):
    value = dict(operatorPid=operator_pid,stage=stage,bindings=bindings_pin,command=command_pin)
    if stage.startswith('RETIRE_'):
        r.need(consumer_pin is not None, 'Actual retirement launch requires resolved consumer generation')
        value['consumerClosure'] = consumer_pin
    else:
        r.need(consumer_pin is None, 'Non-retirement launch cannot add a consumer generation')
    return value


def declared_predecessor_keys(binding):
    expected = set(REQUIRED_PREDECESSORS[binding['stage']])
    if binding['stage'] == 'INSPECT_SIGNED':
        for name,receipt in binding['retirements'].items():
            if receipt is not None:
                stage = 'RETIRE_'+name
                r.need(binding['predecessors'].get(stage) == receipt, 'Optional consumed role receipt differs')
                expected.add(stage)
    r.need(set(binding['predecessors']) == expected, 'Declare only this stage exact consumed predecessor map')
    return expected


def lock_guard(fd, spec):
    for node in (LOCK.lstat(), os.fstat(fd)):
        require(stat.S_ISREG(node.st_mode)
                and dict(dev=node.st_dev, ino=node.st_ino, mode=stat.S_IMODE(node.st_mode),
                         nlink=node.st_nlink, uid=node.st_uid, gid=node.st_gid) == spec,
                "Existing EXNB lock generation drifted")


def java_prefix(binding, phase):
    caps = binding['bill']['jvm']
    return [binding['tools']['java']['path'], '-XX:-UsePerfData',
            '-Xmx' + str(caps['heapBytes']),
            '-XX:MaxMetaspaceSize=' + str(caps['metaspaceBytes']),
            '-XX:ReservedCodeCacheSize=' + str(caps['codeCacheBytes']),
            '-XX:MaxDirectMemorySize=' + str(caps['directBytes']),
            '-Djava.io.tmpdir=' + str(phase / 'tmp')]


def frame(path, value, size):
    data = json.dumps(value, sort_keys=True, separators=(',', ':')).encode()
    r.need(0 < len(data) <= size - 40, 'Critical frame overflow')
    raw = len(data).to_bytes(8, 'big') + hashlib.sha256(data).digest() + data
    raw += b'\0' * (size - len(raw))
    with Path(path).open('r+b', buffering=0) as f:
        r.need(os.fstat(f.fileno()).st_size == size, 'Reserved frame size changed')
        f.write(raw)
        f.flush()
        os.fsync(f.fileno())
    return r.pin(path)


def preflight_root_records(binding, bp, command_pin, phase, critical):
    """Check exact current path serialization before any child; placeholders are never events."""
    def future_pin(path, size):
        return dict(path=str(path), bytes=size, sha256='f'*64)
    report = future_pin(phase/'FULL-STAGE-REPORT.json', 2**63-1)
    terminal = dict(status='OBSERVED_DIRECT_BODY_TERMINAL',stage=binding['stage'],exitCode=1,
                    driverPid=os.getpid(),operatorPid=os.getppid(),bindings=bp,command=command_pin,
                    report=report,childrenCount=2**63-1,errorCount=2**63-1,errors=list(ROOT_ERROR_CODES),
                    observedChildren=[dict(sequence=2**63-1,pid=2**63-1,parentPid=2**63-1,
                        exitCode=-(2**63),seconds=123456789012345.67,argvSha256='f'*64) for _ in range(MAX_CHILDREN)])
    result = dict(kind=r.KIND,status='DIRECT_SDK_STAGE_FAILED',stage=binding['stage'],exitCode=1,
                  driverPid=os.getpid(),operatorPid=os.getppid(),bindings=bp,command=command_pin,
                  cohort=binding['cohort'],context=future_pin(phase/'DIRECT-CONTEXT.json',2**63-1),
                  terminal=future_pin(critical/'TERMINAL.frame',SLOTS['TERMINAL']),report=report,
                  guardsMatch=False,errors=list(ROOT_ERROR_CODES),normalGradleProducer=False,
                  combinedGradlePass=False,runtimeQualified=False,externallyCollectedDriverExitNotInferred=True)
    release = dict(status='ACTUAL_DIRECT_STAGE_UNLOCK_RECORDED',released=False,fdClosed=False,
                   result=future_pin(critical/'RESULT.frame',SLOTS['RESULT']),
                   terminal=future_pin(critical/'TERMINAL.frame',SLOTS['TERMINAL']),stage=binding['stage'],
                   driverPid=os.getpid(),operatorPid=os.getppid(),errors=list(ROOT_ERROR_CODES))
    sizes = {}
    for name, value in [('TERMINAL',terminal),('RESULT',result),('RELEASE',release)]:
        sizes[name] = len(json.dumps(value,sort_keys=True,separators=(',',':')).encode())
        r.need(sizes[name] <= SLOTS[name]-40, 'Current exact paths exceed Root serialization budget: '+name)
    return sizes


def publish_root_summaries(critical, terminal_value, result_value, writer=None):
    """Independent attempts; injected-writer controls need no filesystem or tools."""
    writer = frame if writer is None else writer
    codes = list(terminal_value['errors']); code = terminal_value['exitCode']
    terminal_pin = None; result_pin = None
    try:
        terminal_pin = writer(critical/'TERMINAL.frame',terminal_value,SLOTS['TERMINAL'])
    except BaseException:
        code = 1; codes.append('TERMINAL_FRAME_FAILED')
    value = dict(result_value,terminal=terminal_pin,exitCode=code,errors=list(codes),
                 status='DIRECT_SDK_STAGE_CLOSED0' if code == 0 else 'DIRECT_SDK_STAGE_FAILED')
    try:
        result_pin = writer(critical/'RESULT.frame',value,SLOTS['RESULT'])
    except BaseException:
        code = 1; codes.append('RESULT_FRAME_FAILED')
    return dict(terminal=terminal_pin,result=result_pin,exitCode=code,errors=codes)


def publish_root_release(critical, value, writer=None):
    writer = frame if writer is None else writer
    try:
        return dict(pin=writer(critical/'RELEASE.frame',value,SLOTS['RELEASE']),failed=False)
    except BaseException:
        return dict(pin=None,failed=True)


def read_frame(row):
    data = r.read_bytes(row, 65536)
    r.need(len(data) in SLOTS.values(), 'Critical slot size')
    size = int.from_bytes(data[:8], 'big')
    r.need(0 < size <= len(data) - 40 and hashlib.sha256(data[40:40+size]).digest() == data[8:40]
           and data[40+size:] == b'\0' * (len(data)-40-size), 'Torn/invalid critical frame')
    value = json.loads(data[40:40+size])
    r.need(isinstance(value, dict) and value.get('status') != 'RESERVED_NOT_AN_EVENT',
           'Reserved/nonobject critical record')
    return value


def owned_slot_allowed(ownership, name):
    return ownership.get('directory') is not None and name in ownership.get('slots', {})


def owned_frame(ownership, path, value, size):
    """Only this attempt's exclusively created namespace and exact physical slot may be written."""
    path = Path(path)
    r.need(path.parent == ownership['path'] and owned_slot_allowed(ownership,path.name),
           'Unowned or refused critical namespace')
    directory = path.parent.lstat()
    r.need((directory.st_dev,directory.st_ino) == ownership['directory'] and
           stat.S_ISDIR(directory.st_mode) and not path.parent.is_symlink(), 'Critical directory generation changed')
    raw_json = json.dumps(value,sort_keys=True,separators=(',',':')).encode()
    r.need(0 < len(raw_json) <= size-40, 'Critical frame overflow')
    raw = len(raw_json).to_bytes(8,'big') + hashlib.sha256(raw_json).digest()+raw_json
    raw += b'\0'*(size-len(raw))
    fd = os.open(path,os.O_RDWR|os.O_NOFOLLOW)
    with os.fdopen(fd,'r+b',buffering=0) as stream:
        node = os.fstat(stream.fileno()); named = path.lstat()
        r.need((node.st_dev,node.st_ino) == ownership['slots'][path.name] == (named.st_dev,named.st_ino)
               and stat.S_ISREG(node.st_mode) and node.st_nlink == 1 and node.st_size == size,
               'Critical slot is not the exclusively reserved generation')
        done = 0
        while done < len(raw):
            wrote = stream.write(raw[done:]); r.need(wrote and wrote > 0,'Short critical write')
            done += wrote
        stream.flush(); os.fsync(stream.fileno()); stream.seek(0)
        r.need(stream.read(size+1) == raw, 'Critical same-FD readback differs')
    named = path.lstat()
    r.need((named.st_dev,named.st_ino) == ownership['slots'][path.name], 'Critical name changed after write')
    return dict(path=str(path),bytes=size,sha256=hashlib.sha256(raw).hexdigest())


def reserve(directory, ownership):
    r.need(ownership['directory'] is None and not ownership['slots'], 'Reservation state reused')
    directory.mkdir(mode=0o700)
    node = directory.lstat()
    ownership['directory'] = (node.st_dev,node.st_ino)
    for name, size in SLOTS.items():
        path = directory/(name+'.frame')
        fd = os.open(path, os.O_CREAT|os.O_EXCL|os.O_RDWR|os.O_NOFOLLOW, 0o600)
        try:
            node = os.fstat(fd); ownership['slots'][path.name] = (node.st_dev,node.st_ino)
            os.posix_fallocate(fd, 0, size)
            os.fsync(fd)
        finally:
            os.close(fd)
        owned_frame(ownership,path,{'status':'RESERVED_NOT_AN_EVENT'},size)


def closed_stage(binding, expected_stage, cohort):
    result = read_frame(binding['result'])
    terminal = read_frame(binding['terminal'])
    release = read_frame(binding['release'])
    r.need(result['kind'] == r.KIND and result['stage'] == expected_stage and result['exitCode'] == 0
           and result['cohort'] == cohort and result['terminal'] == binding['terminal']
           and result['normalGradleProducer'] is False and result['guardsMatch'] is True,
           'Direct predecessor stage mismatch')
    r.need(terminal['status'] == 'OBSERVED_DIRECT_BODY_TERMINAL' and terminal['exitCode'] == 0
           and terminal['driverPid'] == result['driverPid'] and terminal['stage'] == expected_stage,
           'Direct predecessor terminal mismatch')
    r.need(len(terminal['observedChildren']) == terminal['childrenCount']
           and len(terminal['observedChildren']) <= MAX_CHILDREN
           and all(type(x['exitCode']) is int and x['exitCode'] == 0 for x in terminal['observedChildren']),
           'Original child observations missing or failed')
    r.need(release['released'] is True and release['result'] == binding['result']
           and release['terminal'] == binding['terminal'] and release['errors'] == []
           and release['fdClosed'] is True,
           'Direct predecessor release mismatch')
    r.need(terminal['bindings'] == result['bindings'] and terminal['command'] == result['command']
           and release['stage'] == expected_stage and release['driverPid'] == result['driverPid'],
           'Direct predecessor lifecycle identity differs')
    r.collection(binding['collection'], binding['mapping'],
                 dict(driverPid=result['driverPid'], driverExitCode=0, stage=expected_stage,
                      bindings=result['bindings'], command=result['command'],
                      terminalParentPid=terminal['operatorPid']))
    context = r.read(result['context'])
    r.need(context['cohort'] == cohort and context['stage'] == expected_stage, 'Stage context differs')
    launch = r.read(result['bindings'])
    r.need(launch['kind'] == r.KIND and launch['stage'] == expected_stage
           and launch['sourceFiles'] == source_identity() == context['sourceFiles'],
           'Foreign predecessor producer source')
    chain = context['predecessorReceipts']
    r.need(REQUIRED_PREDECESSORS[expected_stage] <= set(chain)
           and chain == launch['predecessors'],
           'Actual predecessor receipt chain differs from original launch')
    return result, context


def load_recipe(row):
    raw = r.read_bytes(row)
    namespace = {'__name__': 'direct_sdk_pinned_recipe', '__file__': row['path']}
    exec(compile(raw, row['path'], 'exec'), namespace)
    r.verify(row)
    return namespace


class Commands:
    def __init__(self, phase, deadline, environment, process_frame, lock_check, frame_writer=None):
        self.phase = phase
        self.deadline = deadline
        self.environment = environment
        self.process_frame = process_frame
        self.rows = []
        self.observed = []
        self.lock_check = lock_check
        self.d8_overlap = False
        self.frame_writer = frame if frame_writer is None else frame_writer

    def run_guarded_d8(self, argv):
        stem = 'command-' + str(len(self.rows)+1).zfill(2)
        stdout = self.phase / (stem + '.stdout'); stderr = self.phase / (stem + '.stderr')
        def started(pid, actual_argv, started_time, current):
            self.frame_writer(self.process_frame,dict(status='ACTUAL_DIRECT_TOOL_STARTED',
                pid=pid,session=pid,parentPid=os.getpid(),operatorPid=os.getppid(),
                argv=actual_argv,startedMonotonic=started_time,observedChildren=self.observed,
                parentMemory=dict(current=current,parentASBytes=d8g.PARENT_AS_BYTES)),SLOTS['PROCESS'])
        def journal(observation):
            self.rows.append(dict(argv=argv,**observation,stdout=None,stderr=None,
                                  logFinalization='NOT_COMPLETED'))
            self.frame_writer(self.process_frame,dict(status='ACTUAL_DIRECT_CHILD_EXIT_OBSERVED',
                observedChildren=self.observed,driverPid=os.getpid(),operatorPid=os.getppid()),SLOTS['PROCESS'])
        receipt = None
        with stdout.open('xb') as out, stderr.open('xb') as err:
            try:
                receipt = d8g.guarded_launch(argv,str(self.phase),self.environment,out,err,
                    self.deadline,self.observed,started,journal,self.lock_check)
            finally:
                # Observed is appended only AFTER wait returned. The guard has
                # already attempted parent limit restoration before this SHM IO.
                if self.observed:
                    out.flush(); err.flush(); os.fsync(out.fileno()); os.fsync(err.fileno())
                    self.rows[-1].update(stdout=r.pin(stdout),stderr=r.pin(stderr),
                        logFinalization='COMPLETE',parentOverlap=receipt)
                    r.emit(self.phase/(stem+'.json'),self.rows[-1]); self.lock_check()
        r.need(receipt is not None and receipt['exitCode'] == 0,
               'Actual D8 tool failed; original observations/logs retained')
        return stdout.read_text(errors='replace')

    def run(self, argv):
        if self.d8_overlap:
            return self.run_guarded_d8(argv)
        stem = 'command-' + str(len(self.rows)+1).zfill(2)
        stdout = self.phase / (stem + '.stdout')
        stderr = self.phase / (stem + '.stderr')
        start = time.monotonic()
        r.need(start < self.deadline, 'Whole direct stage deadline already elapsed')
        r.need(len(self.observed) < MAX_CHILDREN, 'Source child count capacity before any Popen')
        child = None
        code = None
        preview = dict(status='ACTUAL_DIRECT_TOOL_STARTED',pid=2**63-1,session=2**63-1,
                       parentPid=os.getpid(),operatorPid=os.getppid(),argv=argv,startedMonotonic=start,
                       observedChildren=self.observed)
        r.need(len(json.dumps(preview,sort_keys=True,separators=(',',':')).encode()) <=
               SLOTS['PROCESS']-40, 'Actual PROCESS argv exceeds reserved frame BEFORE Popen')
        with stdout.open('xb') as out, stderr.open('xb') as err:
            self.lock_check()
            child = subprocess.Popen(argv, cwd=self.phase, env=self.environment,
                                     stdout=out, stderr=err, start_new_session=True)
            try:
                # The child is already covered by finally before this fallible emit.
                self.frame_writer(self.process_frame, dict(status='ACTUAL_DIRECT_TOOL_STARTED', pid=child.pid,
                      session=child.pid, parentPid=os.getpid(), operatorPid=os.getppid(),
                      argv=argv, startedMonotonic=start,observedChildren=self.observed), SLOTS['PROCESS'])
                code = child.wait(timeout=max(0, self.deadline-time.monotonic()))
            except subprocess.TimeoutExpired:
                if child.poll() is None:
                    try:
                        os.killpg(child.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                code = child.wait()
                raise
            finally:
                if child.poll() is None:
                    try:
                        os.killpg(child.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                code = child.wait()
                observation = dict(sequence=len(self.observed)+1,pid=child.pid,parentPid=os.getpid(),
                                   exitCode=code,seconds=time.monotonic()-start,
                                   argvSha256=hashlib.sha256(json.dumps(argv,separators=(',',':')).encode()).hexdigest())
                self.observed.append(observation)
                row = dict(argv=argv,**observation,stdout=None,stderr=None,logFinalization='NOT_COMPLETED')
                self.rows.append(row)
                # Actual wait/reap facts enter the reserved Root channel BEFORE fallible SHM log work.
                self.frame_writer(self.process_frame,dict(status='ACTUAL_DIRECT_CHILD_EXIT_OBSERVED',
                      observedChildren=self.observed,driverPid=os.getpid(),operatorPid=os.getppid()),SLOTS['PROCESS'])
                out.flush(); err.flush()
                os.fsync(out.fileno()); os.fsync(err.fileno())
                row.update(stdout=r.pin(stdout),stderr=r.pin(stderr),logFinalization='COMPLETE')
                r.emit(self.phase / (stem + '.json'), row)
                self.lock_check()
        r.need(code == 0, 'Actual tool failed; raw diagnostics retained: ' + stem)
        return stdout.read_text(errors='replace')


def require_notice_adoption(delta, adoption, terminal, released):
    """The artifact receipt contains the postimage; the actual terminal witnesses exit."""
    exit_code = r.pointer(terminal,delta['terminalExitCodePointer'])
    r.need(type(exit_code) is int and exit_code == 0 and terminal['status'] == 'CLOSED0'
           and terminal['errors'] == [] and terminal['lockReleased'] is True
           and terminal['lockFdClosed'] is True and released['fdClosed'] is True,
           'Actual canonical notice terminal/release did not close0')
    r.need(r.identity(r.pointer(adoption,delta['postPinPointer'])) == delta['source']
           and r.identity(r.pointer(terminal,delta['terminalResultPointer'])) == delta['adoption']
           and r.identity(r.pointer(terminal,delta['terminalReleasePointer'])) == delta['release']
           and r.pointer(released,delta['releasedPointer']) is True
           and r.identity(r.pointer(released,delta['releasedResultPointer'])) == delta['adoption']
           and type(adoption['pid']) is int and adoption['pid'] > 0
           and adoption['pid'] == terminal['pid'] == released['pid'],
           'Notice receipt/postimage/terminal/release identity join differs')


def resource_role(binding, role, cohort):
    item = binding['resources'][role]
    r.need(item['mode'] == 'QUALIFIED_CURRENT_LINKED_PACKAGE',
           'Only reviewed exact resource-package reuse is implemented; no inferred AAPT rebuild')
    proof = r.read(item['currentOriginAssociation'])
    role_r = binding['program']['runtimeR' if role == 'APP' else 'testOwnR']
    r.need(proof['kind'] == 'CURRENT_LINKED_RESOURCE_ASSET_JAVARES_ASSOCIATION'
           and proof['cohort'] == binding['cohort'] and proof['role'] == role
           and proof['package'] == item['package'] and proof['runtimeR'] == role_r
           and proof['manifest'] == item['manifest'] and proof['assets'] == item['assets']
           and proof['javaResources'] == item['javaResources'], 'Resource/source/R/member association differs')
    r.source_rows(proof['currentInputRows'])
    r.need(proof['completeRuntimeGraph'] == binding['runtime'][role]['graph'],
           'Resource runtime graph closure differs')
    r.need(proof['runtimeOriginManifest'] == binding['runtime'][role][
        'externalJoin' if role == 'APP' else 'externalDelta'], 'Resource external origin manifest differs')
    inventory = r.zip_inventory(item['package'], binding['program']['maxContainerBytes'])
    r.need({n:{k:v[k] for k in ('bytes','sha256')} for n,v in inventory.items()} == proof['packageMembers'],
           'Complete resource package member identity differs')
    r.verify(item['package']); r.verify(item['manifest'])
    if role == 'APP':
        delta = binding['noticeAssetDelta']
        r.need(delta['name'] == 'native-ui-notices.txt' and delta['source']['bytes'] == 159703
               and delta['source']['sha256'] == '755ca518847979d9234ab5ed6fb8a1ed618a7c39a3d76d7de13d56975b44d0bd',
               'Current adopted library notice delta must not reuse old merged 08eae bytes')
        adoption = r.read(delta['adoption']); terminal = r.read(delta['terminal'])
        released = r.read(delta['release'])
        require_notice_adoption(delta,adoption,terminal,released)
        r.verify(delta['source'])
        mapped = [x for x in item['assets'] if x['name'] == delta['name']]
        r.need(len(mapped) == 1 and all(mapped[0]['file'][k] == delta['source'][k] for k in ('bytes','sha256')),
               'Actual mapped APP notice differs from current canonical postimage')
    return item


def program_plan_stage(binding, role, c):
    app_ref = None
    if role == 'TEST':
        predecessor(binding, 'APP'); app_ref = binding['predecessors']['APP']
    origins, shared = r.runtime_origins(binding['runtime'], role)
    # Both actual graph collections use explicit genuine record mappings, never an assumed platform schema.
    graph = binding['runtime'][role]
    r.collection(graph['collection'], graph['collectionMapping'], graph['collectedExpected'])
    r.need(graph['collectedExpected']['graph'] == graph['graph']
           and graph['collectedExpected']['driverExitCode'] == 0, 'Actual graph closure exit/identity required')
    plan = r.program_plan(c, role, origins, binding['program'])
    return dict(role=role, programPlan=plan,appCheckpoint=app_ref,
                runtimeOriginKeys=sorted(([x['container']['sha256'], x.get('member')] for x in origins),
                                        key=lambda x:(x[0], x[1] or '')),
                sharedAPPOrigins=shared)


def program_stage(binding, role, c, phase):
    _, planned = predecessor(binding, 'PROGRAM_PLAN_'+role)
    if role == 'TEST':
        predecessor(binding, 'APP')
        r.need(planned['appCheckpoint'] == binding['predecessors']['APP'], 'Foreign APP before TEST programme')
    origins, shared = r.runtime_origins(binding['runtime'], role)
    r.need(shared == planned['sharedAPPOrigins'], 'Planned shared origin changed')
    program = r.program_jar(phase/'program.jar',c,role,origins,binding['program'],
                            expected_plan=planned['programPlan'])
    return dict(role=role,program=program,programAllocation=r.allocated_identity(program['file']),
                retirementGenerations={program['file']['path']:lifecycle.output_generation(program['file'])},
                programmePlanCheckpoint=binding['predecessors']['PROGRAM_PLAN_'+role],
                appCheckpoint=planned['appCheckpoint'],runtimeOriginKeys=planned['runtimeOriginKeys'],
                sharedAPPOrigins=shared,derivedOutputPhase=str(phase))


def d8_stage(binding, role, phase, commands):
    _, source = predecessor(binding, 'PROGRAM_'+role)
    program = source['program']; r.verify(program['file'])
    dex = phase / 'dex'
    dex.mkdir()
    tools = binding['tools']
    argv = java_prefix(binding, phase) + ['-cp', tools['d8Jar']['path'],
            'com.android.tools.r8.D8', '--debug', '--min-api', '28', '--output', str(dex),
            '--lib', tools['androidJar']['path']]
    r.need(binding['program']['coreLibraryDesugaring'] == 'DISABLED_BY_PINNED_CURRENT_SOURCE',
           'Core-library desugaring/L8 requires a separate exact reviewed recipe')
    if role == 'TEST':
        _, actual_app = predecessor(binding, 'APP')
        _, app = predecessor(binding, 'PROGRAM_APP')
        r.need(source['appCheckpoint'] == binding['predecessors']['APP']
               and actual_app['programmeCheckpoint'] == binding['predecessors']['PROGRAM_APP']
               and actual_app['program']['file'] == app['program']['file'],
               'TEST D8 APP checkpoint/programme chain differs')
        # The entire exact APP program, including its retained shared runtime, is classpath not TEST program.
        r.verify(app['program']['file'])
        argv += ['--classpath', app['program']['file']['path']]
        r.need({(x['container']['sha256'], x.get('member')) for x in source['sharedAPPOrigins']} <=
               set(tuple(x) for x in app['runtimeOriginKeys']), 'TEST shared origins absent from APP')
    argv += [program['file']['path']]
    programme_file = r.identity(program['file'])
    app_programme_file = r.identity(app['program']['file']) if role == 'TEST' else None
    del program, source
    if role == 'TEST':
        del actual_app, app
    commands.d8_overlap = binding.get('d8ParentOverlap') is not None
    commands.run(argv)
    _, source = predecessor(binding, 'PROGRAM_'+role)
    program = source['program']
    r.need(r.identity(program['file']) == programme_file, 'Programme identity changed across D8')
    if role == 'TEST':
        _, app = predecessor(binding, 'PROGRAM_APP')
        r.need(r.identity(app['program']['file']) == app_programme_file,
               'APP programme identity changed across TEST D8')
    r.need(sum(p.stat().st_size for p in dex.glob('*.dex')) <= binding['program']['maxDexBytes'][role],
           'Actual DEX exceeds candidate bound; retain failed outputs and reprice, no retry')
    outputs = list(dex.iterdir())
    r.need(all(p.is_file() and not p.is_symlink() for p in outputs), 'Unclassified D8 directory output KEEP')
    files = {p.name:r.pin(p) for p in sorted(outputs)}
    r.need(files and all(n.endswith('.dex') for n in files), 'Unclassified D8 output is not discardable')
    return dict(role=role, program=program, dexDirectory=str(dex), dexFiles=files,
                dexAllocation={n:r.allocated_identity(row) for n,row in files.items()},
                retirementGenerations={row['path']:lifecycle.output_generation(row) for row in files.values()},
                runtimeOriginKeys=source['runtimeOriginKeys'], sharedAPPOrigins=source['sharedAPPOrigins'],
                programmeCheckpoint=binding['predecessors']['PROGRAM_'+role],
                appCheckpoint=binding['predecessors']['APP'] if role == 'TEST' else None,
                appProgrammeCheckpoint=binding['predecessors']['PROGRAM_APP'] if role == 'TEST' else None,
                appProgrammeFile=app['program']['file'] if role == 'TEST' else None,
                derivedOutputPhase=str(phase), directD8Commands=commands.rows)


def plan_stage(binding, role, c):
    _, source = predecessor(binding, 'D8_'+role)
    resources = resource_role(binding, role, c)
    native = binding['native4'] if role == 'APP' else []
    plan = r.measured_member_plan(resources, source['dexFiles'], native, binding['program']['maxContainerBytes'])
    return dict(role=role, memberPlan=plan, resources=resources, program=source['program'],
                dexDirectory=source['dexDirectory'], dexFiles=source['dexFiles'],
                dexCheckpoint=binding['predecessors']['D8_'+role],
                programmeCheckpoint=source['programmeCheckpoint'],
                appCheckpoint=source['appCheckpoint'],appProgrammeCheckpoint=source['appProgrammeCheckpoint'],
                appProgrammeFile=source['appProgrammeFile'],
                runtimeOriginKeys=source['runtimeOriginKeys'], sharedAPPOrigins=source['sharedAPPOrigins'])


def assemble_stage(binding, role, c, phase):
    _, source = predecessor(binding, 'PLAN_'+role)
    resources = resource_role(binding, role, c)
    r.need(resources == source['resources'], 'Current resource role differs from measured plan')
    native = binding['native4'] if role == 'APP' else []
    plan = r.measured_member_plan(resources, source['dexFiles'], native, binding['program']['maxContainerBytes'])
    r.need(plan == source['memberPlan'], 'Measured complete member plan changed')
    apk = r.assemble(phase / (role.lower() + '-unsigned.apk'), resources['package'], Path(source['dexDirectory']),
                     resources['assets'], resources['javaResources'], native,
                     binding['program']['maxContainerBytes'], plan['logicalBytes'],
                     plan['unsignedFileBoundBytes'], binding['program']['zipMetadataReserveBytes'])
    r.need({n:{k:v[k] for k in ('bytes','sha256','compression')} for n,v in apk['entries'].items()} ==
           {n:{k:v[k] for k in ('bytes','sha256','compression')} for n,v in plan['members'].items()},
           'Actual APK differs from complete measured plan')
    return dict(role=role, program=source['program'], unsigned=apk, resources=resources,
                runtimeOriginKeys=source['runtimeOriginKeys'], sharedAPPOrigins=source['sharedAPPOrigins'],
                programmeCheckpoint=source['programmeCheckpoint'],
                dexCheckpoint=source['dexCheckpoint'],memberPlanCheckpoint=binding['predecessors']['PLAN_'+role],
                appCheckpoint=source['appCheckpoint'],appProgrammeCheckpoint=source['appProgrammeCheckpoint'],
                appProgrammeFile=source['appProgrammeFile'],
                memberPlan=plan, looseDexFiles=source['dexFiles'],
                coreLibraryDesugaring=False, normalGradleProducer=False)


def require_unsigned_pair(app_ref, test_ref, app, test):
    r.need(test['appCheckpoint'] == app_ref
           and test['appProgrammeCheckpoint'] == app['programmeCheckpoint']
           and test['appProgrammeFile'] == app['program']['file'],
           'TEST was compiled for a different APP checkpoint/programme')
    return dict(APP=app_ref,TEST=test_ref)


def require_signed_pair(pair, unsigned_roles, inspection_ref, inspected,
                        sign_app_ref, sign_app, sign_test):
    r.need(inspected['pairCheckpoints'] == pair and inspected['roles'] == unsigned_roles,
           'Final inspection chose a foreign unsigned inspection chain')
    for role, sign in [('APP',sign_app),('TEST',sign_test)]:
        carry = sign['fullZipPayloadCarry'][role]
        r.need(sign['inspectionCheckpoint'] == inspection_ref and sign['pairCheckpoints'] == pair
               and carry['unsigned'] == unsigned_roles[role]
               and carry['signed'] == sign['signedRoles'][role],
               'Signed role belongs to a different unsigned pair/inspection')
    r.need(sign_test['predecessorReceipts']['SIGN_APP'] == sign_app_ref,
           'TEST signing selected a foreign APP signing checkpoint')


def require_consumption_chain(consumed, pair, inspection, producers):
    r.need(consumed['inspectionClosure'] == inspection and consumed['producerClosures'] == producers
           and all(consumed['predecessorReceipts'][role] == ref for role,ref in pair.items()),
           'Consumed output belongs to a foreign inspection/producer pair')


def inspect_pair(binding, c, phase, commands, signed=False):
    _, app = predecessor(binding, 'APP')
    _, test = predecessor(binding, 'TEST')
    pair = require_unsigned_pair(binding['predecessors']['APP'],binding['predecessors']['TEST'],app,test)
    unsigned_roles = dict(APP=app['unsigned']['file'],TEST=test['unsigned']['file'])
    if signed:
        roles = {}
        aligned_storage = {}
        sign_contexts = {}
        for role in ('APP', 'TEST'):
            _, sign = predecessor(binding, 'SIGN_'+role)
            sign_contexts[role] = sign
            roles[role] = sign['signedRoles'][role]
            aligned = sign['fullZipPayloadCarry'][role]['aligned']
            retired_aligned = binding['retirements'].get('ALIGNED_'+role)
            if retired_aligned is None:
                r.verify(aligned)
                aligned_storage[role] = dict(state='PRESENT_VERIFIED',file=aligned)
            else:
                r.need(retired_aligned == binding['predecessors']['RETIRE_ALIGNED_'+role],
                       'Foreign aligned retirement receipt')
                _, consumed = predecessor(binding, 'RETIRE_ALIGNED_'+role)
                require_consumption_chain(consumed,pair,binding['predecessors']['INSPECT_UNSIGNED'],
                                          [binding['predecessors']['SIGN_'+role]])
                r.need(consumed['consumedDerivedRoles'] == [aligned] and not Path(aligned['path']).exists(),
                       'Aligned consumed-role receipt differs')
                aligned_storage[role] = dict(state='EXPLICITLY_CONSUMED',receipt=retired_aligned)
        _, inspected = predecessor(binding, 'INSPECT_UNSIGNED')
        require_signed_pair(pair,unsigned_roles,binding['predecessors']['INSPECT_UNSIGNED'],inspected,
                            binding['predecessors']['SIGN_APP'],sign_contexts['APP'],sign_contexts['TEST'])
    else:
        roles = unsigned_roles
    expected_inputs = sorted([app['program']['file'], test['program']['file']] +
                            list(app['looseDexFiles'].values()) + list(test['looseDexFiles'].values()),
                            key=lambda x:x['path'])
    storage = dict(ALIGNED=aligned_storage) if signed else {}
    retired = binding['retirements'].get('INPUTS')
    if retired is not None:
        r.need(signed, 'Unsigned inspection must precede derived input retirement')
        r.need(retired == binding['predecessors']['RETIRE_INPUTS'], 'Foreign input retirement receipt')
        _, consumed = predecessor(binding, 'RETIRE_INPUTS')
        require_consumption_chain(consumed,pair,binding['predecessors']['INSPECT_UNSIGNED'],
                                  [app['programmeCheckpoint'],app['dexCheckpoint'],
                                   test['programmeCheckpoint'],test['dexCheckpoint']])
        r.need(consumed['consumedDerivedRoles'] == expected_inputs and
               all(not Path(x['path']).exists() for x in expected_inputs), 'Consumed derived role mismatch')
        storage['INPUTS'] = dict(state='EXPLICITLY_CONSUMED', receipt=retired)
    else:
        for row in expected_inputs:
            r.verify(row)
        storage['INPUTS'] = dict(state='PRESENT_VERIFIED', files=expected_inputs)
    dex = load_recipe(binding['recipes']['dex'])
    app_types = dex['inspect_apk'](Path(roles['APP']['path']), app['program']['classNames'], [])
    test_types = dex['inspect_apk'](Path(roles['TEST']['path']), test['program']['classNames'], c['selectors'])
    overlap = set(app_types['defined_classes']) & set(test_types['defined_classes'])
    r.need(not overlap, 'Direct APP/TEST overlap; exact producer-specific qualification required: ' +
           ','.join(sorted(overlap)[:16]))
    r.need(not (set(s.split('#')[0] for s in c['selectors']) & set(app_types['defined_classes'])),
           'Selected TEST owner in APP')
    # Reuse the exact maintained JUnit inspectors with only namespace selection configured.
    dex_module = types.ModuleType('dex_checks'); dex_module.__dict__.update(dex)
    old_module = sys.modules.get('dex_checks'); sys.modules['dex_checks'] = dex_module
    try:
        junit = load_recipe(binding['recipes']['junit'])['inspect']
    finally:
        if old_module is None:
            sys.modules.pop('dex_checks', None)
        else:
            sys.modules['dex_checks'] = old_module
    inventories = {}
    for prefix, all_methods in c['namespaceDeclarations'].items():
        junit.__globals__['APP_PREFIX'] = 'L' + prefix.replace('.', '/') + '/'
        result = junit(Path(roles['TEST']['path']), set(all_methods))
        r.need(result['status'] == 'PASS' and result['runtimeAnnotationCounts'].get('Test') == len(all_methods),
               'Actual complete namespace JUnit inventory differs')
        inventories[prefix] = result
    entries = r.zip_inventory(roles['APP'], binding['program']['maxContainerBytes'])
    native_proof = r.native_identity_reuse(entries, binding['native4'], binding['nativeProofAssociation'])
    test_entries = r.zip_inventory(roles['TEST'], binding['program']['maxContainerBytes'])
    r.need(not any(n.startswith('lib/') for n in test_entries), 'Unexpected TEST native payload')
    for role, package in [('APP', 'app.smallthingz.alldoc'), ('TEST', 'app.smallthingz.alldoc.test')]:
        badging = commands.run([binding['tools']['aapt']['path'], 'dump', 'badging', roles[role]['path']])
        r.need("package: name='" + package + "'" in badging and "sdkVersion:'28'" in badging
               and "targetSdkVersion:'37'" in badging, 'Actual package/SDK roles differ')
        if role == 'APP':
            r.need('application-debuggable' in badging, 'Actual QA APP must be debuggable')
        if signed:
            commands.run([binding['tools']['zipalign']['path'], '-c', '-P', '16', '4', roles[role]['path']])
    manifest = commands.run([binding['tools']['aapt']['path'], 'dump', 'xmltree',
                             roles['TEST']['path'], 'AndroidManifest.xml'])
    for literal in ('androidx.test.runner.AndroidJUnitRunner', 'app.smallthingz.alldoc'):
        r.need(literal in manifest, 'Actual TEST registration/target absent')
    return dict(roles=roles,pairCheckpoints=pair, app=app_types, test=test_types, completeNamespaceJUnit=inventories,
                productionShadowOverlap=[], native4=list(r.NATIVE), nativeHelpersUnchanged=True,
                nativeStaticIdentityReuse=native_proof, apkAlignmentQualified=signed,
                unsignedAlignmentPending=not signed,
                derivedStorage=storage,
                normalGradleProducer=False, runtimeQualified=False, signed=signed)


def sign_role(binding, role, phase, commands):
    _, inspected = predecessor(binding, 'INSPECT_UNSIGNED')
    if role == 'TEST':
        _, signed_app = predecessor(binding, 'SIGN_APP')
        r.need(signed_app['inspectionCheckpoint'] == binding['predecessors']['INSPECT_UNSIGNED']
               and signed_app['pairCheckpoints'] == inspected['pairCheckpoints']
               and signed_app['fullZipPayloadCarry']['APP']['unsigned'] == inspected['roles']['APP'],
               'TEST signing APP role/unsigned inspection differs')
        r.verify(signed_app['signedRoles']['APP'])
    config = binding['signing']
    # Custody is an input witness; keys are read only by actual apksigner, never by this reader/author.
    custody = r.read(config['custody'])
    r.need(r.pointer(custody, config['custodyMapping']['identity']) == config['identity']
           and r.pointer(custody, config['custodyMapping']['certificateSha256']) == config['certificateSha256'],
           'Existing signing custody/identity mismatch')
    r.need(config['certificateSha256'] == '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd',
           'Maintained certificate identity required')
    output = {}; carry = {}
    for role, original in [(role, inspected['roles'][role])]:
        inventory = r.zip_inventory(original, binding['program']['maxContainerBytes'])
        bounds = r.alignment_and_signature_bounds(original, inventory, binding['planPolicy']['signatureHeadroomBytes'])
        aligned = phase / (role.lower() + '-aligned.apk')
        commands.run([binding['tools']['zipalign']['path'], '-P', '16', '4', original['path'], str(aligned)])
        r.need(aligned.stat().st_size <= bounds['alignedFileBoundBytes'],
               'Actual aligned APK exceeds priced cap; output KEEP')
        commands.run([binding['tools']['zipalign']['path'], '-c', '-P', '16', '4', str(aligned)])
        target = phase / (role.lower() + '-signed.apk')
        argv = java_prefix(binding, phase) + ['-jar', binding['tools']['apksignerJar']['path'],
                'sign', '--ks', config['keystorePath'],
                '--ks-key-alias', config['alias'], '--ks-pass', 'env:' + config['storePasswordEnvironment'],
                '--key-pass', 'env:' + config['keyPasswordEnvironment'], '--v1-signing-enabled', 'false',
                '--v2-signing-enabled', 'true', '--v3-signing-enabled', 'true', '--v4-signing-enabled', 'false',
                '--out', str(target), str(aligned)]
        commands.run(argv)
        r.need(target.stat().st_size <= bounds['signedFileBoundBytes'],
               'Actual signed APK exceeds priced cap; output KEEP')
        report = commands.run(java_prefix(binding, phase) +
                              ['-jar', binding['tools']['apksignerJar']['path'],
                               'verify', '--verbose', '--print-certs', str(target)])
        r.need('Verified using v2 scheme (APK Signature Scheme v2): true' in report
               and 'Verified using v3 scheme (APK Signature Scheme v3): true' in report
               and config['certificateSha256'] in report.lower().replace(':', ''), 'Signature/certificate differs')
        signed_pin = r.pin(target)
        before = r.zip_inventory(original, binding['program']['maxContainerBytes'])
        after = r.zip_inventory(signed_pin, binding['program']['maxContainerBytes'])
        r.need(before == after, 'Full ALL-entry unsigned/signed payload carry differs')
        output[role] = signed_pin
        carry[role] = dict(unsigned=original, aligned=r.pin(aligned), signed=signed_pin,
                           allZipEntries=after, v2=True, v3=True, certificateSha256=config['certificateSha256'])
    return dict(role=role, signedRoles=output, fullZipPayloadCarry=carry,
                retirementGenerations={carry[role]['aligned']['path']:lifecycle.output_generation(carry[role]['aligned'])},
                inspectionCheckpoint=binding['predecessors']['INSPECT_UNSIGNED'],
                pairCheckpoints=inspected['pairCheckpoints'],
                measuredBounds=bounds, derivedOutputPhase=str(phase), runtimeQualified=False)






def required_new_shm(binding):
    """Actual predecessor measurements, with separate retained-floor accounting by operator."""
    stage = binding['stage']; policy = binding['planPolicy']
    overhead = policy['logsMetadataDirectoriesBytes'] + policy['reserveBytes']
    role = stage.rsplit('_',1)[-1]
    if stage.startswith('PROGRAM_PLAN_'):
        return overhead
    if stage.startswith('PROGRAM_'):
        _, planned = predecessor(binding, 'PROGRAM_PLAN_'+role)
        return planned['programPlan']['prospectiveFileBoundBytes'] + overhead
    if stage.startswith('D8_'):
        return binding['program']['maxDexBytes'][role] + policy['d8ScratchBytes'][role] + overhead
    if stage in ('APP','TEST'):
        _, context = predecessor(binding, 'PLAN_'+stage)
        return context['memberPlan']['unsignedFileBoundBytes'] + overhead
    if stage.startswith('SIGN_'):
        _, context = predecessor(binding, 'INSPECT_UNSIGNED')
        unsigned = context['roles'][role]
        inventory = r.zip_inventory(unsigned, binding['program']['maxContainerBytes'])
        bounds = r.alignment_and_signature_bounds(unsigned, inventory, policy['signatureHeadroomBytes'])
        return bounds['alignedFileBoundBytes'] + bounds['signedFileBoundBytes'] + policy['signScratchBytes'] + overhead
    return overhead


def main():
    entry_started = time.monotonic()
    parser = argparse.ArgumentParser()
    parser.add_argument('--bindings', required=True)
    parser.add_argument('--bindings-sha256', required=True)
    parser.add_argument('--stage', choices=STAGES, required=True)
    # Paths, not mutually self-hashing records: COMMAND -> fixed paths; admission/operator -> COMMAND/B.
    parser.add_argument('--command', required=True)
    parser.add_argument('--resource-admission', required=True)
    parser.add_argument('--operator-start', required=True)
    parser.add_argument('--operator-mapping', required=True)
    parser.add_argument('--council', required=True)
    parser.add_argument('--consumer-closure')
    args = parser.parse_args()
    path = Path(args.bindings).resolve(strict=True)
    bp = r.pin(path); r.need(bp['sha256'] == args.bindings_sha256, 'Exact bindings SHA')
    b = r.read(bp)
    r.need(b['kind'] == r.KIND and b['stage'] == args.stage and b['actual'] is not None,
           'Source template/unbound stage is not executable')
    r.need(not any(k.startswith('_') for k in b), 'Caller-supplied internal tracking state forbidden')
    expected_predecessors = declared_predecessor_keys(b)
    overlap = b.get('d8ParentOverlap')
    if overlap is not None:
        r.need(args.stage.startswith('D8_'), 'Parent overlap option is D8-only')
        d8g.require_profile(r.read(overlap),b['cohort'],b['predecessors'],d8g.runtime_identity(r.pin))
    consumer_path = require_external_consumer_cli(args.stage,args.consumer_closure,b)
    consumer_pin = r.pin(consumer_path) if consumer_path is not None else None
    for name, source in b['sourceFiles'].items():
        r.verify(source)
    r.need(b['sourceFiles'] == source_identity(), 'Exact implementation source pins')
    command_pin = r.pin(args.command)
    command = r.read(command_pin)
    r.need(command['argv'] == [sys.executable, '-B', str(Path(__file__).resolve())] + sys.argv[1:],
           'Actual literal command differs')
    council_pin = r.pin(args.council)
    council = r.read(council_pin)
    r.need(council['decision'] == 'ACCEPT' and council['scope'] == 'independent-staged-sdk-qa-debug-source'
           and council['code'] == b['sourceFiles'], 'Exact independent Source council required')
    operator_pin = r.pin(args.operator_start)
    mapping_pin = r.pin(args.operator_mapping)
    operator_mapping = r.read(mapping_pin)
    r.collection(operator_pin,operator_mapping,
                 operator_collection_expected(os.getppid(),args.stage,bp,command_pin,consumer_pin))
    admission_pin = r.pin(args.resource_admission)
    lock = Path(b['lock']['path'])
    r.need(lock == LOCK and LOCK.resolve(strict=True) == LOCK
           and b['lock']['identity'] == dict(dev=26, ino=952175, mode=0o600,
                                            uid=1000, gid=1000, nlink=1), 'Exact physical named lock contract')
    fd = os.open(lock, os.O_RDWR | os.O_NOFOLLOW)
    locked = False
    release_record = None
    critical = None
    ownership = dict(path=None,directory=None,slots={})
    result_pin = None; terminal_pin = None; root_codes = []
    try:
        lock_guard(fd, b['lock']['identity'])
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        locked = True
        lock_guard(fd, b['lock']['identity'])
        bill = b['bill']; admission = r.read(admission_pin)
        r.need(admission['bindings'] == bp and admission['stage'] == args.stage
               and admission['command'] == command_pin and admission['phase'] == b['phase']
               and admission['bill'] == bill and admission['fit'] is True
               and admission['operatorPid'] == os.getppid(), 'Exact fresh operator admission/bill')
        r.need(all(type(bill[k]) is int and bill[k] > 0 for k in ('fullRssBytes','RootBytes','SHMBytes','seconds')),
               'Unpriced full stage bill')
        vm = bill['jvm']
        r.need(all(type(v) is int and v >= 0 for v in vm.values())
               and all(type(v) is int and v >= 0 for v in bill['simultaneousNewSHMComponents'].values()),
               'Negative or untyped resource component')
        jvm_rss = sum(vm[k] for k in
               ('heapBytes','metaspaceBytes','codeCacheBytes','directBytes','vmStackAndNativeBytes'))
        if overlap is not None:
            r.need(bill['pythonRssBytes'] == d8g.PARENT_AS_BYTES
                   and bill['pythonPrePostRssBytes'] >= 512*1024*1024
                   and bill['fullRssBytes'] >= max(bill['pythonPrePostRssBytes'],
                                                  bill['pythonRssBytes']+jvm_rss),
                   'Full 512 pre/post versus AS-guarded256 overlap envelope required')
        else:
            r.need(bill['fullRssBytes'] >= bill['pythonRssBytes'] + jvm_rss,
                   'Full simultaneous Python/JVM RSS components underpriced')
        r.need(bill['fullRssBytes'] >= bill['pythonRssBytes'] + bill['nonJvmChildRssBytes'],
               'Serial aapt/zipalign native child RSS omitted')
        r.need(bill['RootBytes'] >= sum(SLOTS.values()) + bill['rootClosureAndReserveBytes']
               and bill['SHMBytes'] >= sum(bill['simultaneousNewSHMComponents'].values())
               and bill['retirementCreditBytes'] == 0, 'Full two-FS overlap/reserves/KEEP bill required')
        r.need(b['retainedFloors'] == RETAINED_FLOORS, 'User retained floors cannot be lowered')
        for root, key in [(Path('/workspace/alldoc'), 'RootBytes'), (Path('/dev/shm'), 'SHMBytes')]:
            space = os.statvfs(root)
            r.need(space.f_bavail * space.f_frsize >= bill[key]+RETAINED_FLOORS[key], 'Fresh two-FS fit/floor differs')
        # Full memory algorithm and no-active-JVM/current-consumer checks are in the exact Source-bound operator admission.
        r.need(admission['freshMemoryQualified'] is True and admission['knownConsumersReconciled'] is True,
               'Full actual memory/current-use admission absent')
        c = r.qualify_cohort(b['cohort'])
        encoding = b['encodingContract']
        r.need(encoding['pythonVersion'] == list(sys.version_info[:3])
               and encoding['zlibCompileVersion'] == zlib.ZLIB_VERSION
               and encoding['zlibRuntimeVersion'] == zlib.ZLIB_RUNTIME_VERSION
               and encoding['pythonExecutable'] == r.pin(Path(sys.executable).resolve())
               and encoding['zipfileSource'] == r.pin(Path(zipfile.__file__).resolve()),
               'Exact selected Python/ZIP/zlib implementation identity required')
        r.need(encoding['parameters'] == dict(rawWindowBits=-15,memLevel=8,programLevel=1,apkLevel=6,
               flush='Z_FINISH_ONCE',writestr='one complete bytes write to seekable archive'),
               'Declared writer parameters must match this exact Source recipe')
        policy = b['planPolicy']
        r.need(policy['logsMetadataDirectoriesBytes'] >= 16*1024*1024
               and policy['reserveBytes'] >= 16*1024*1024
               and policy['d8ScratchBytes']['APP'] >= 64*1024*1024
               and policy['d8ScratchBytes']['TEST'] >= 32*1024*1024
               and policy['signScratchBytes'] >= 32*1024*1024,
               'Source prospective scratch/metadata/reserve floors cannot silently decrease')
        r.need(bill['SHMBytes'] >= required_new_shm(b), 'Measured stage bill underprices new outputs')
        minimum_python = 256 if overlap is not None else 768 if args.stage.startswith('INSPECT_') else 256 if args.stage.startswith(('SIGN_','RETIRE_')) else 512
        r.need(bill['pythonRssBytes'] >= minimum_python*1024*1024,
               'No unreviewed Python RSS reduction from frozen map/parser envelopes')
        if args.stage.startswith(('SIGN_','INSPECT_')):
            r.need(bill['nonJvmChildRssBytes'] >= 128*1024*1024, 'Native tool RSS candidate omitted')
        if args.stage.startswith('D8_'):
            r.need(vm['heapBytes'] >= (1024 if args.stage == 'D8_APP' else 768)*1024*1024
                   and vm['metaspaceBytes'] >= 256*1024*1024 and vm['codeCacheBytes'] >= 128*1024*1024
                   and vm['directBytes'] >= 128*1024*1024 and vm['vmStackAndNativeBytes'] >= 256*1024*1024,
                   'D8 JVM candidate cannot shrink without a separately reviewed Source change')
        if args.stage.startswith('SIGN_'):
            r.need(vm['heapBytes'] >= 512*1024*1024 and vm['metaspaceBytes'] >= 128*1024*1024
                   and vm['codeCacheBytes'] >= 64*1024*1024 and vm['directBytes'] >= 64*1024*1024
                   and vm['vmStackAndNativeBytes'] >= 128*1024*1024, 'Signer JVM candidate underpriced')
        for row in b['tools'].values():
            r.verify(row)
        protected_map = {x['path']:x for x in b['guards'] + [x['file'] for x in b['native4']] + list(b['sourceFiles'].values())}
        for role in ('APP','TEST'):
            for row in list(c['roles'][role]['files'].values()) + list(c['roles'][role]['javaFiles'].values()) + c['roles'][role]['sourceRows']:
                protected_map[row['path']] = r.identity(row)
        for key in ('actualUiCompileJar','actualUiModuleMetadata','actualUiOwnR','actualAppOwnR','actualAppRuntimeR'):
            row=c['outputRoles'][key]; protected_map[row['path']]=r.identity(row)
        protected = list(protected_map.values())
        before = [r.verify(x) for x in protected]
        lock_guard(fd, b['lock']['identity'])
        for key in ('JDK_JAVA_OPTIONS','JAVA_TOOL_OPTIONS','_JAVA_OPTIONS'):
            r.need(os.environ.get(key, '') == '' and b['environment'].get(key, '') == '',
                   'Inherited JVM flags require explicit repriced Source; not silently removed: ' + key)
        phase = Path(b['phase']); critical = Path(b['criticalDirectory'])
        r.need(phase.is_absolute() and phase.resolve(strict=False) == phase
               and phase.is_relative_to(Path('/dev/shm/alldoc-control8a-build-c64cc5a'))
               and critical.is_absolute() and critical.resolve(strict=False) == critical
               and critical.is_relative_to(Path('/workspace/alldoc/.work/qualification')),
               'Stage bulk and critical records must use their priced physical filesystems')
        phase.mkdir(mode=0o700); ownership['path'] = critical
        commands = types.SimpleNamespace(rows=[],observed=[])
        errors = []; code = 1; context_pin = None
        write_owned = lambda path,value,size: owned_frame(ownership,path,value,size)
        try:
            reserve(critical,ownership)
            r.emit(phase/'ROOT-RECORD-BUDGET.json',preflight_root_records(b,bp,command_pin,phase,critical))
            environment = dict(os.environ); environment.update(b['environment'])
            environment['TMPDIR'] = str(phase/'tmp'); Path(environment['TMPDIR']).mkdir()
            commands = Commands(phase,entry_started+bill['seconds'],environment,critical/'PROCESS.frame',
                                lambda:lock_guard(fd,b['lock']['identity']),write_owned)
            r.emit(phase/'ENTRY-INPUTS.json',dict(bindings=bp,command=command_pin,council=council_pin,
                   operatorStart=operator_pin,operatorMapping=mapping_pin,admission=admission_pin,
                   consumerClosure=consumer_pin,literalArgv=command['argv'],
                   driverPid=os.getpid(),operatorPid=os.getppid(),stage=args.stage))
            if args.stage.startswith('PROGRAM_PLAN_'):
                context = program_plan_stage(b,args.stage.rsplit('_',1)[1],c)
            elif args.stage.startswith('PROGRAM_'):
                context = program_stage(b, args.stage.rsplit('_',1)[1], c, phase)
            elif args.stage.startswith('D8_'):
                del c  # protected identities already materialized; no later D8 reader needs this validation view
                context = d8_stage(b, args.stage.rsplit('_',1)[1], phase, commands)
            elif args.stage.startswith('PLAN_'):
                context = plan_stage(b, args.stage.rsplit('_',1)[1], c)
            elif args.stage in ('APP', 'TEST'):
                context = assemble_stage(b, args.stage, c, phase)
            elif args.stage.startswith('SIGN_'):
                context = sign_role(b, args.stage.rsplit('_',1)[1], phase, commands)
            elif args.stage.startswith('RETIRE_'):
                def tracked_closed(row,stage,cohort):
                    r.need(row == b['predecessors'][stage] and cohort == b['cohort'], 'Foreign lifecycle predecessor')
                    return predecessor(b,stage)
                context = lifecycle.retire_stage(b,args.stage,phase,bp,tracked_closed,consumer_pin,command_pin)
            else:
                context = inspect_pair(b, c, phase, commands, args.stage == 'INSPECT_SIGNED')
            context.update(kind=r.KIND, stage=args.stage, cohort=b['cohort'], normalGradleProducer=False,
                           current71Qualified=False,runtimeQualified=False,sourceFiles=b['sourceFiles'],
                           predecessorReceipts=b.get('_usedPredecessors',{}))
            r.need(set(context['predecessorReceipts']) == expected_predecessors
                   and context['predecessorReceipts'] == b['predecessors'],
                   'Exact actual successor chain incomplete or contains unused declared receipts')
            context_pin = r.emit(phase/'DIRECT-CONTEXT.json', context)
            r.need([r.verify(x) for x in protected] == before, 'Protected Source/native/classes changed')
            code = 0
        except BaseException as exc:
            errors.append(type(exc).__name__ + ': ' + str(exc)); root_codes.append('BODY_FAILED')
        finally:
            try:
                lock_guard(fd, b['lock']['identity'])
                guard_after = [r.verify(x) for x in protected]
                r.need(guard_after == before, 'Post-stage guard mismatch')
            except BaseException as exc:
                code = 1; root_codes.append('POSTGUARD_FAILED')
                errors.append('postguard: '+str(exc)); guard_after = None
            report_pin = None
            try:
                report_pin = r.emit(phase/'FULL-STAGE-REPORT.json',dict(children=commands.rows,errors=errors,
                                    bodyExitCode=code,guardAfter=guard_after))
            except BaseException:
                code = 1; root_codes.append('SHM_REPORT_FAILED')
            # Full history is in report; Root summaries contain fixed statuses/codes and pins only.
            if owned_slot_allowed(ownership,'TERMINAL.frame') or owned_slot_allowed(ownership,'RESULT.frame'):
                publication = publish_root_summaries(critical,
                    dict(status='OBSERVED_DIRECT_BODY_TERMINAL',stage=args.stage,exitCode=code,
                         driverPid=os.getpid(),operatorPid=os.getppid(),bindings=bp,command=command_pin,
                         report=report_pin,childrenCount=len(commands.rows),errorCount=len(errors),errors=list(root_codes),
                         observedChildren=commands.observed),
                    dict(kind=r.KIND,stage=args.stage,driverPid=os.getpid(),operatorPid=os.getppid(),
                         bindings=bp,command=command_pin,cohort=b['cohort'],context=context_pin,
                         report=report_pin,guardsMatch=guard_after == before,normalGradleProducer=False,
                         combinedGradlePass=False,runtimeQualified=False,externallyCollectedDriverExitNotInferred=True),writer=write_owned)
            else:
                publication = dict(terminal=None,result=None,exitCode=1,errors=list(root_codes))
            terminal_pin = publication['terminal']; result_pin = publication['result']
            code = publication['exitCode']; root_codes = publication['errors']
        if code:
            raise RuntimeError('DIRECT_STAGE_FAILED; original child results retained; closure codes='+','.join(root_codes))
        return 0
    finally:
        unlock_ok = False; fd_closed = False; late_failure = False
        try:
            if locked:
                try:
                    lock_guard(fd,b['lock']['identity'])
                except BaseException:
                    root_codes.append('LOCK_GENERATION_FAILED'); late_failure = True
                try:
                    fcntl.flock(fd,fcntl.LOCK_UN); locked = False; unlock_ok = True
                except BaseException:
                    root_codes.append('UNLOCK_FAILED'); late_failure = True
            try:
                os.close(fd); fd_closed = True
            except BaseException:
                root_codes.append('FD_CLOSE_FAILED'); late_failure = True
            if owned_slot_allowed(ownership,'RELEASE.frame'):
                release_attempt = publish_root_release(critical,
                    dict(status='ACTUAL_DIRECT_STAGE_UNLOCK_RECORDED',released=unlock_ok,
                         fdClosed=fd_closed,
                         result=result_pin,terminal=terminal_pin,stage=args.stage,
                         driverPid=os.getpid(),operatorPid=os.getppid(),errors=list(root_codes)),
                    writer=lambda path,value,size:owned_frame(ownership,path,value,size))
                if release_attempt['failed']:
                    root_codes.append('RELEASE_FRAME_FAILED'); late_failure = True
        finally:
            if not fd_closed:
                # Never retry an uncertain close on a descriptor number that could be reused.
                # The original one unconditional close attempt is retained as failure.
                late_failure = True
        if late_failure:
            raise RuntimeError('DIRECT_CLOSURE_FAILED; joins may be NULL; codes='+','.join(root_codes))


if __name__ == '__main__':
    raise SystemExit(main())
