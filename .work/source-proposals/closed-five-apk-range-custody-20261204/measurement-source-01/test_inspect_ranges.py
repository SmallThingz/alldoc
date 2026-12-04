"""UNRUN source controls of the actual inspector and accepted restore codec.
Synthetic ZIP/data fixtures are not AllDoc/APK/runtime acceptance.
Caller must admit full resources before this script creates its own B scratch.
"""
import copy
import hashlib
import io
import os
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent))
sys.path.insert(0,str(HERE))
import inspect_ranges as production
import range_codec as codec

SCRATCH = Path('/dev/shm/alldoc-control8a-build-c64cc5a/closed-five-range-source-tests-20261204-01')

def row(path):
    s=path.stat();data=path.read_bytes()
    return dict(path=str(path),device=s.st_dev,inode=s.st_ino,mode=s.st_mode,uid=s.st_uid,gid=s.st_gid,
        nlink=s.st_nlink,bytes=s.st_size,mtimeNs=s.st_mtime_ns,ctimeNs=s.st_ctime_ns,
        sha256=hashlib.sha256(data).hexdigest())

def zip_bytes(entries, timestamp=(2020,1,1,0,0,0), comment=b'', method=zipfile.ZIP_DEFLATED):
    output=io.BytesIO()
    with zipfile.ZipFile(output,'w') as archive:
        archive.comment=comment
        for name,payload in entries:
            item=zipfile.ZipInfo(name,date_time=timestamp);item.compress_type=method
            archive.writestr(item,payload)
    return output.getvalue()

class InspectorControls(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        assert not SCRATCH.exists(), 'One source-test attempt only; no retry'
        SCRATCH.mkdir(mode=0o700)

    def setUp(self):
        self.directory=Path(tempfile.mkdtemp(prefix=self._testMethodName+'-',dir=SCRATCH))
        self.handles=[]

    def open_data(self,name,data):
        path=self.directory/name
        with path.open('xb') as f:f.write(data)
        handle=path.open('rb');self.handles.append(handle)
        return handle,row(path)

    def tearDown(self):
        for f in self.handles:f.close()
        # Preserve every synthetic fixture/output on success and failure; no cleanup.

    def indexes(self):
        payload=b'repeated native-like inert data'*400
        k,kr=self.open_data('keeper.zip',zip_bytes([('base-name',payload)]))
        t,tr=self.open_data('target.zip',zip_bytes([('other-name',payload),('changed',b'unique')],
            timestamp=(2022,2,2,0,0,0),comment=b'original footer'))
        return k,kr,t,tr,production.index_payloads(k.fileno(),kr),production.index_payloads(t.fileno(),tr)

    def test_equal_raw_payload_with_distinct_whole_container(self):
        k,kr,t,tr,ki,ti=self.indexes();self.assertNotEqual(kr['sha256'],tr['sha256'])
        result=production.measure_target(t.fileno(),ti,k.fileno(),ki)
        self.assertEqual(len(result['matchingRanges']),1)
        self.assertNotEqual(result['matchingRanges'][0]['targetMember'],result['matchingRanges'][0]['keeperMember'])
        self.assertEqual(sum(p['bytes'] for p in result['coverage']),tr['bytes'])
        self.assertFalse(result['archiveCreated']);self.assertIsNone(result['netAllocatedGain'])

    def test_same_name_crc_metadata_not_raw_equality(self):
        a,ar=self.open_data('a.bin',b'AAAA');b,br=self.open_data('b.bin',b'BBBB')
        fake=dict(offset=0,bytes=4,sha256=hashlib.sha256(b'AAAA').hexdigest(),crc=123,name='same')
        self.assertFalse(production.raw_equal(a.fileno(),fake,b.fileno(),fake))

    def test_empty_payload_not_referenced(self):
        f,r=self.open_data('empty.zip',zip_bytes([('empty',b'')],method=zipfile.ZIP_STORED))
        index=production.index_payloads(f.fileno(),r)
        self.assertFalse(production.raw_equal(f.fileno(),index['entries'][0],f.fileno(),index['entries'][0]))

    def test_duplicate_names_keep(self):
        f,r=self.open_data('duplicate.zip',zip_bytes([('same',b'one'),('same',b'two')]))
        with self.assertRaises(ValueError):production.index_payloads(f.fileno(),r)

    def test_encrypted_flag_keep(self):
        data=bytearray(zip_bytes([('one',b'data')]))
        struct.pack_into('<H',data,6,struct.unpack_from('<H',data,6)[0]|1)
        central=data.index(b'PK\x01\x02');struct.pack_into('<H',data,central+8,struct.unpack_from('<H',data,central+8)[0]|1)
        f,r=self.open_data('encrypted.zip',data)
        with self.assertRaises(ValueError):production.index_payloads(f.fileno(),r)

    def test_local_central_disagreement_keep(self):
        data=bytearray(zip_bytes([('one',b'data')]))
        struct.pack_into('<H',data,8,0)
        f,r=self.open_data('disagree.zip',data)
        with self.assertRaises(ValueError):production.index_payloads(f.fileno(),r)

    def test_directory_limit_before_zipfile_allocation(self):
        data=bytearray(zip_bytes([('one',b'data')]))
        end=data.rindex(b'PK\x05\x06')
        struct.pack_into('<H',data,end+8,4097);struct.pack_into('<H',data,end+10,4097)
        f,r=self.open_data('oversize.zip',data)
        with patch.object(production.zipfile,'ZipFile',side_effect=AssertionError('must not allocate index')):
            with self.assertRaises(ValueError):production.index_payloads(f.fileno(),r)

    def test_source_generation_change_keep(self):
        f,r=self.open_data('source.zip',zip_bytes([('one',b'data')]))
        (self.directory/'source.zip').write_bytes(b'changed')
        with self.assertRaises(ValueError):production.index_payloads(f.fileno(),r)

    def test_named_substitution_keep(self):
        f,r=self.open_data('source.zip',zip_bytes([('one',b'data')]))
        replacement=self.directory/'replacement';replacement.write_bytes(b'other')
        os.replace(replacement,self.directory/'source.zip')
        with self.assertRaises(ValueError):production.index_payloads(f.fileno(),r)

    def test_full_reconstruction_exact_original(self):
        k,kr,t,tr,ki,ti=self.indexes();m=production.measure_target(t.fileno(),ti,k.fileno(),ki)
        original=(self.directory/'target.zip').read_bytes();pool=bytearray();pieces=[]
        proofs={p['targetOffset']:p for p in m['matchingRanges']}
        for interval in m['coverage']:
            off,n=interval['outputOffset'],interval['bytes'];data=original[off:off+n]
            if interval['kind']=='literal':source=len(pool);pool.extend(data)
            else:source=proofs[off]['keeperOffset']
            pieces.append(dict(kind=interval['kind'],outputOffset=off,offset=source,bytes=n,sha256=hashlib.sha256(data).hexdigest()))
        literal,lr=self.open_data('literal.bin',pool)
        recipe=dict(schema=1,format='ordered-byte-ranges-v1',candidate=tr,keeper=kr,literalPool=lr,pieces=pieces,
            expectedRestoredBytes=tr['bytes'],expectedRestoredSha256=tr['sha256'])
        restored=b''.join(codec.restore_chunks(recipe,m['matchingRanges'],k.fileno(),literal.fileno(),t.fileno()))
        self.assertEqual(restored,original)
        for mutation in ('gap','overlap','missing','wronghash','foreignproof'):
            bad=copy.deepcopy(recipe);proof=copy.deepcopy(m['matchingRanges'])
            if mutation=='gap':bad['pieces'][0]['outputOffset']=1
            if mutation=='overlap':bad['pieces'][1]['outputOffset']=0
            if mutation=='missing':bad['pieces'].pop()
            if mutation=='wronghash':bad['pieces'][0]['sha256']='0'*64
            if mutation=='foreignproof':proof[0]['keeperSha256']='0'*64
            with self.subTest(mutation=mutation),self.assertRaises(ValueError):
                list(codec.restore_chunks(bad,proof,k.fileno(),literal.fileno(),t.fileno()))

if __name__=='__main__':
    unittest.main(verbosity=2)
