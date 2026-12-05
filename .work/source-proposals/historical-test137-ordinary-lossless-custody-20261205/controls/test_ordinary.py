"""Seven isolated synthetic controls; Source council required before any invocation."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import sys
import types
import unittest
from unittest import mock

S=Path(__file__).absolute().parents[1]


def main():
    parser=argparse.ArgumentParser()
    for key in ['source-sha256','council','council-sha256']:parser.add_argument('--'+key,required=True)
    args=parser.parse_args();raw=(S/'PINS.json').read_bytes()
    if not sys.dont_write_bytecode or hashlib.sha256(raw).hexdigest()!=args.source_sha256:raise ValueError('Exact Source and Python -B')
    source=dict(path=str(S/'PINS.json'),bytes=len(raw),sha256=args.source_sha256);seal=json.loads(raw)
    def authenticated(row):
        b=Path(row['path']).read_bytes()
        if len(b)!=row['bytes'] or hashlib.sha256(b).hexdigest()!=row['sha256']:raise ValueError('Changed control Source')
        return b
    for row in seal['files']:authenticated(row)
    cdata=Path(args.council).read_bytes();c=json.loads(cdata)
    if hashlib.sha256(cdata).hexdigest()!=args.council_sha256 or c['decision'] not in ['ACCEPT','ACCEPT_SOURCE_ONLY'] or c['findings'] or c['scope']!='historical-test137-ordinary-lossless-custody' or c['sourceManifest']!=source:raise ValueError('Exact Source council')
    row=next(x for x in seal['files'] if x['path']==str(S/'ordinary.py'))
    ordinary=types.ModuleType('ordinary_test137');ordinary.__file__=row['path']
    exec(compile(authenticated(row),row['path'],'exec'),ordinary.__dict__)
    cfg=json.loads((S/'INPUTS.json').read_bytes());r=ordinary.definitions(cfg['codec'])
    scratch=S/'controls-actual-01';scratch.mkdir(mode=0o700)

    class OrdinaryControls(unittest.TestCase):
        def fixture(self):
            area=scratch/self._testMethodName;area.mkdir(mode=0o700)
            root=area/'raw';root.mkdir(mode=0o700);path=root/'Opaque.class'
            raw=b'private synthetic bytes, no production classes\n'*13
            path.write_bytes(raw);os.chmod(path,0o600);st=path.lstat()
            row=dict(role='SYNTHETIC',name='Opaque.class',archiveName='SYNTHETIC/Opaque.class',path=str(path),bytes=len(raw),sha256=hashlib.sha256(raw).hexdigest(),generation=r.gen(st),atimeNs=st.st_atime_ns)
            manifest=dict(files=[row],directories=[dict(path=str(root),generation=r.gen(root.lstat()),atimeNs=root.lstat().st_atime_ns)],member_maps=[dict(classesRoot=str(root))])
            return area,manifest,raw

        def test_count_discards_then_exact_same_written_stream(self):
            area,m,raw=self.fixture();before=set(area.iterdir())
            measured=ordinary.encode(r,m,ordinary.DigestSink())
            self.assertEqual(set(area.iterdir()),before)
            output=io.BytesIO();written=ordinary.encode(r,m,ordinary.DigestSink(output,measured))
            self.assertEqual(written,measured);self.assertEqual(len(output.getvalue()),measured['bytes'])
            path=area/'verified.gz';path.write_bytes(output.getvalue())
            self.assertTrue(r.verify_archive(r.pin(path),m,r.compare_raw)['completeEOF'])
            self.assertEqual(Path(m['files'][0]['path']).read_bytes(),raw)

        def test_wrong_measured_size_refuses_and_preserves_raw_partial(self):
            area,m,raw=self.fixture();expected=ordinary.encode(r,m,ordinary.DigestSink());expected['bytes']-=1
            path=area/'partial.gz'
            with path.open('xb') as out:
                with self.assertRaises(ValueError):ordinary.encode(r,m,ordinary.DigestSink(out,expected))
            self.assertTrue(path.exists());self.assertEqual(Path(m['files'][0]['path']).read_bytes(),raw)

        def test_wrong_measured_digest_never_qualifies_complete_output(self):
            area,m,raw=self.fixture();expected=ordinary.encode(r,m,ordinary.DigestSink());expected['sha256']='0'*64
            out=io.BytesIO()
            with self.assertRaises(ValueError):ordinary.encode(r,m,ordinary.DigestSink(out,expected))
            self.assertTrue(out.getvalue());self.assertEqual(Path(m['files'][0]['path']).read_bytes(),raw)

        def test_raw_generation_change_after_count_refuses_write(self):
            area,m,raw=self.fixture();expected=ordinary.encode(r,m,ordinary.DigestSink())
            Path(m['files'][0]['path']).write_bytes(b'changed synthetic bytes')
            with self.assertRaises(ValueError):ordinary.encode(r,m,ordinary.DigestSink(io.BytesIO(),expected))
            self.assertEqual(Path(m['files'][0]['path']).read_bytes(),b'changed synthetic bytes')

        def test_exact_measured_fs_rounding_and_real_floor(self):
            v=types.SimpleNamespace(f_frsize=4096,f_bavail=3)
            with mock.patch.object(ordinary.os,'statvfs',return_value=v):
                self.assertEqual(ordinary.room(scratch,1,8192),4096)
                with self.assertRaises(OSError):ordinary.room(scratch,4097,8192)

        def test_count_source_preserves_current_pair_and_only_test137_scope(self):
            self.assertEqual(cfg['selected']['count'],669)
            self.assertEqual(cfg['selected']['result']['sha256'],'7a5557881f4a71cf1d51f980e0fd3e08175fc3cdfb597bd579c58ac071da4c6c')
            self.assertEqual(ordinary.TARGET,Path(cfg['selected']['classesRoot']))
            self.assertEqual(len(cfg['allHistoricalMaps']),3)
            self.assertEqual(cfg['programme']['role'],'CURRENT_KEEP_FUTURE_TEST_D8_CONSUMER_NOT_CLOSED')
            for pin in cfg['currentClassResults']:
                value=r.read(pin)
                self.assertNotEqual(Path(value['output']['classesRoot']),ordinary.TARGET)

        def test_closed_body_does_not_replace_collected_original_exit(self):
            area,m,raw=self.fixture()
            result=r.emit(area/'result.json',dict(status='CLOSED0',mode='CUSTODY',pid=711,errors=[]))
            terminal=r.emit(area/'terminal.json',dict(mode='CUSTODY',pid=711,exitCode=0,result=result))
            release=r.emit(area/'release.json',dict(mode='CUSTODY',pid=711,released=True,fdClosed=True,errors=[],result=result,terminal=terminal))
            observed=dict(pid=711,exitCode=1,mode='CUSTODY',result=result,terminal=terminal,release=release)
            collection=r.emit(area/'outside-failed.json',observed)
            life=dict(result=result,terminal=terminal,release=release,collection=collection,mapping={k:'/'+k for k in observed})
            with self.assertRaises(ValueError):ordinary.closed(r,r.emit(area/'failed-life.json',life),'CUSTODY')
            observed['exitCode']=0;life['collection']=r.emit(area/'outside-ok.json',observed)
            self.assertEqual(ordinary.closed(r,r.emit(area/'closed-life.json',life),'CUSTODY')['pid'],711)

    result=unittest.TextTestRunner(verbosity=2).run(unittest.defaultTestLoader.loadTestsFromTestCase(OrdinaryControls))
    for row in seal['files']:authenticated(row)
    authenticated(cfg['codec'])
    return 0 if result.wasSuccessful() else 1


if __name__=='__main__':raise SystemExit(main())
