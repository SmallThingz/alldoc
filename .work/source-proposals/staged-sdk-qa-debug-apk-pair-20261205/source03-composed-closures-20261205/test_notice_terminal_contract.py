"""UNRUN notice metadata controls. No full module import, APK, Source payload or tools."""
import ast
import copy
import hashlib
import json
from pathlib import Path
from types import SimpleNamespace
import unittest


def load_predicate():
    root=Path(__file__).resolve().parent
    pins=json.loads((root/'TEST-SOURCE-PINS.json').read_bytes())['code']
    scope={}
    for key,names in [('recipes',{'need','identity','pointer'}),('driver',{'require_notice_adoption'})]:
        row=pins[key];raw=Path(row['path']).read_bytes()
        if len(raw)!=row['bytes'] or hashlib.sha256(raw).hexdigest()!=row['sha256']:
            raise ValueError('Production Source pin mismatch')
        nodes=[n for n in ast.parse(raw).body if isinstance(n,ast.FunctionDef) and n.name in names]
        if {n.name for n in nodes} != names:raise ValueError('Selected production functions changed')
        exec(compile(ast.Module(body=nodes,type_ignores=[]),row['path'],'exec'),scope)
        scope['r']=SimpleNamespace(**{n:scope[n] for n in ('need','identity','pointer')})
    return scope['require_notice_adoption']


def pin(path,value):
    raw=json.dumps(value,sort_keys=True,separators=(',',':')).encode()
    return dict(path=path,bytes=len(raw),sha256=hashlib.sha256(raw).hexdigest())


def fixture():
    source=dict(path='/canonical/native-ui-notices.txt',bytes=159703,sha256='7'*64)
    receipt=dict(pid=71,status='ADOPTED',changedFiles=[dict(postimage=source)])
    adoption=pin('/actual/ADOPTION-RECEIPT.json',receipt)
    release=dict(released=True,fdClosed=True,result=adoption,pid=71)
    release_pin=pin('/actual/LOCK-RELEASED.json',release)
    terminal=dict(status='CLOSED0',exitCode=0,result=adoption,release=release_pin,pid=71,
                  errors=[],lockReleased=True,lockFdClosed=True)
    delta=dict(source=source,adoption=adoption,terminal=pin('/actual/TERMINAL.json',terminal),
               release=release_pin,postPinPointer='/changedFiles/0/postimage',
               terminalExitCodePointer='/exitCode',terminalResultPointer='/result',
               terminalReleasePointer='/release',releasedPointer='/released',releasedResultPointer='/result')
    return delta,receipt,terminal,release


class NoticeTerminalContract(unittest.TestCase):
    @classmethod
    def setUpClass(cls):cls.check=staticmethod(load_predicate())

    def test_receipt_without_exit_joins_real_terminal(self):
        args=fixture();self.assertNotIn('exitCode',args[1]);self.check(*args)

    def test_receipt_zero_cannot_override_failed_terminal(self):
        d,a,t,r=fixture();a['exitCode']=0;t['exitCode']=1
        with self.assertRaises(ValueError):self.check(d,a,t,r)

    def test_terminal_boolean_false_is_not_exit_zero(self):
        d,a,t,r=fixture();t['exitCode']=False
        with self.assertRaises(ValueError):self.check(d,a,t,r)

    def test_foreign_terminal_receipt_even_with_refreshed_outer_pin(self):
        d,a,t,r=fixture();t['result']=pin(d['adoption']['path'],dict(a,pid=72));d['terminal']=pin(d['terminal']['path'],t)
        with self.assertRaises(ValueError):self.check(d,a,t,r)

    def test_terminal_release_substitution(self):
        d,a,t,r=fixture();t['release']=pin(d['release']['path'],dict(r,pid=72))
        with self.assertRaises(ValueError):self.check(d,a,t,r)

    def test_release_false(self):
        d,a,t,r=fixture();r['released']=False
        with self.assertRaises(ValueError):self.check(d,a,t,r)

    def test_foreign_release_receipt(self):
        d,a,t,r=fixture();r['result']=pin(d['adoption']['path'],dict(a,status='FOREIGN'))
        with self.assertRaises(ValueError):self.check(d,a,t,r)

    def test_notice_postimage_changed(self):
        d,a,t,r=fixture();a['changedFiles'][0]['postimage']=dict(d['source'],sha256='f'*64)
        with self.assertRaises(ValueError):self.check(d,a,t,r)

    def test_actor_pid_mismatch(self):
        d,a,t,r=fixture();r['pid']=72
        with self.assertRaises(ValueError):self.check(d,a,t,r)

    def test_unclosed_fd_or_terminal_errors(self):
        for key,value in [('lockFdClosed',False),('errors',['failure']),('status','RUNNING')]:
            d,a,t,r=fixture();t[key]=value
            with self.assertRaises(ValueError):self.check(d,a,t,r)
        d,a,t,r=fixture();r['fdClosed']=False
        with self.assertRaises(ValueError):self.check(d,a,t,r)


if __name__ == '__main__':unittest.main(verbosity=2)
