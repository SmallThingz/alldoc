"""UNRUN injected controls: no real proc observation, rlimit, fork, JVM or SDK."""
import ast
import functools
import hashlib
import json
from pathlib import Path
import signal
from types import SimpleNamespace
import unittest


def production():
    root = Path(__file__).resolve().parent
    row = json.loads((root / 'TEST-SOURCE-PINS.json').read_bytes())['guard']
    raw = Path(row['path']).read_bytes()
    if len(raw) != row['bytes'] or hashlib.sha256(raw).hexdigest() != row['sha256']:
        raise ValueError('Exact guard Source changed')
    tree = ast.parse(raw)
    names = {'need', 'launch_shape', 'parse_status', 'checked_limits', 'guarded_launch',
             'require_single_task', 'require_profile'}
    nodes = [n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name in names]
    if {n.name for n in nodes} != names:
        raise ValueError('Exact production function set changed')
    assignments = [n for n in tree.body if isinstance(n, ast.Assign)]
    namespace = dict(functools=functools, hashlib=hashlib, json=json, signal=signal,
        os=SimpleNamespace(getpid=lambda:123, killpg=lambda *a:None),
        resource=SimpleNamespace(RLIMIT_AS=9), subprocess=SimpleNamespace(Popen=object),
        time=SimpleNamespace(monotonic=lambda:1), final_sample=lambda:None)
    exec(compile(ast.Module(body=assignments+nodes,type_ignores=[]), row['path'], 'exec'), namespace)
    return namespace


class Model:
    def __init__(self, *, timeout=False, constructor_failure=False, frame_failure=False,
                 restore_failure=False, failed_wait=False, before_fork=False,
                 preexec_failure=False, sample=None):
        self.events=[];self.observed=[];self.old=(-1,-1);self.current=self.old
        self.timeout=timeout;self.constructor_failure=constructor_failure
        self.frame_failure=frame_failure;self.restore_failure=restore_failure
        self.failed_wait=failed_wait
        self.before_fork=before_fork;self.preexec_failure=preexec_failure
        self.sample=sample or {'VmRSS':160*1048576,'VmSize':180*1048576}
        owner=self
        class Limits:
            RLIMIT_AS=9;RLIM_INFINITY=-1
            def getrlimit(self,key):return owner.current
            def setrlimit(self,key,value):
                owner.events.append(('limit',value))
                if value==owner.old and owner.restore_failure:raise OSError('restore')
                owner.current=value
        self.limits=Limits()
        class Process:
            _child_created=False
            def __init__(self,argv,**kwargs):
                if owner.before_fork:raise OSError('before fork')
                self.pid=456;self.returncode=None;self._child_created=True;self.waits=0
                owner.child=self
                owner.events.append(('fork',kwargs['preexec_fn']))
                if owner.preexec_failure:
                    self.returncode=255
                    raise OSError('already reaped preexec failure')
                if owner.constructor_failure:raise OSError('after-fork constructor')
            def poll(self):return self.returncode
            def wait(self,timeout=None):
                self.waits+=1;owner.events.append(('wait',timeout))
                if owner.failed_wait:raise OSError('reap unknown')
                if owner.timeout and self.waits==1:raise TimeoutError('synthetic timeout')
                if self.returncode is None:self.returncode=0
                return self.returncode
        self.process=Process
    def kill(self,pid,sig):
        self.events.append(('kill',pid,sig))
        if not self.failed_wait:self.child.returncode=-9
    def started(self,*args):
        self.events.append(('started',))
        if self.frame_failure:raise OSError('Root start')
    def journal(self,record):self.events.append(('journal',record['exitCode']))
    def run(self,ns,argv=None,environment=None):
        return ns['guarded_launch'](argv or ['/pinned/java','-XX:-UsePerfData'],
            '/owned/d8',environment or {},object(),object(),100,self.observed,
            self.started,self.journal,lambda:self.events.append(('lock',)),
            sample=lambda:dict(self.sample),limits=self.limits,process_type=self.process,
            clock=lambda:1,kill_group=self.kill)


class OverlapContract(unittest.TestCase):
    def setUp(self):self.ns=production()

    def test_valid_sample_at_exact_boundary(self):
        value=self.ns['parse_status'](b'VmSize:\t196608 kB\nVmRSS:\t196608 kB\n')
        self.assertEqual(value,{'VmSize':192*1048576,'VmRSS':192*1048576})

    def test_high_rss_or_virtual_size_refuses(self):
        for values in ({'VmRSS':193*1048576,'VmSize':193*1048576},
                       {'VmRSS':100*1048576,'VmSize':193*1048576}):
            model=Model(sample=values)
            with self.assertRaises(ValueError):model.run(self.ns)
            self.assertFalse(any(x[0]=='fork' for x in model.events));self.assertEqual(model.current,model.old)

    def test_duplicate_missing_or_overlarge_proc_record_refuses(self):
        for raw in (b'VmRSS: 1 kB\n',b'VmRSS: 1 kB\nVmRSS: 1 kB\nVmSize: 2 kB\n',b'x'*16385):
            with self.assertRaises(ValueError):self.ns['parse_status'](raw)

    def test_environment_and_argument_caps_refuse_before_fork(self):
        for argv,env in ((['/java','x'*4097],{}),(['/java'],{'X':'v'*8192}),(['/java'],{'JAVA_TOOL_OPTIONS':'-Xmx8g'})):
            model=Model()
            with self.assertRaises(ValueError):model.run(self.ns,argv,env)
            self.assertFalse(any(x[0]=='fork' for x in model.events))

    def test_original_hard_limit_is_preserved_and_small_limits_refuse(self):
        self.assertEqual(self.ns['checked_limits']((-1,-1),-1),(256*1048576,-1))
        with self.assertRaises(ValueError):self.ns['checked_limits']((128*1048576,128*1048576),-1)
        with self.assertRaises(ValueError):self.ns['checked_limits']((512*1048576,-1),-1)

    def test_child_callback_restores_exact_original_tuple(self):
        model=Model();model.run(self.ns)
        callback=next(e[1] for e in model.events if e[0]=='fork')
        self.assertIsInstance(callback,functools.partial)
        self.assertEqual(callback.args,(9,model.old))

    def test_normal_exit_journal_precedes_parent_limit_restore(self):
        model=Model();receipt=model.run(self.ns)
        self.assertEqual(receipt['exitCode'],0);self.assertEqual(len(model.observed),1)
        journal=next(i for i,e in enumerate(model.events) if e[0]=='journal')
        restore=max(i for i,e in enumerate(model.events) if e==('limit',model.old))
        self.assertLess(journal,restore);self.assertEqual(model.current,model.old)

    def test_root_start_failure_kills_and_reaps_before_restore(self):
        model=Model(frame_failure=True)
        with self.assertRaisesRegex(OSError,'Root start'):model.run(self.ns)
        self.assertTrue(any(e[0]=='kill' for e in model.events));self.assertEqual(len(model.observed),1)
        self.assertEqual(model.current,model.old)

    def test_timeout_kills_and_reaps_before_restore(self):
        model=Model(timeout=True)
        with self.assertRaises(TimeoutError):model.run(self.ns)
        self.assertTrue(any(e[0]=='kill' for e in model.events));self.assertEqual(len(model.observed),1)
        self.assertEqual(model.current,model.old)

    def test_constructor_failure_after_fork_keeps_pid_for_reap(self):
        model=Model(constructor_failure=True)
        with self.assertRaisesRegex(OSError,'after-fork'):model.run(self.ns)
        self.assertTrue(any(e[0]=='kill' for e in model.events));self.assertEqual(model.observed[0]['pid'],456)
        self.assertEqual(model.current,model.old)

    def test_restore_failure_does_not_erase_known_child_exit(self):
        model=Model(restore_failure=True)
        with self.assertRaisesRegex(OSError,'restore'):model.run(self.ns)
        self.assertEqual(len(model.observed),1);self.assertEqual(model.observed[0]['exitCode'],0)

    def test_nonempty_observations_refuse_second_child(self):
        model=Model();model.observed.append({'exitCode':0})
        with self.assertRaises(ValueError):model.run(self.ns)
        self.assertFalse(any(e[0]=='fork' for e in model.events))

    def test_multiple_native_tasks_or_old_popen_cleanup_refuses(self):
        for tasks,active in ((['123','124'],[]),(['123'],[object()])):
            with self.assertRaises(ValueError):self.ns['require_single_task'](tasks,123,active)

    def test_uncertain_reap_never_restores_larger_parent_limit(self):
        model=Model(failed_wait=True)
        with self.assertRaisesRegex(OSError,'reap unknown'):model.run(self.ns)
        self.assertEqual(model.current,(256*1048576,-1));self.assertEqual(model.observed,[])

    def test_profile_binds_actual_runtime_cohort_and_predecessors(self):
        runtime={'platform':'linux','bits':64,'exact':'pinned'}
        profile=dict(mode='LINUX_PARENT_AS_GUARDED_D8',actual=True,cohort='c',predecessors={'PROGRAM_APP':'p'},
                     runtimeIdentity=runtime,parentEntryBytes=192*1048576,parentCeilingBytes=256*1048576)
        self.assertEqual(self.ns['require_profile'](profile,'c',{'PROGRAM_APP':'p'},runtime),profile)
        for key,value in (('actual',None),('cohort','foreign'),('predecessors',{}),('runtimeIdentity',{})):
            changed=dict(profile);changed[key]=value
            with self.assertRaises(ValueError):self.ns['require_profile'](changed,'c',{'PROGRAM_APP':'p'},runtime)

    def test_prefork_failure_restores_without_inventing_child(self):
        model=Model(before_fork=True)
        with self.assertRaisesRegex(OSError,'before fork'):model.run(self.ns)
        self.assertEqual(model.observed,[]);self.assertEqual(model.current,model.old)

    def test_popen_reaped_preexec_failure_retains_actual_exit(self):
        model=Model(preexec_failure=True)
        with self.assertRaisesRegex(OSError,'preexec failure'):model.run(self.ns)
        self.assertEqual(model.observed[0]['exitCode'],255)
        self.assertFalse(any(e[0]=='kill' for e in model.events));self.assertEqual(model.current,model.old)

    def test_postcap_sample_refusal_restores_before_any_fork(self):
        model=Model();calls=[]
        first=dict(model.sample)
        def changing_sample():
            calls.append(True)
            return first if len(calls)==1 else {'VmRSS':190*1048576,'VmSize':193*1048576}
        with self.assertRaisesRegex(ValueError,'Post-cap'):
            self.ns['guarded_launch'](['/java'],'/owned/d8',{},object(),object(),100,model.observed,
                model.started,model.journal,lambda:None,sample=changing_sample,
                limits=model.limits,process_type=model.process,clock=lambda:1,kill_group=model.kill)
        self.assertEqual(model.current,model.old);self.assertFalse(any(e[0]=='fork' for e in model.events))


if __name__=='__main__':unittest.main(verbosity=2)
