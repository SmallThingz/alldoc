"""Unexecuted Linux D8-only hook: bounded parent AS, unchanged Java limits.

No import-time observation, limit change, process, input read, or admission.
Actual runtime/profile identity must be qualified by the integrating driver.
"""
import functools
import hashlib
import json
import os
from pathlib import Path
import resource
import signal
import subprocess
import sys
import time

MIB = 1024 * 1024
ENTRY_BYTES = 192 * MIB
PARENT_AS_BYTES = 256 * MIB
STATUS_CAP = 16384
FRAME_CAP = 16384 - 40


def need(ok, message):
    if not ok:
        raise ValueError(message)


def launch_shape(argv, environment, cwd):
    need(type(argv) is list and 1 <= len(argv) <= 48, 'Finite D8 argv required')
    need(type(environment) is dict and len(environment) <= 128, 'Finite environment required')
    need(type(cwd) is str and cwd.startswith('/') and len(cwd.encode()) <= 4096,
         'Bounded absolute phase path')
    argv_bytes = 0
    for value in argv:
        need(type(value) is str and '\0' not in value and len(value.encode()) <= 4096,
             'Bounded string D8 argument')
        argv_bytes += len(value.encode()) + 1
    need(argv[0].startswith('/') and argv_bytes <= 8192, 'Absolute executable and bounded argv')
    env_bytes = 0
    for key, value in environment.items():
        need(type(key) is str and type(value) is str and key and '=' not in key
             and '\0' not in key + value, 'Plain environment strings only')
        size = len(key.encode()) + len(value.encode()) + 2
        need(size <= 8192, 'Bounded environment entry')
        env_bytes += size
    need(env_bytes <= 65536, 'Aggregate environment cap')
    for key in ('JDK_JAVA_OPTIONS', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS'):
        need(environment.get(key, '') == '', 'Inherited JVM options require separate repricing')
    # Do not serialize environment values or their hashes into evidence.
    return dict(argumentCount=len(argv), argumentBytes=argv_bytes,
                environmentCount=len(environment), environmentBytes=env_bytes)


def parse_status(raw):
    need(type(raw) is bytes and 0 < len(raw) <= STATUS_CAP, 'Bounded genuine proc status required')
    fields = {}
    for line in raw.splitlines():
        parts = line.split()
        if parts and parts[0] in (b'VmRSS:', b'VmSize:'):
            need(len(parts) == 3 and parts[1].isdigit() and parts[2] == b'kB', 'Typed Linux KiB field')
            name = parts[0][:-1].decode('ascii')
            need(name not in fields, 'Duplicate memory field')
            fields[name] = int(parts[1]) * 1024
    need(set(fields) == {'VmRSS', 'VmSize'} and 0 < fields['VmRSS'] <= fields['VmSize'],
         'Complete current resident/virtual sample required')
    need(fields['VmRSS'] <= ENTRY_BYTES and fields['VmSize'] <= ENTRY_BYTES,
         'Current parent RSS AND virtual size must fit 192MiB before D8')
    return fields


def final_sample():
    # This is called only by a future admitted runtime, never by Source authors.
    with Path('/proc/self/status').open('rb', buffering=0) as stream:
        raw = stream.read(STATUS_CAP + 1)
    tasks = []
    with os.scandir('/proc/self/task') as entries:
        for entry in entries:
            tasks.append(entry.name)
            need(len(tasks) <= 1, 'preexec limit restoration requires exactly one native task')
    require_single_task(tasks, os.getpid(), subprocess._active)
    need(sys.platform == 'linux' and sys.maxsize > 2**32, 'Pinned 64-bit Linux runtime only')
    return parse_status(raw)


def require_single_task(tasks, pid, active):
    need(type(tasks) is list and tasks == [str(pid)], 'Single native task identity')
    need(type(active) is list and not active, 'No retained Popen cleanup objects')


def runtime_identity(pin_file):
    def implementation(module):
        path = getattr(module, '__file__', None)
        return dict(file=pin_file(Path(path).resolve())) if path else dict(origin=module.__spec__.origin)
    return dict(pythonExecutable=pin_file(Path(sys.executable).resolve()),
                pythonVersion=list(sys.version_info[:3]),
                subprocessSource=pin_file(Path(subprocess.__file__).resolve()),
                resourceImplementation=implementation(resource),
                posixSubprocessImplementation=implementation(sys.modules['_posixsubprocess']),
                platform=sys.platform, bits=64 if sys.maxsize > 2**32 else 32)


def require_profile(value, cohort, predecessors, runtime):
    need(type(value) is dict and set(value) == {'mode','actual','cohort','predecessors',
         'runtimeIdentity','parentEntryBytes','parentCeilingBytes'}, 'Exact D8 overlap profile shape')
    need(value['mode'] == 'LINUX_PARENT_AS_GUARDED_D8' and value['actual'] is True
         and value['cohort'] == cohort and value['predecessors'] == predecessors,
         'Actual same-cohort exact D8 predecessor profile required')
    need(value['runtimeIdentity'] == runtime and runtime['platform'] == 'linux' and runtime['bits'] == 64,
         'Actual pinned Python/subprocess/resource implementation profile differs')
    need(value['parentEntryBytes'] == ENTRY_BYTES and value['parentCeilingBytes'] == PARENT_AS_BYTES,
         'Exact 192/256 parent contract')
    return value


def checked_limits(original, infinity):
    need(type(original) is tuple and len(original) == 2, 'Original AS tuple required')
    soft, hard = original
    need(all(type(x) is int for x in original), 'Typed original AS tuple')
    # This narrow option supports only an originally unlimited AS tuple.
    # Refuse a finite inherited policy, rather than raise it in the Java child
    # or guess that a finite RSS-sized address ceiling accommodates the JVM.
    need(soft == hard == infinity, 'Finite inherited AS policy requires separate Source review')
    return PARENT_AS_BYTES, hard


def guarded_launch(argv, cwd, environment, out, err, deadline, observed,
                   started_writer, observed_writer, lock_check,
                   sample=final_sample, limits=resource, process_type=subprocess.Popen,
                   clock=time.monotonic, kill_group=os.killpg):
    """Called after all qualification/transient release and log-file setup.

    Only this bounded single D8 child is permitted. The object reference is
    allocated BEFORE __init__, so a constructor failure after fork can still
    kill/wait the known PID. No bulk log read/hash/flush occurs until reap and
    parent-limit restoration. Root observations precede the caller's SHM work.
    """
    shape = launch_shape(argv, environment, cwd)
    need(type(observed) is list and not observed, 'Exactly one D8 child per stage')
    need(clock() < deadline, 'Whole-stage deadline before launch')
    preview = dict(status='ACTUAL_DIRECT_TOOL_STARTED', pid=2**63-1, session=2**63-1,
        parentPid=2**63-1, operatorPid=2**63-1, argv=argv, observedChildren=[],
        startedMonotonic=123456789012345.67,
        parentMemory=dict(current=dict(VmRSS=ENTRY_BYTES,VmSize=ENTRY_BYTES),parentASBytes=PARENT_AS_BYTES))
    need(len(json.dumps(preview, separators=(',', ':')).encode()) <= FRAME_CAP, 'Bounded Root launch record')
    original = limits.getrlimit(limits.RLIMIT_AS)
    capped = checked_limits(original, limits.RLIM_INFINITY)
    # Allocate callback/object/preview before the final sample and soft cap.
    child_restore = functools.partial(limits.setrlimit, limits.RLIMIT_AS, original)
    child = process_type.__new__(process_type)
    lock_check()
    current = sample()
    need(set(current) == {'VmRSS', 'VmSize'} and
         all(type(x) is int and 0 < x <= ENTRY_BYTES for x in current.values())
         and current['VmRSS'] <= current['VmSize'], 'Final bounded sample predicate')
    started = clock()
    armed = False
    reaped = True  # no child exists until the constructor is attempted
    code = None
    try:
        limits.setrlimit(limits.RLIMIT_AS, capped)
        armed = True
        need(limits.getrlimit(limits.RLIMIT_AS) == capped, 'Exact parent-only AS ceiling not installed')
        # setrlimit does not shrink an already larger mapping. Recheck after
        # installation, so this proof never relies on shrinking address space.
        current = sample()
        need(set(current) == {'VmRSS','VmSize'} and
             all(type(x) is int and 0 < x <= ENTRY_BYTES for x in current.values())
             and current['VmRSS'] <= current['VmSize'], 'Post-cap final parent predicate')
        try:
            # Child restores only its ORIGINAL tuple, including hard limit.
            # No preexec imports, files, locks, callbacks, environment changes,
            # or policy changes beyond this single setrlimit call.
            reaped = False
            process_type.__init__(child, argv, cwd=cwd, env=environment,
                stdout=out, stderr=err, start_new_session=True, close_fds=True,
                preexec_fn=child_restore)
            started_writer(child.pid, argv, started, current)
            code = child.wait(timeout=max(0, deadline-clock()))
        finally:
            if getattr(child, '_child_created', False):
                if child.poll() is None:
                    try:
                        kill_group(child.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                code = child.wait()
                reaped = True
                record = dict(sequence=1, pid=child.pid, parentPid=os.getpid(),
                    exitCode=code, seconds=clock()-started,
                    argvSha256=hashlib.sha256(json.dumps(argv,separators=(',',':')).encode()).hexdigest())
                observed.append(record)
                observed_writer(record)
            else:
                # Pinned subprocess marks _child_created immediately after a
                # successful fork_exec. A pre-fork failure has no child to reap.
                reaped = True
    finally:
        # Never restore the larger pre/post envelope while a known child is
        # unreaped. A failed wait/restore is FAIL/KEEP, not an implicit retry.
        if armed and reaped:
            limits.setrlimit(limits.RLIMIT_AS, original)
            need(limits.getrlimit(limits.RLIMIT_AS) == original, 'Original parent AS restoration failed')
    return dict(exitCode=code, pid=getattr(child, 'pid', None), finalSample=current,
                parentASBytes=PARENT_AS_BYTES, residualASCapacityBytes=PARENT_AS_BYTES-current['VmSize'],
                launchShape=shape, childASRestoredToOriginal=True, parentASRestoredAfterReap=True)
