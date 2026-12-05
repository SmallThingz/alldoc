"""UNRUN Source03 controls: selected production Source and synthetic metadata/IO only."""
import ast
import copy
import hashlib
import json
import stat
from pathlib import Path, PurePosixPath
from types import SimpleNamespace
import unittest


def encoded(value):return json.dumps(value,sort_keys=True,separators=(',',':')).encode()
def pin(path,value):
    raw=encoded(value);return dict(path=str(path),bytes=len(raw),sha256=hashlib.sha256(raw).hexdigest())


def sources():
    root=Path(__file__).resolve().parent;pins=json.loads((root/'TEST-SOURCE-PINS.json').read_bytes())['code'];trees={}
    for key in ('driver','recipes'):
        row=pins[key];raw=Path(row['path']).read_bytes()
        if len(raw)!=row['bytes'] or hashlib.sha256(raw).hexdigest()!=row['sha256']:raise ValueError('Source mismatch')
        trees[key]=ast.parse(raw)
    return trees


def fragments(trees,os_value=None,path_value=PurePosixPath):
    ns=dict(json=json,hashlib=hashlib,stat=stat,Path=path_value,
            os=os_value or SimpleNamespace(environ={},getpid=lambda:71,getppid=lambda:70))
    names={'recipes':{'need','pointer','collection','require_test_source_flags'},
           'driver':{'operator_collection_expected','owned_slot_allowed','owned_frame','reserve',
                     'publish_root_summaries','publish_root_release'}}
    for key in ('recipes','driver'):
        tree=trees[key]
        for n in tree.body:
            if isinstance(n,ast.Assign) and len(n.targets)==1 and isinstance(n.targets[0],ast.Name) and n.targets[0].id=='SLOTS':ns['SLOTS']=ast.literal_eval(n.value)
        nodes=[n for n in tree.body if isinstance(n,ast.FunctionDef) and n.name in names[key]]
        if {n.name for n in nodes} != names[key]:raise ValueError('Production function set differs')
        exec(compile(ast.Module(body=nodes,type_ignores=[]),key,'exec'),ns)
        ns['r']=SimpleNamespace(need=ns['need'],KIND='INDEPENDENT_STAGED_SDK_QA_DEBUG')
    return ns


class Source03Contract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):cls.trees=sources()

    def test_actual_two_source_bookends(self):
        fn=fragments(self.trees)['require_test_source_flags']
        fn(dict(allCurrentSealPinsAfterMatch=True,all66SourcePinsAfterMatch=True))
        for value in [dict(allCurrentSourceSealRowsMatch=True),dict(allCurrentSealPinsAfterMatch=True),
                      dict(allCurrentSealPinsAfterMatch=False,all66SourcePinsAfterMatch=True),
                      dict(allCurrentSealPinsAfterMatch=True,all66SourcePinsAfterMatch=False)]:
            with self.assertRaises(ValueError):fn(value)

    def test_retirement_operator_maps_actual_resolved_witness(self):
        ns=fragments(self.trees);b=pin('/B',dict(stage='RETIRE_INPUTS'));c=pin('/C',dict(argv=['--consumer-closure','/W']))
        w=pin('/W',dict(bindings=b,command=c,operatorPid=70));expected=ns['operator_collection_expected'](70,'RETIRE_INPUTS',b,c,w)
        row=dict(expected);mapping={k:'/'+k for k in expected};memory={}
        def keep(value):
            p=pin('/O',value);memory[p['sha256']]=encoded(value);return p
        def read(p):
            raw=memory[p['sha256']]
            if len(raw)!=p['bytes'] or hashlib.sha256(raw).hexdigest()!=p['sha256']:raise ValueError('fake bytepin')
            return json.loads(raw)
        ns['read']=read;op=keep(row);ns['collection'](op,mapping,expected)
        self.assertEqual(expected['consumerClosure'],w)
        with self.assertRaises(ValueError):ns['collection'](op,{k:v for k,v in mapping.items() if k!='consumerClosure'},expected)
        foreign=pin('/W',dict(bindings=b,command=c,operatorPid=71));other=keep(dict(row,consumerClosure=foreign))
        with self.assertRaises(ValueError):ns['collection'](other,mapping,expected)
        with self.assertRaises(ValueError):ns['operator_collection_expected'](70,'RETIRE_INPUTS',b,c,None)
        self.assertNotIn('consumerClosure',ns['operator_collection_expected'](70,'APP',b,c,None))

    def test_refused_directory_cannot_authorize_a_slot(self):
        opened=[];ns=fragments(self.trees,os_value=SimpleNamespace(open=lambda *a,**kw:opened.append(a)))
        class Refused(PurePosixPath):
            def mkdir(self,**kw):raise FileExistsError('existing namespace')
        critical=Refused('/existing/critical');owner=dict(path=critical,directory=None,slots={})
        with self.assertRaises(FileExistsError):ns['reserve'](critical,owner)
        self.assertFalse(ns['owned_slot_allowed'](owner,'RELEASE.frame'))
        with self.assertRaises(ValueError):ns['owned_frame'](owner,critical/'RELEASE.frame',dict(released=True),16384)
        self.assertEqual(opened,[])

    def test_foreign_directory_generation_refuses_before_open(self):
        opened=[]
        class Directory:
            def lstat(self):return SimpleNamespace(st_dev=9,st_ino=9,st_mode=stat.S_IFDIR)
            def is_symlink(self):return False
        directory=Directory();path=SimpleNamespace(parent=directory,name='RELEASE.frame')
        ns=fragments(self.trees,os_value=SimpleNamespace(open=lambda *a,**kw:opened.append(a)),path_value=lambda x:x)
        owner=dict(path=directory,directory=(1,2),slots={'RELEASE.frame':(1,3)})
        with self.assertRaises(ValueError):ns['owned_frame'](owner,path,dict(released=True),16384)
        self.assertEqual(opened,[])

    def setup_failure(self,fault):
        events=[];writes=[];ns=fragments(self.trees)
        class FakePath(PurePosixPath):
            def mkdir(self,**kw):
                events.append('mkdir:'+self.name)
                if fault=='tmp':raise OSError('injected tmp setup')
        phase=FakePath('/owned/phase');critical=PurePosixPath('/owned/critical')
        owner=dict(path=critical,directory=None,slots={})
        def reserve(path,state):
            events.append('reserve')
            if fault=='reserve':raise FileExistsError('unowned critical directory')
            state['directory']=(1,2);state['slots']={n+'.frame':(1,i+3) for i,n in enumerate(ns['SLOTS'])}
        def emit(path,value):
            events.append('emit:'+path.name)
            if (fault=='budget' and path.name=='ROOT-RECORD-BUDGET.json') or (fault=='entry' and path.name=='ENTRY-INPUTS.json'):
                raise OSError('injected post-reserve metadata')
            return pin(path,value)
        def writer(path,value,size):writes.append((path.name,copy.deepcopy(value)));return pin(path,value)
        class NoToolCommands:
            def __init__(self,*args):self.rows=[];self.observed=[]
        def forbidden(*args):raise AssertionError('SDK body was reached after setup failure')
        r=SimpleNamespace(need=ns['need'],verify=lambda x:x,emit=emit,KIND='INDEPENDENT_STAGED_SDK_QA_DEBUG')
        ns.update(r=r,phase=phase,critical=critical,ownership=owner,commands=SimpleNamespace(rows=[],observed=[]),
                  errors=[],code=1,context_pin=None,root_codes=[],write_owned=writer,reserve=reserve,Path=FakePath,
                  b=dict(stage='PROGRAM_PLAN_APP',cohort=pin('/cohort',{}),environment={},lock=dict(identity={}),sourceFiles={},predecessors={}),
                  bp=pin('/B',{}),command_pin=pin('/C',{}),council_pin=pin('/council',{}),operator_pin=pin('/O',{}),
                  mapping_pin=pin('/mapping',{}),admission_pin=pin('/admission',{}),consumer_pin=None,command=dict(argv=[]),
                  entry_started=0,bill=dict(seconds=900),fd=7,lock_guard=lambda *args:None,protected=[],before=[],
                  preflight_root_records=lambda *args:{},Commands=NoToolCommands,args=SimpleNamespace(stage='PROGRAM_PLAN_APP'),
                  os=SimpleNamespace(environ={},getpid=lambda:71,getppid=lambda:70),program_plan_stage=forbidden,
                  c={},expected_predecessors=set())
        main=next(n for n in self.trees['driver'].body if isinstance(n,ast.FunctionDef) and n.name=='main')
        candidates=[n for n in ast.walk(main) if isinstance(n,ast.Try) and n.body and
                    isinstance(n.body[0],ast.Expr) and isinstance(n.body[0].value,ast.Call) and
                    isinstance(n.body[0].value.func,ast.Name) and n.body[0].value.func.id=='reserve']
        self.assertEqual(len(candidates),1)
        exec(compile(ast.Module(body=[candidates[0]],type_ignores=[]),'exact_main_setup_boundary','exec'),ns)
        if ns['owned_slot_allowed'](owner,'RELEASE.frame'):
            ns['publish_root_release'](critical,dict(released=True,fdClosed=True,result=ns['result_pin'],
                      terminal=ns['terminal_pin'],errors=ns['root_codes']),writer)
        return ns,events,writes

    def test_postreserve_budget_tmp_entry_failures_attempt_independent_close(self):
        for fault in ('budget','tmp','entry'):
            with self.subTest(fault=fault):
                ns,events,writes=self.setup_failure(fault)
                self.assertEqual([n for n,v in writes],['TERMINAL.frame','RESULT.frame','RELEASE.frame'])
                self.assertEqual(ns['code'],1)
                self.assertTrue(all(v.get('exitCode',1)==1 for n,v in writes))
                self.assertEqual(ns['commands'].observed,[])

    def test_reservation_refusal_does_not_publish_in_foreign_namespace(self):
        ns,events,writes=self.setup_failure('reserve');self.assertEqual(writes,[])
        self.assertIsNone(ns['terminal_pin']);self.assertIsNone(ns['result_pin']);self.assertEqual(ns['code'],1)


if __name__ == '__main__':unittest.main(verbosity=2)
