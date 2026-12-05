"""UNRUN focused Source04 controls. Synthetic in-memory ZIPs only, no actual runtime/JAR/D8."""
import ast
import contextlib
import copy
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import re
import stat
from types import SimpleNamespace
import unittest
import zipfile
import zlib


NAMES={'need','identity','safe_name','program_entry_kind','_same_content','_size_cap','_stream_identity',
       '_file_member','_open_member','_consume_member','_whole_file','_metadata_cost','_hash_json',
       '_collect_program','program_plan','program_jar','measured_zip_bound','_needs_zip64'}


def production():
    root=Path(__file__).resolve().parent;pin=json.loads((root/'TEST-SOURCE-PINS.json').read_bytes())['code']['recipes']
    raw=Path(pin['path']).read_bytes()
    if len(raw)!=pin['bytes'] or hashlib.sha256(raw).hexdigest()!=pin['sha256']:raise ValueError('Source pin changed')
    tree=ast.parse(raw);nodes=[n for n in tree.body if isinstance(n,ast.FunctionDef) and n.name in NAMES]
    if {n.name for n in nodes} != NAMES:raise ValueError('Production definition set changed')
    constants=[n for n in tree.body if isinstance(n,ast.Assign) and len(n.targets)==1 and
               isinstance(n.targets[0],ast.Name) and n.targets[0].id in {'ZIP_MEMBER_COUNT_CAP','ZIP_READ_METHODS','STREAM_BLOCK_BYTES'}]
    ns=dict(Path=Path,PurePosixPath=PurePosixPath,hashlib=hashlib,json=json,re=re,stat=stat,zipfile=zipfile,zlib=zlib)
    exec(compile(ast.Module(body=constants+nodes,type_ignores=[]),pin['path'],'exec'),ns)
    return ns


def identity(raw):return dict(bytes=len(raw),sha256=hashlib.sha256(raw).hexdigest())


class Fixture:
    def __init__(self,first=None,second=None,direct=None):
        self.ns=production();self.raw={};self.archives={};self.output=io.BytesIO()
        first=first or {'META-INF/versions/9/module-info.class':b'a'*1431,'lib/A.class':b'classA'}
        second=second or {'META-INF/versions/9/module-info.class':b'b'*846,'lib/B.class':b'classB'}
        def jar(path,members):
            buffer=io.BytesIO()
            with zipfile.ZipFile(buffer,'w') as out:
                for name,raw in members.items():out.writestr(name,raw)
            self.archives[path]=buffer.getvalue();return dict(path=path,**identity(buffer.getvalue()))
        runtime=jar('/memory/runtime-r.jar',{'main/R.class':b'R'})
        ownr=jar('/memory/test-r.jar',{'test/R.class':b'TR'})
        origins=[]
        for n,members in enumerate((first,second)):
            row=jar('/memory/runtime'+str(n)+'.jar',members)
            origins.append(dict(gav='example:runtime'+str(n)+':1',container=row,memberIdentity=row))
        files={}
        for name,raw in (direct or {'test/SelectedTest.class':b'testbody'}).items():
            path='/memory/classes/'+name;self.raw[path]=raw;files[name]=dict(path=path,**identity(raw))
        self.c=dict(sourceSnapshot=dict(path='/memory/snapshot',bytes=1,sha256='a'*64),
                    roles=dict(TEST=dict(files=files,javaFiles={},producer={},javaAssociation={})),
                    outputRoles=dict(actualAppRuntimeR=runtime))
        self.config=dict(maxContainerBytes=64*1048576,maxProgramBytes={'TEST':16*1048576},
                         runtimeR=runtime,testOwnR=ownr,projectRExclusions={},zipMetadataReserveBytes=4*1048576)
        self.origins=origins
        def manifest(locator,cap):
            with zipfile.ZipFile(io.BytesIO(self.archives[locator['container']['path']])) as archive:
                return {n:identity(archive.read(n)) for n in archive.namelist()}
        def source_archive(locator,cap):return zipfile.ZipFile(io.BytesIO(self.archives[locator['container']['path']]))
        def file_content(row,cap,sink=None):
            raw=self.raw[row['path']]
            if sink is not None:sink.write(raw)
            return dict(**identity(raw),crc32=zlib.crc32(raw))
        def output_pin(path):return dict(path='/memory/program.jar',**identity(path.getvalue()))
        def output_inventory(row,cap):
            if identity(self.output.getvalue())!={k:row[k] for k in ('bytes','sha256')}:raise ValueError('output pin')
            with zipfile.ZipFile(io.BytesIO(self.output.getvalue())) as archive:
                return {info.filename:dict(**identity(archive.read(info)),crc32=info.CRC,compression=info.compress_type)
                        for info in archive.infolist()}
        self.ns.update(_pinned_stream=lambda row,cap:contextlib.nullcontext(io.BytesIO(self.raw[row['path']])),
                       _program_archive_manifest=manifest,_program_archive=source_archive,
                       _file_content=file_content,pin=output_pin,zip_inventory=output_inventory)

    def plan(self):return self.ns['program_plan'](self.c,'TEST',self.origins,self.config)
    def write(self,plan):return self.ns['program_jar'](self.output,self.c,'TEST',self.origins,self.config,expected_plan=plan)


class ModuleDescriptorContract(unittest.TestCase):
    def test_exact_root_and_valid_mr_descriptors(self):
        kind=production()['program_entry_kind']
        for name in ('module-info.class','META-INF/versions/9/module-info.class','META-INF/versions/11/module-info.class','META-INF/versions/21/module-info.class'):
            self.assertEqual(kind(name),'JAVA_MODULE_DESCRIPTOR')

    def test_nonmodule_and_near_miss_paths_are_not_waived(self):
        kind=production()['program_entry_kind']
        for name in ('real/A.class','META-INF/versions/9/real/A.class','pkg/module-info.class',
                     'META-INF/versions/8/module-info.class','META-INF/versions/09/module-info.class',
                     'META-INF/versions/x/module-info.class','Module-info.class'):
            self.assertEqual(kind(name),'PROGRAM_CLASS')
        self.assertEqual(kind('META-INF/services/example.Service'),'NON_CLASS')
        with self.assertRaises(ValueError):kind('../module-info.class')

    def test_two_distinct_versioned_descriptors_do_not_collide(self):
        fixture=Fixture();plan=fixture.plan()
        excluded=plan['moduleDescriptorExclusions']
        self.assertEqual(len(excluded),2);self.assertEqual({x['bytes'] for x in excluded},{1431,846})
        self.assertEqual({x['name'] for x in excluded},{'META-INF/versions/9/module-info.class'})
        self.assertTrue(all('module-info' not in name for name in plan['entries']))
        self.assertTrue(all('module-info' not in name for name in plan['classNames']))

    def test_plan_writer_and_inspector_expectations_share_selection(self):
        fixture=Fixture(first={'module-info.class':b'root','META-INF/versions/9/module-info.class':b'v9','lib/A.class':b'A'})
        plan=fixture.plan();result=fixture.write(plan)
        with zipfile.ZipFile(io.BytesIO(fixture.output.getvalue())) as archive:names=set(archive.namelist())
        self.assertEqual(names,set(plan['entries']));self.assertEqual(result['classNames'],plan['classNames'])
        self.assertEqual(set(result['classNames']),{n[:-6].replace('/','.') for n in names})
        self.assertFalse(any(n.endswith('module-info.class') for n in names))

    def test_direct_descriptor_uses_same_classifier(self):
        fixture=Fixture(direct={'module-info.class':b'directmodule','test/SelectedTest.class':b'test'})
        plan=fixture.plan();self.assertTrue(any(x['origin']=='CURRENT_TEST' and x['name']=='module-info.class' for x in plan['moduleDescriptorExclusions']))
        self.assertNotIn('module-info.class',plan['entries'])

    def test_ordinary_duplicate_class_still_rejects(self):
        fixture=Fixture(first={'lib/Duplicate.class':b'one'},second={'lib/Duplicate.class':b'two'})
        with self.assertRaisesRegex(ValueError,'Duplicate program class'):fixture.plan()

    def test_real_mr_implementation_is_retained_without_flattening(self):
        name='META-INF/versions/9/real/Implementation.class'
        fixture=Fixture(first={name:b'implementation','module-info.class':b'desc'})
        plan=fixture.plan();fixture.write(plan)
        self.assertIn(name,plan['entries'])
        with zipfile.ZipFile(io.BytesIO(fixture.output.getvalue())) as archive:self.assertIn(name,archive.namelist())
        self.assertNotIn('real/Implementation.class',plan['entries'])

    def test_tampered_plan_descriptor_entry_refuses_before_write(self):
        fixture=Fixture();plan=fixture.plan();changed=copy.deepcopy(plan)
        changed['entries']['META-INF/versions/9/module-info.class']=dict(bytes=1,sha256='0'*64,origin='foreign')
        with self.assertRaisesRegex(ValueError,'Recomputed program plan differs'):fixture.write(changed)
        self.assertEqual(fixture.output.getvalue(),b'')


if __name__ == '__main__':unittest.main(verbosity=2)
