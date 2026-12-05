"""One future isolated DATA invocation, after exact Source council. Never production payloads."""
import argparse
import hashlib
import importlib.util
import io
import json
import os
import sys
import types
from pathlib import Path
import tarfile
import unittest
from unittest import mock

S = Path(__file__).absolute().parents[1]


def authenticate(row):
    raw = Path(row['path']).read_bytes()
    if len(raw) != row['bytes'] or hashlib.sha256(raw).hexdigest() != row['sha256']:
        raise ValueError('Exact control Source differs')
    return raw


def main():
    p=argparse.ArgumentParser();p.add_argument('--source-sha256',required=True)
    p.add_argument('--council',required=True);p.add_argument('--council-sha256',required=True)
    args=p.parse_args();raw=(S/'PINS.json').read_bytes()
    if not sys.dont_write_bytecode:raise ValueError('Use literal Python -B')
    if hashlib.sha256(raw).hexdigest()!=args.source_sha256:raise ValueError('Source SHA')
    source=dict(path=str(S/'PINS.json'),bytes=len(raw),sha256=args.source_sha256)
    seal=json.loads(raw)
    for row in seal['files']:authenticate(row)
    raw=Path(args.council).read_bytes();council=json.loads(raw)
    if hashlib.sha256(raw).hexdigest()!=args.council_sha256 or council['decision'] not in ('ACCEPT','ACCEPT_SOURCE_ONLY') or council['findings'] or council['sourceManifest']!=source or council['scope']!='historical-standalone-class-lossless-custody':
        raise ValueError('Source council required before controls')
    modules={}
    for name,file in [('storage','class_custody.py'),('driver','operate.py')]:
        row=next(x for x in seal['files'] if x['path']==str(S/file))
        module=types.ModuleType(name);module.__file__=row['path']
        exec(compile(authenticate(row),row['path'],'exec'),module.__dict__);modules[name]=module
    r=modules['storage'];driver=modules['driver']
    scratch=S/'controls-actual-01';scratch.mkdir(mode=0o700)

    class CodecControls(unittest.TestCase):
        def fixture(self,long_name=False):
            area=scratch/self._testMethodName;area.mkdir(mode=0o700)
            root=area/'raw';root.mkdir(mode=0o700)
            name=('nested/'+'member_'*22+'.class') if long_name else 'Sample.class'
            path=root/name;path.parent.mkdir(parents=True,exist_ok=True)
            raw=b'synthetic opaque bytes, never a compiler input\n'*29
            path.write_bytes(raw);st=path.lstat()
            row=dict(role='SYNTHETIC',name=name,archiveName='SYNTHETIC/'+name,path=str(path),
                     bytes=len(raw),sha256=hashlib.sha256(raw).hexdigest(),generation=r.gen(st),
                     atimeNs=st.st_atime_ns,allocatedBytes=st.st_blocks*512)
            dirs=[dict(path=str(x),generation=r.gen(x.lstat()),atimeNs=x.lstat().st_atime_ns)
                  for x in [root]+list(root.rglob('*')) if x.is_dir()]
            manifest=dict(member_maps=[dict(classesRoot=str(root))],files=[row],directories=dirs)
            return area,manifest,raw

        def test_stream_roundtrip_full_eof_rawcmp(self):
            area,m,raw=self.fixture();p=r.build_archive(area/'good.gz',m,r.gzip_bound(r.tar_bound(m)))
            proof=r.verify_archive(p,m,r.compare_raw)
            self.assertTrue(proof['completeEOF']);self.assertEqual(proof['members'],1)
            self.assertEqual(Path(m['files'][0]['path']).read_bytes(),raw)

        def test_pax_long_name_and_exact_tar_padding_bound(self):
            area,m,raw=self.fixture(True)
            self.assertGreater(len(r.header(m['files'][0]['archiveName'],len(raw)).tobuf(format=tarfile.PAX_FORMAT)),512)
            p=r.build_archive(area/'long.gz',m,r.gzip_bound(r.tar_bound(m)))
            self.assertEqual(r.verify_archive(p,m)['decodedBytes'],r.tar_bound(m))

        def test_cap_overflow_preserves_raw_and_partial(self):
            area,m,raw=self.fixture()
            with self.assertRaises(ValueError):r.build_archive(area/'partial.gz',m,1)
            self.assertTrue((area/'partial.gz').exists())
            self.assertEqual(Path(m['files'][0]['path']).read_bytes(),raw)

        def test_declared_member_sha_mismatch_rejected(self):
            area,m,raw=self.fixture();m['files'][0]['sha256']='0'*64
            p=r.build_archive(area/'bad-hash.gz',m,r.gzip_bound(r.tar_bound(m)))
            with self.assertRaises(ValueError):r.verify_archive(p,m)
            self.assertEqual(Path(m['files'][0]['path']).read_bytes(),raw)

        def test_truncated_gzip_is_not_eof_proof(self):
            area,m,raw=self.fixture();p=r.build_archive(area/'full.gz',m,r.gzip_bound(r.tar_bound(m)))
            cut=area/'cut.gz';cut.write_bytes(Path(p['path']).read_bytes()[:-7])
            with self.assertRaises((EOFError,OSError,ValueError)):r.verify_archive(r.pin(cut),m)

        def test_extra_member_rejected(self):
            area,m,raw=self.fixture();path=area/'extra.gz'
            import gzip
            with path.open('xb') as f:
                with gzip.GzipFile(filename='',mode='wb',fileobj=f,mtime=0) as g:
                    with tarfile.open(fileobj=g,mode='w|',format=tarfile.PAX_FORMAT) as t:
                        data=r.encoded(m);t.addfile(r.header('MANIFEST.json',len(data)),io.BytesIO(data))
                        t.addfile(r.header(m['files'][0]['archiveName'],len(raw)),io.BytesIO(raw))
                        t.addfile(r.header('UNEXPECTED',1),io.BytesIO(b'x'))
            with self.assertRaises(ValueError):r.verify_archive(r.pin(path),m)

        def test_buffered_nonzero_tar_tail_with_valid_gzip_and_exact_length_rejected(self):
            area,m,raw=self.fixture();good=r.build_archive(area/'valid.gz',m,r.gzip_bound(r.tar_bound(m)))
            import gzip
            decoded=bytearray(gzip.decompress(Path(good['path']).read_bytes()))
            sizes=[('MANIFEST.json',len(r.encoded(m)))]+[(x['archiveName'],x['bytes']) for x in m['files']]
            end=sum(len(r.header(name,size).tobuf(format=tarfile.PAX_FORMAT))+((size+511)//512)*512 for name,size in sizes)
            bad_offset=end+512+7
            self.assertLess(bad_offset,10240)
            self.assertEqual(len(decoded),r.tar_bound(m));self.assertEqual(decoded[bad_offset],0)
            decoded[bad_offset]=0x7f
            path=area/'buffered-tail.gz';path.write_bytes(gzip.compress(bytes(decoded),compresslevel=6,mtime=0))
            self.assertEqual(len(gzip.decompress(path.read_bytes())),r.tar_bound(m))
            with self.assertRaises(ValueError):r.verify_archive(r.pin(path),m)

        def test_archive_nonregular_member_rejected(self):
            area,m,raw=self.fixture();path=area/'link.gz'
            import gzip
            with path.open('xb') as f:
                with gzip.GzipFile(filename='',mode='wb',fileobj=f,mtime=0) as g:
                    with tarfile.open(fileobj=g,mode='w|',format=tarfile.PAX_FORMAT) as t:
                        data=r.encoded(m);t.addfile(r.header('MANIFEST.json',len(data)),io.BytesIO(data))
                        member=r.header(m['files'][0]['archiveName'],0);member.type=tarfile.SYMTYPE;member.linkname='unused'
                        t.addfile(member)
            with self.assertRaises(ValueError):r.verify_archive(r.pin(path),m)

        def test_partial_raw_cannot_be_claimed_absent(self):
            area,m,raw=self.fixture();self.assertTrue(r.tree_state(m,False))
            with self.assertRaises(ValueError):r.tree_state(m,True)
            self.assertEqual(Path(m['files'][0]['path']).read_bytes(),raw)

        def test_optional_absent_state_rejects_unknown_extra_membership(self):
            area,m,raw=self.fixture();leaf=Path(m['files'][0]['path'])
            leaf.rename(area/'saved-original.class')
            self.assertTrue(r.validate_history_raw_state(m,require_retired=False))
            (leaf.parent/'UNKNOWN.class').write_bytes(b'unknown synthetic bytes')
            with self.assertRaises(ValueError):r.validate_history_raw_state(m,require_retired=False)

        def restored_fixture(self):
            area,m,raw=self.fixture(True)
            for row in m['files']+list(reversed(m['directories'])):
                path=Path(row['path']);os.utime(path,ns=(1600000000000000000,1600000001000000000))
                row['generation']=r.gen(path.lstat());row['atimeNs']=path.lstat().st_atime_ns
            return area,m,raw

        def test_restored_state_rejects_changed_file_bytes(self):
            area,m,raw=self.restored_fixture();Path(m['files'][0]['path']).write_bytes(b'wrong')
            with self.assertRaises(ValueError):r.validate_restored_state(m)

        def test_restored_state_rejects_changed_file_mode(self):
            area,m,raw=self.restored_fixture();os.chmod(m['files'][0]['path'],0o400)
            with self.assertRaises(ValueError):r.validate_restored_state(m)

        def test_restored_state_rejects_changed_directory_mode(self):
            area,m,raw=self.restored_fixture();os.chmod(m['directories'][0]['path'],0o755)
            with self.assertRaises(ValueError):r.validate_restored_state(m)

        def test_restored_state_rejects_changed_directory_mtime(self):
            area,m,raw=self.restored_fixture();row=m['directories'][0]
            os.utime(row['path'],ns=(row['atimeNs'],row['generation'][3]+1))
            with self.assertRaises(ValueError):r.validate_restored_state(m)

        def test_whole_restored_state_accepts_new_inode_not_old_identity(self):
            area,m,raw=self.restored_fixture();row=m['files'][0];path=Path(row['path'])
            path.rename(area/'old-inode.class');path.write_bytes(raw)
            self.assertNotEqual(path.lstat().st_ino,row['generation'][1])
            self.assertTrue(r.finish_restore(m));self.assertTrue(r.validate_restored_state(m))
            self.assertFalse(r.validate_history_raw_state(m,require_retired=False,restore_verified=True))

        def test_parent_open_failure_closes_acquired_raw_fd_and_keeps_leaf(self):
            area,m,raw=self.fixture();row=m['files'][0];parent=Path(row['path']).parent
            original_open=r.os.open;acquired=[]
            def fail_parent(path,flags,*args,**kwargs):
                if Path(path)==parent and flags&os.O_DIRECTORY:
                    raise PermissionError('synthetic parent-open failure')
                fd=original_open(path,flags,*args,**kwargs);acquired.append(fd);return fd
            with mock.patch.object(r.os,'open',side_effect=fail_parent):
                with self.assertRaises(PermissionError):
                    with r.raw_parent_fds(row):self.fail('parent acquisition unexpectedly succeeded')
            self.assertEqual(len(acquired),1)
            with self.assertRaises(OSError):os.fstat(acquired[0])
            self.assertEqual(Path(row['path']).read_bytes(),raw)

        def test_final_restore_times_follow_all_membership_and_payload_reads(self):
            area,m,raw=self.restored_fixture();events=[]
            original_tree=r.tree_state;original_verify=r.verify;original_utime=r.os.utime
            def traversed(*args,**kwargs):events.append('traverse');return original_tree(*args,**kwargs)
            def read_payload(*args,**kwargs):events.append('payload-read');return original_verify(*args,**kwargs)
            def time_write(*args,**kwargs):events.append('time-write');return original_utime(*args,**kwargs)
            with mock.patch.object(r,'tree_state',side_effect=traversed),mock.patch.object(r,'verify',side_effect=read_payload),mock.patch.object(r.os,'utime',side_effect=time_write):
                self.assertTrue(r.finish_restore(m))
            reads=[i for i,x in enumerate(events) if x in ('traverse','payload-read')]
            writes=[i for i,x in enumerate(events) if x=='time-write']
            self.assertTrue(reads and writes);self.assertLess(max(reads),min(writes))
            self.assertTrue(r.restored_metadata(m,require_atime=True))

        def test_resource_contract_rss_is_full_driver_plus_parent(self):
            contract=json.loads((S/'HISTORY-RECEIPT-CONTRACT.json').read_bytes())
            resource=json.loads((S/'RESOURCE-PLAN.json').read_bytes())
            self.assertIn('RSS256MiB',contract['worstCaseAndNet'])
            self.assertEqual(sum(resource['RSSComponents'].values()),268435456)
            for bill in resource['bill'].values():self.assertEqual(bill['RSSBytes'],268435456)

        def test_corrupt_frame_and_reserved_record_refused(self):
            area,m,raw=self.fixture();path=area/'result.frame'
            with path.open('xb') as f:f.truncate(65536)
            p=driver.critical_write(path,dict(status='RESERVED'),65536)
            with self.assertRaises(ValueError):r.frame_read(p)
            driver.critical_write(path,dict(status='SYNTHETIC_CLOSED0'),65536)
            data=bytearray(path.read_bytes());data[8]^=1;path.write_bytes(data)
            with self.assertRaises(ValueError):r.frame_read(r.pin(path))

        def test_fixed_scope_cannot_expand_to_other_output(self):
            with self.assertRaises(ValueError):r.fixed_maps(dict(maps=[]))

        def test_collected_exit_is_not_inferred_from_closed_frames(self):
            area,m,raw=self.fixture();paths={}
            for name,size in r.SLOTS.items():
                paths[name]=area/(name+'.frame')
                with paths[name].open('xb') as f:f.truncate(size)
            result=driver.critical_write(paths['RESULT'],dict(status='CUSTODY_CLOSED0',mode='CUSTODY',pid=701,errors=[]),65536)
            terminal=driver.critical_write(paths['TERMINAL'],dict(status='SYNTHETIC',mode='CUSTODY',pid=701,exitCode=0,result=result),16384)
            release=driver.critical_write(paths['RELEASE'],dict(mode='CUSTODY',pid=701,released=True,fdClosed=True,errors=[],result=result,terminal=terminal),16384)
            observed=dict(driverPid=701,exitCode=1,mode='CUSTODY',result=result,terminal=terminal,release=release)
            collection=r.emit(area/'bad-collection.json',observed)
            lifecycle=dict(result=result,terminal=terminal,release=release,collection=collection,
                           mapping={k:'/'+k for k in observed})
            with self.assertRaises(ValueError):r.closed(lifecycle,'CUSTODY')
            observed['exitCode']=0;lifecycle['collection']=r.emit(area/'good-collection.json',observed)
            self.assertEqual(r.closed(lifecycle,'CUSTODY')['pid'],701)

        def test_unsafe_member_names_refused(self):
            for name in ['/absolute','../parent','nested/../parent','a//b','a\\b']:
                with self.assertRaises(ValueError):r.safe(name)

    suite=unittest.defaultTestLoader.loadTestsFromTestCase(CodecControls)
    result=unittest.TextTestRunner(verbosity=2).run(suite)
    if sum(x.stat().st_blocks*512 for x in scratch.rglob('*'))>2097152:raise ValueError('Isolated control output cap')
    return 0 if result.wasSuccessful() else 1


if __name__=='__main__':
    raise SystemExit(main())
