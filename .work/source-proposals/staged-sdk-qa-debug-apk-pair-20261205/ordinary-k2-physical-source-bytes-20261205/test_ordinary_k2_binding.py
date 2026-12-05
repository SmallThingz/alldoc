"""UNRUN metadata-only controls. No SDK import, class/JAR/Source body or tool IO."""
import ast
import copy
import hashlib
import json
import os
from pathlib import Path
import unittest


def need(ok,message):
    if not ok:raise ValueError(message)


def identity(row):return {k:row[k] for k in ('path','bytes','sha256')}


def source_namespace():
    root=Path(__file__).resolve().parent
    pins=json.loads((root/'TEST-SOURCE-PINS.json').read_bytes())
    row=pins['helper'];raw=Path(row['path']).read_bytes()
    need(len(raw)==row['bytes'] and hashlib.sha256(raw).hexdigest()==row['sha256'],'Exact helper Source pin')
    tree=ast.parse(raw);names={'ordinary_argv','test_counts','qualify'}
    nodes=[x for x in tree.body if isinstance(x,ast.FunctionDef) and x.name in names]
    need({x.name for x in nodes}==names,'Exact ordinary production definitions')
    ns={'os':os,'Path':Path}
    exec(compile(ast.Module(body=nodes,type_ignores=[]),row['path'],'exec'),ns)
    return ns,pins


class Fixture:
    def __init__(self):
        self.ns,pins=source_namespace();root=Path(__file__).resolve().parent
        row=pins['inputs'];raw=Path(row['path']).read_bytes()
        need(len(raw)==row['bytes'] and hashlib.sha256(raw).hexdigest()==row['sha256'],'Exact input catalog')
        inputs=json.loads(raw);self.docs={};self.valid={}
        for ref in inputs['documents']:
            data=Path(ref['path']).read_bytes()
            need(len(data)==ref['bytes'] and hashlib.sha256(data).hexdigest()==ref['sha256'],'Original metadata pin')
            self.docs[ref['path']]=json.loads(data);self.valid[ref['path']]=ref
        self.pins=inputs['bindings'];self.bindings={k:self.read(v) for k,v in self.pins.items()}
        self.items={};layout={}
        for role,binding in self.bindings.items():
            manifest=self.read(binding['sourceInputs'])
            if role=='APP':
                sources=manifest['canonicalKotlinSources'];java=manifest['javaOnlyClasses'];jr=Path(manifest['javaOnlyClassesRoot'])
            else:
                sources=manifest['kotlinSources']+manifest['reusedTestJavaSources'];java=manifest['reusedTestJavaOnlyClasses'];jr=Path(manifest['reusedTestJavaOnlyClassesRoot'])
            producer=dict(kind='ORDINARY_FULL_CANONICAL_K2_'+role+'_DIRECTORY',binding=self.pins[role])
            if role=='TEST':producer['appBinding']=self.pins['APP']
            self.items[role]=dict(producer=producer,sourceRows=copy.deepcopy(sources),destination=binding['classesRoot'],
                files=copy.deepcopy(binding['outputFiles']),module=dict(name=manifest['expectedModule'],file=copy.deepcopy(binding['module'])),
                javaFiles={Path(x['path']).relative_to(jr).as_posix():identity(x) for x in java})
            layout[binding['classesRoot']]=list(binding['outputFiles'])
        self.context=dict(roles=self.items,outputRoles=dict(actualUiCompileJar=self.bindings['APP']['qualifiedUiJar']))
        self.layout=layout
        class MetadataPath(type(Path())):
            def rglob(self,pattern):return iter(type(self)(str(self/name)) for name in layout[str(self)])
            def is_symlink(self):return False
            def is_file(self):return True
        # Only directory membership is injected. This is not physical directory,
        # bytecode or held-FD/generation verification; runtime reader still does those.
        self.ns['Path']=MetadataPath
    def read(self,row):
        need(self.valid[row['path']]==identity(row),'Exact preverified metadata reference')
        return self.docs[row['path']]
    def record(self,role,key):return self.read(self.bindings[role][key])
    def qualify(self,role):
        item=self.items[role]
        return self.ns['qualify'](self.context,item,role,item['producer'],item['sourceRows'],
            read=self.read,need=need,identity=identity,safe_name=lambda name:name)


class OrdinaryBindingContract(unittest.TestCase):
    def test_current_actual_app_metadata_positive(self):
        f=Fixture();manifest,selected,declared=f.qualify('APP')
        self.assertEqual(len(manifest['canonicalKotlinSources']),f.bindings['APP']['sourceCount'])
        self.assertIsNone(selected);self.assertIsNone(declared)
    def test_current_actual_test_dynamic_selection_positive(self):
        f=Fixture();manifest,selected,declared=f.qualify('TEST')
        self.assertEqual(len(selected),f.bindings['TEST']['counts']['selected'])
        self.assertEqual(len(declared),f.bindings['TEST']['counts']['physicalTestDeclarations'])
    def test_foreign_operator_pid_refuses(self):
        f=Fixture();f.record('APP','result')['operatorPid']+=1
        with self.assertRaises(ValueError):f.qualify('APP')
    def test_nonzero_compiler_exit_refuses(self):
        f=Fixture();f.record('APP','result')['compilerExitCode']=1
        with self.assertRaises(ValueError):f.qualify('APP')
    def test_wrapper_pass_relabel_refuses(self):
        f=Fixture();f.record('APP','result')['wrapperPassClaim']=True
        with self.assertRaises(ValueError):f.qualify('APP')
    def test_historical_binding_kind_refuses(self):
        f=Fixture();f.bindings['APP']['kind']='NEW_FULL_APP_OUTPUT_BINDING_FOR_TEST137'
        with self.assertRaises(ValueError):f.qualify('APP')
    def test_partial_inventory_refuses(self):
        f=Fixture();f.items['APP']['files'].pop(next(n for n in f.items['APP']['files'] if n.endswith('.class')))
        with self.assertRaises(ValueError):f.qualify('APP')
    def test_unlisted_directory_member_refuses(self):
        f=Fixture();f.layout[f.bindings['APP']['classesRoot']].append('foreign/Extra.class')
        with self.assertRaises(ValueError):f.qualify('APP')
    def test_source_generation_mismatch_refuses(self):
        f=Fixture();f.record('APP','sourceSnapshot')['appSources'][0]['sha256']='0'*64
        with self.assertRaises(ValueError):f.qualify('APP')
    def test_actual_argv_nonpath_mutation_refuses(self):
        f=Fixture();f.record('APP','actualCommand')['argv'][-1]='/foreign/BuildConfig.java'
        with self.assertRaises(ValueError):f.qualify('APP')
    def test_test_template_app_path_is_not_actual_friend(self):
        f=Fixture();cmd=f.record('TEST','actualCommand');manifest=f.record('TEST','sourceInputs')
        index=next(i for i,x in enumerate(cmd['argv']) if x.startswith('-Xfriend-paths='))
        cmd['argv'][index]='-Xfriend-paths='+','.join(manifest['orderedFriends'])
        with self.assertRaises(ValueError):f.qualify('TEST')
    def test_foreign_app_binding_refuses(self):
        f=Fixture();f.bindings['TEST']['fullAppBinding']=dict(f.pins['APP'],sha256='0'*64)
        with self.assertRaises(ValueError):f.qualify('TEST')
    def test_foreign_test_count_refuses(self):
        f=Fixture();f.record('TEST','result')['counts']['selected']-=1
        with self.assertRaises(ValueError):f.qualify('TEST')
    def test_declaration_from_foreign_source_refuses(self):
        f=Fixture();f.record('TEST','sourceInputs')['selection']['declarations'][0]['source']['sha256']='0'*64
        with self.assertRaises(ValueError):f.qualify('TEST')
    def test_module_identity_refuses_old_pin(self):
        f=Fixture();f.items['TEST']['module']['file']=dict(f.items['TEST']['module']['file'],sha256='0'*64)
        with self.assertRaises(ValueError):f.qualify('TEST')
    def test_source_bookend_failure_refuses(self):
        f=Fixture();f.record('TEST','result')['sourceAndDependencyBookendsMatch']=False
        with self.assertRaises(ValueError):f.qualify('TEST')


class RuntimeRFixture(Fixture):
    def __init__(self):
        super().__init__()
        root=Path(__file__).resolve().parent
        pins=json.loads((root/'TEST-SOURCE-PINS.json').read_bytes())
        row=pins['runtimeREvidence'];raw=Path(row['path']).read_bytes()
        need(len(raw)==row['bytes'] and hashlib.sha256(raw).hexdigest()==row['sha256'],'Original R metadata pin')
        self.proof=json.loads(raw);self.docs[row['path']]=self.proof;self.valid[row['path']]=row
        self.config=dict(testRuntimeREvidence=row,testCompileOwnR=copy.deepcopy(self.proof['testCompileOwnR']),
                         testRuntimeR=copy.deepcopy(self.proof['testRuntimeR']))
        self.members={self.config['testCompileOwnR']['path']:copy.deepcopy(self.proof['testCompileOwnRMembers']),
                      self.config['testRuntimeR']['path']:copy.deepcopy(self.proof['testRuntimeRMembers'])}
        source=pins['recipes'];raw=Path(source['path']).read_bytes()
        need(len(raw)==source['bytes'] and hashlib.sha256(raw).hexdigest()==source['sha256'],'Exact R-role Source pin')
        node=next(n for n in ast.parse(raw).body if isinstance(n,ast.FunctionDef) and n.name=='_test_runtime_r')
        ns=dict(read=self.read,identity=identity,need=need,
                _whole_file=lambda row:dict(container=row),
                _program_archive_manifest=lambda loc,cap:self.members[loc['container']['path']],
                _same_content=lambda a,b:all(a[k]==b[k] for k in ('bytes','sha256')))
        exec(compile(ast.Module(body=[node],type_ignores=[]),source['path'],'exec'),ns)
        self.r_role=ns['_test_runtime_r']
    def check(self):return self.r_role(self.context,self.config,64*1024*1024)


class RuntimeRContract(unittest.TestCase):
    def test_distinct_literal_runtime_r_members_positive(self):
        f=RuntimeRFixture();locator,entries=f.check()
        self.assertEqual(locator['container'],f.proof['testRuntimeR'])
        self.assertEqual(set(entries),set(f.proof['testRuntimeRMembers']))
    def test_compile_own_r_cannot_be_relabelled_runtime(self):
        f=RuntimeRFixture();f.config['testRuntimeR']=f.config['testCompileOwnR']
        with self.assertRaises(ValueError):f.check()
    def test_missing_runtime_style_owner_refuses(self):
        f=RuntimeRFixture();f.members[f.config['testRuntimeR']['path']].pop('androidx/test/core/R$style.class')
        with self.assertRaises(ValueError):f.check()
    def test_changed_shared_r_member_refuses(self):
        f=RuntimeRFixture();f.members[f.config['testRuntimeR']['path']]['app/smallthingz/alldoc/test/R.class']['sha256']='0'*64
        with self.assertRaises(ValueError):f.check()


if __name__=='__main__':unittest.main(verbosity=2)
