#!/usr/bin/env python3
"""Run the adopted exact38 stdlib tests; redirect only temporary fixture directories."""
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import stat
import sys
import tempfile
import time
import types
import unittest

sys.dont_write_bytecode=True
HERE=Path(__file__).resolve().parent
PACKET=HERE.parent.parent
ROOT=Path('/workspace/alldoc')
TMP=Path('/dev/shm/alldoc-control8a-build-c64cc5a/app-build/source-proposals/reader-table-selection-theme-host38-20261204-02')
adopt=runpy.run_path(str(PACKET/'adoption/adopt.py'),run_name='host38_owned_source_support')
row,emit,require=adopt['row'],adopt['emit'],adopt['require']

def temp_state():
    paths=[TMP]+list(TMP.rglob('*')) if TMP.exists() else []
    states=[p.lstat() for p in paths]
    return dict(path=str(TMP),exists=os.path.lexists(TMP),entries=sorted(str(p.relative_to(TMP)) for p in paths if p!=TMP),
        apparentFileBytes=sum(s.st_size for s in states if stat.S_ISREG(s.st_mode)),
        allocatedBytes=sum(s.st_blocks*512 for s in states))

def input_state():
    source_row=row(HERE/'SOURCE-PINS.json')
    require(source_row['sha256']=='601de62226f6c663dbbea997028ccb5f122e0e26c20d9f17b5168e73bcd76085','golden source seal')
    source=json.loads((HERE/'SOURCE-PINS.json').read_bytes())
    correction_path=HERE/'correction-transaction-01/RESULT.json'
    correction=json.loads(correction_path.read_bytes())
    release_path=HERE/'correction-transaction-01/LOCK-RELEASED.json'
    released=json.loads(release_path.read_bytes())
    require(correction['status']=='CORRECTED_EXACT_TWO_GOLDENS' and correction['exitCode']==0 and correction['protectedMatches'] is True,
        'actual reviewed golden source correction')
    require(released['released'] is True and released['result']['sha256']==row(correction_path)['sha256'],'correction release join')
    council=adopt['verify'](correction['council']);receipt=json.loads(Path(council['path']).read_bytes())
    require(receipt['decision']=='ACCEPT' and receipt['sourcePins']['sha256']==source_row['sha256'],'independent golden source council')
    immutable=[source_row,council,row(correction_path),row(release_path)]
    for name,q in source['bundle'].items():
        require(receipt['sha256'][name]==q['sha256'],'reviewed golden bundle');immutable.append(adopt['verify'](q))
    p=adopt['plan']();product=adopt['verify'](p['source']);product_council=adopt['verify'](p['council'])
    require(product['sha256']=='b94ea108786b1b3a39e8e4fa49c32d8d2a81cd15916c9b6ef458d91b098a8212' and
        product_council['sha256']=='7c1b2b2fabd61a6aa74255de7c99780dfdcc0ca5eff81a876e42d178631ceab2','product13 authorities')
    immutable.extend([product,product_council])
    product_source=json.loads(Path(product['path']).read_bytes())
    actual={}
    for item in p['targets']:
        q=row(ROOT/item['target'])
        require(all(q[k]==item['postimage'][k] for k in ('bytes','sha256')),'adopted product13 differs')
        actual[item['target']]=q;immutable.append(adopt['verify'](item['postimage']))
    result_path=PACKET/'adoption/transaction-01/RESULT.json';result=json.loads(result_path.read_bytes())
    require(result['status']=='ADOPTED_EXACT_13_SOURCE_FILES' and result['exitCode']==0 and actual==result['installed'],'actual unchanged product13')
    for q in product_source['artifacts']+product_source['constituentReferences']+product_source['readonlyMaintainedSupport']:
        if q['path']==str(ROOT/'scripts/test_bootstrap_native_ui.py'):
            saved=adopt['verify'](source['preimage'])
            require(saved['bytes']==q['bytes'] and saved['sha256']==q['sha256'],'historical test path/source association')
            immutable.append(dict(historicalReported=q,retainedPreimage=saved))
        else:immutable.append(adopt['verify'](q))
    current=row(ROOT/'scripts/test_bootstrap_native_ui.py')
    require(current==correction['after'] and current['sha256']==source['postimage']['sha256'],'current corrected test')
    first=json.loads((HERE/'FIRST-ATTEMPT.json').read_bytes())
    require(sorted(str(q) for q in HERE.parent.iterdir() if q.is_file())==sorted(q['path'] for q in first['files']),'first failure membership')
    for q in first['files']:immutable.append(adopt['verify'](q))
    own=json.loads((HERE/'HOST-SOURCE-PINS.json').read_bytes())
    for q in own['bundle'].values():immutable.append(adopt['verify'](q))
    return dict(immutable=immutable,canonical13=actual,correctedTest=current,harnessSource=row(HERE/'HOST-SOURCE-PINS.json'),
        adoptionResult=row(result_path),protected=adopt['protected']())


def free_space():
    result={}
    for path in (ROOT,Path('/dev/shm')):
        value=os.statvfs(path)
        result[str(path)]=value.f_bavail*value.f_frsize
    return result


def main():
    require(not (HERE/'START.json').exists(),'one invocation only; no unchanged retry')
    lock=os.open(adopt['LOCK'],os.O_RDWR|os.O_NOFOLLOW)
    try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BlockingIOError:
        os.close(lock);print('BUSY shared EXNB lock');return 75
    original=tempfile.TemporaryDirectory
    before=None;started=time.monotonic();failure=None;closure=None;discovered=None;created=False
    code=1;status='HOST38_FAILED';counts=dict(testsRun=0,failures=0,errors=0,skipped=0);samples=[]
    class OwnedTemporaryDirectory(original):
        def __init__(self,*args,**kwargs):
            args=list(args);requested=args[2] if len(args)>2 else kwargs.get('dir')
            require(requested is None or str(requested)=='/dev/shm','unexpected fixture dir')
            if len(args)>2:args[2]=str(TMP);kwargs.pop('dir',None)
            else:kwargs['dir']=str(TMP)
            super().__init__(*args,**kwargs)
        def cleanup(self):
            samples.append(temp_state())
            super().cleanup()
    try:
        before=input_state()
        require(not os.path.lexists(TMP),'owned fixture root must be absent')
        free=os.statvfs(ROOT);free_bytes=free.f_bavail*free.f_frsize
        # Actual existing patch/pin fixture payloads plus records, not a global free-space floor.
        fixture_payload=sum(x.stat().st_size for x in (ROOT/'third_party/native-ui/source.json',ROOT/'third_party/native-ui/patches/alldoc-owned-code67.patch'))
        require(free_bytes>len(json.dumps(before).encode())*2+65536,'insufficient observed Root receipt space')
        shm=os.statvfs('/dev/shm');free_shm=shm.f_bavail*shm.f_frsize
        require(free_shm>fixture_payload+65536,'insufficient observed SHM fixture space')
        require(TMP.parent.resolve()==TMP.parent and TMP.parent.is_dir(),'physical owned SHM parent')
        TMP.mkdir(mode=0o700);created=True;adopt['sync_dir'](TMP.parent)
        emit(HERE/'COMMAND.json',dict(argv=sys.argv,python=sys.executable,testScript=str(ROOT/'scripts/test_bootstrap_native_ui.py'),
            expected=38,bytecodeWrites=False,temporaryDirectoryOverrideOnly=True,sourceSeal=adopt['plan']()['source']['sha256'],goldenSource='601de62226f6c663dbbea997028ccb5f122e0e26c20d9f17b5168e73bcd76085',wrapper=row(__file__)))
        emit(HERE/'INPUTS-BEFORE.json',before)
        emit(HERE/'TEMP-BEFORE.json',dict(temp_state(),freeBytes=free_space()))
        emit(HERE/'START.json',dict(pid=os.getpid(),time=time.time(),lockInode=os.fstat(lock).st_ino,freeRootBytes=free_bytes,freeShmBytes=free_shm))
        tempfile.TemporaryDirectory=OwnedTemporaryDirectory
        with (HERE/'stdout.log').open('x') as stream,contextlib.redirect_stdout(stream),contextlib.redirect_stderr(stream):
            ns=runpy.run_path(str(ROOT/'scripts/test_bootstrap_native_ui.py'),run_name='alldoc_host38')
            module=types.ModuleType('alldoc_host38');module.__dict__.update(ns)
            suite=unittest.defaultTestLoader.loadTestsFromModule(module);discovered=suite.countTestCases()
            require(discovered==38,'actual discovery must equal38')
            result=unittest.TextTestRunner(stream=stream,verbosity=2).run(suite)
            counts=dict(testsRun=result.testsRun,failures=len(result.failures),errors=len(result.errors),skipped=len(result.skipped))
            code=0 if result.wasSuccessful() and counts==dict(testsRun=38,failures=0,errors=0,skipped=0) else 1
            status='HOST38_PASS' if code==0 else 'HOST38_TEST_FAILURE'
    except BaseException as error:
        failure=type(error).__name__+': '+str(error)
    finally:
        tempfile.TemporaryDirectory=original
        try:
            state=temp_state();emit(HERE/'TEMP-AFTER.json',dict(state,samples=samples,empty=not state['entries'],freeBytes=free_space()))
            if created:
                require(state['exists'] and not state['entries'],'owned fixture residue retained')
                TMP.rmdir();adopt['sync_dir'](TMP.parent)
            else:require(not state['exists'],'foreign scratch retained')
            emit(HERE/'CLEANUP.json',dict(temp_state(),removedOwnedEmptyRoot=created,freeBytes=free_space()))
        except BaseException as error:
            closure=type(error).__name__+': '+str(error);code=1;status='HOST38_CLEANUP_FAILURE'
        match=False
        try:
            after=input_state();match=after==before
            emit(HERE/'INPUTS-AFTER.json',dict(inputs=after,matches=match))
            require(match,'host source/protected input closure differs')
        except BaseException as error:
            closure=closure or type(error).__name__+': '+str(error);code=1;status='HOST38_INPUT_CLOSURE_FAILURE'
        receipt=None
        try:
            emit(HERE/'TERMINAL.json',dict(exitCode=code,seconds=time.monotonic()-started,pid=os.getpid(),discovered=discovered))
            receipt=emit(HERE/'RESULT.json',dict(status=status,exitCode=code,discovered=discovered,counts=counts,
                firstFailure=failure,closureFailure=closure,sourceUnchanged=match,projectionMaterialized=False,
                kotlinJavaCompiler=False,jvm=False,sdk=False,native=False,git=False))
        finally:fcntl.flock(lock,fcntl.LOCK_UN);os.close(lock)
        emit(HERE/'LOCK-RELEASED.json',dict(released=True,pid=os.getpid(),result=receipt))
    return code

if __name__=='__main__':sys.exit(main())
