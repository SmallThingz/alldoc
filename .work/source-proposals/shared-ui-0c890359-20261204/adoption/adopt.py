#!/usr/bin/env python3
"""Exact reviewed eight-file source adoption. No Git, compiler or materialization."""
import fcntl
import gzip
import hashlib
import json
import os
from pathlib import Path
import stat
import sys
import time

ROOT = Path('/workspace/alldoc')
PACKET = ROOT/'.work/source-proposals/shared-ui-0c890359-20261204'
HERE = PACKET/'adoption'
RUN = HERE/'transaction-01'
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
SOURCE_SHA = '0aee6769242e92038eba190d7c880b6f5dedd28614c2d36588860a6954af528a'
PRIMARY = ROOT/'.work/source-proposals/r7-primary-ui-app-consumer-prep-20261204'

def require(ok, message):
    if not ok:
        raise RuntimeError(message)

def sync_dir(path):
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try: os.fsync(fd)
    finally: os.close(fd)

def chain(path):
    for p in reversed(Path(path).parents):
        require(stat.S_ISDIR(p.lstat().st_mode) and not p.is_symlink(), 'aliased parent: '+str(p))

def row(path):
    path = Path(path); chain(path)
    a = path.lstat()
    require(stat.S_ISREG(a.st_mode), 'not regular: '+str(path))
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    try:
        h = hashlib.sha256(); size = 0
        while True:
            data = os.read(fd, 262144)
            if not data: break
            size += len(data); h.update(data)
        z = os.fstat(fd)
    finally: os.close(fd)
    n = path.lstat()
    keys = ('st_dev','st_ino','st_mode','st_uid','st_gid','st_nlink','st_size','st_mtime_ns','st_ctime_ns')
    require(size == a.st_size and all(getattr(a,k)==getattr(z,k)==getattr(n,k) for k in keys), 'changed while read: '+str(path))
    return dict(path=str(path), bytes=size, sha256=h.hexdigest(), device=a.st_dev, inode=a.st_ino,
                mode=stat.S_IMODE(a.st_mode), uid=a.st_uid, gid=a.st_gid, links=a.st_nlink,
                mtimeNs=a.st_mtime_ns, ctimeNs=a.st_ctime_ns)

def verify(expected):
    actual = row(expected['path'])
    require(all(actual[k] == expected[k] for k in ('bytes','sha256')), 'pin differs: '+expected['path'])
    return actual

def absent(path):
    return not os.path.lexists(path)

def local_parents(path):
    result=[]
    for parent in Path(path).parents:
        result.append(parent)
        if parent==ROOT:return result
    raise RuntimeError('target outside project root')

def directory(path):
    chain(path); s=Path(path).lstat()
    require(stat.S_ISDIR(s.st_mode) and not Path(path).is_symlink(), 'physical directory required')
    return dict(path=str(path),device=s.st_dev,inode=s.st_ino,mode=stat.S_IMODE(s.st_mode),uid=s.st_uid,gid=s.st_gid)

def write_new(path, data, mode=0o600, uid=None, gid=None):
    chain(path)
    fd=os.open(path,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,mode)
    try:
        os.fchmod(fd,mode)
        if uid is not None: os.fchown(fd,uid,gid)
        view=memoryview(data)
        while view: view=view[os.write(fd,view):]
        os.fsync(fd)
    finally: os.close(fd)
    sync_dir(Path(path).parent)
    return row(path)

def emit(path, value):
    return write_new(path,(json.dumps(value,indent=2,sort_keys=True)+'\n').encode())

def journal(event, **data):
    payload=(json.dumps(dict(event=event,time=time.time(),**data),sort_keys=True)+'\n').encode()
    fd=os.open(RUN/'JOURNAL.jsonl',os.O_WRONLY|os.O_APPEND|os.O_NOFOLLOW)
    try:
        require(os.fstat(fd).st_nlink==1,'linked journal')
        os.write(fd,payload);os.fsync(fd)
    finally:os.close(fd)

def inputs():
    source=row(PACKET/'SOURCE-PINS.json');require(source['sha256']==SOURCE_SHA,'source seal')
    manifest=json.loads((PACKET/'SOURCE-PINS.json').read_bytes())
    council=verify(json.loads((HERE/'COMMAND.json').read_bytes())['council'])
    receipt=json.loads(Path(council['path']).read_bytes())
    require(receipt['decision']=='ACCEPT' and receipt['scope']==manifest['scope'],'exact source council')
    require(receipt['sourcePins']['sha256']==source['sha256'],'council source join')
    result=[source,council]
    for name,expected in manifest['bundle'].items():
        require(receipt['sha256'][name]==expected['sha256'],'council bundle join')
        result.append(verify(expected))
    targets=json.loads((PACKET/'TARGETS.json').read_bytes())
    require(len(targets['targets'])==8,'eight exact targets')
    for expected in json.loads((PACKET/'PREIMAGES.json').read_bytes()).values(): result.append(verify(expected))
    for expected in targets['unchangedSupport']: result.append(verify(expected))
    return result,targets

def protected():
    """Exact frozen authorities/payloads only, excluding active TEST-consumer metadata."""
    names=json.loads((ROOT/'.work/source-proposals/shared-ui-cbafb22-20261204/adoption-operation/GUARDS.json').read_bytes())['protected']
    records={str(ROOT/n):row(ROOT/n) for n in names}
    for n in ('NativeReaderPages.kt','MarkdownHistoryTextField.kt'):
        p=ROOT/'app/src/main/java/app/smallthingz/alldoc/ui'/n;records[str(p)]=row(p)
    p=ROOT/'app/src/androidTest/java/app/smallthingz/alldoc/ui/MarkdownReturnEditsRecoveryTest.kt';records[str(p)]=row(p)
    def add(expected): records[expected['path']]=verify(expected)
    for folder in (PRIMARY,):
        m=json.loads((folder/'SOURCE-PINS.json').read_bytes());records[str(folder/'SOURCE-PINS.json')]=row(folder/'SOURCE-PINS.json')
        for expected in m['bundle'].values(): add(expected)
    b=json.loads((PRIMARY/'BINDINGS.json').read_bytes());c=b['compileContinuation']
    add(c['scopedInputs']);scoped=json.loads(Path(c['scopedInputs']['path']).read_bytes())
    require(len(scoped['files'])==1492,'retained source1492')
    for expected in scoped['files']:add(expected)
    for attempt in (c,c['latestAttempt']):
        files=attempt['priorPhaseFiles'];actual=sorted(str(p) for p in Path(attempt['priorPhase']).iterdir() if p.is_file())
        require(actual==sorted(x['path'] for x in files),'prior phase membership')
        for expected in files:add(expected)
    for folder in (PRIMARY/'post-enospc-proof-20261204/execution/proof-01',Path(b['buildPhase'])):
        for p in sorted(folder.rglob('*')):
            if p.is_dir() and not p.is_symlink():continue
            require(p.is_file() and not p.is_symlink(),'frozen phase entry');records[str(p)]=row(p)
    e=json.loads((PACKET/'SOURCE-EQUIVALENCE.json').read_bytes())
    for expected in e['oldActualProducer']['artifacts'].values():add(expected)
    add(e['oldActualProducer']['sourceReceipt'])
    for expected in b['native4']:add(expected)
    proof=json.loads(Path(e['oldActualProducer']['outputProof']['path']).read_bytes())
    for key,destination in (('uiFiles',proof['uiDestination']),('appFiles',proof['appDestination'])):
        for rel,expected in proof[key].items():add(dict(expected,path=str(Path(destination)/rel)))
    for expected in e['lateBindings']['actualCache139RetirementReceipt']['receipts'].values():add(expected)
    # The old full APP output tree included authorized retired cache state; it is NOT a current guard.
    return records

def summary(records):
    return dict(files=len(records),canonicalSha256=hashlib.sha256(json.dumps(records,sort_keys=True,separators=(',',':')).encode()).hexdigest())

def main():
    require(absent(RUN),'one adoption invocation only')
    lock=os.open(LOCK,os.O_RDWR|os.O_NOFOLLOW)
    try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BlockingIOError:
        os.close(lock);print('BUSY: shared EXNB lock');return 75
    installed=[];made=[];first=None;status='FAILED';before=None;input_before=None;code=1
    RUN.mkdir(mode=0o700);sync_dir(HERE);write_new(RUN/'JOURNAL.jsonl',b'')
    start=time.monotonic();initial={};parents={};post={}
    try:
        require(os.fstat(lock).st_ino==LOCK.lstat().st_ino,'lock identity')
        input_before,t=inputs();before=protected()
        targets=t['targets'];ordered=sorted(targets,key=lambda x:x['target']=='third_party/native-ui/source.json')
        capacity=os.statvfs(ROOT);free=capacity.f_bavail*capacity.f_frsize
        estimated=sum(x['after']['bytes'] for x in targets)+len(json.dumps(before).encode())+len(json.dumps(input_before).encode())+65536
        require(free>estimated,'insufficient observed Root space for scoped stage/receipts')
        stage=RUN/'staged';stage.mkdir(mode=0o700);sync_dir(RUN)
        for item in targets:
            p=ROOT/item['target']
            for parent in local_parents(p):
                if os.path.lexists(parent):directory(parent)
            expected=item['canonicalBefore']
            if expected.get('absent'):require(absent(p),'new target must be absent');initial[item['target']]=None
            else:
                a=verify(expected);require(a['links']==1,'canonical single link')
                physical=item['canonicalPhysicalBefore']
                require(all(a[k]==physical[k] for k in ('device','inode','mode','mtimeNs','links')),'canonical physical guard')
                initial[item['target']]=a
            for parent in local_parents(p):
                if parent.exists():parents[str(parent)]=directory(parent)
            storage=item['storage']
            if 'candidate' in storage:verify(storage['candidate']);data=Path(storage['candidate']['path']).read_bytes()
            else:
                verify(storage['artifact'])
                with gzip.open(storage['artifact']['path'],'rb') as f:data=f.read(storage['maximumDecodedBytes']+1)
                require(len(data)<=storage['maximumDecodedBytes'],'bounded decoded data')
            require(len(data)==item['after']['bytes'] and hashlib.sha256(data).hexdigest()==item['after']['sha256'],'decoded postimage')
            old=initial[item['target']];owner=old or directory(next(p2 for p2 in p.parents if p2.exists()))
            write_new(stage/str(targets.index(item)),data,item['installMode'],owner['uid'],owner['gid'])
        needed=sum(x['after']['bytes'] for x in targets)
        emit(RUN/'START.json',dict(argv=sys.argv,pid=os.getpid(),command=row(HERE/'COMMAND.json'),sourceSeal=SOURCE_SHA,
            sourceCouncil=row(PACKET/'review/COUNCIL-MAXWELL.json'),time=time.time(),lockInode=os.fstat(lock).st_ino,
            transaction='Exclusive cooperating source window; per-file atomic replacement, not global filesystem atomicity',stagedBytes=needed))
        emit(RUN/'GUARDS-BEFORE.json',dict(protectedSummary=summary(before),protected=before,inputs=input_before,targets=initial,parents=parents))
        emit(RUN/'READY.json',dict(targets=8,sourcePinLast=True,stage=str(stage)))
        for item in ordered:
            name=item['target'];p=ROOT/name
            for parent in reversed(local_parents(p)):
                if str(parent) in parents:require(directory(parent)==parents[str(parent)],'parent changed')
                elif not parent.exists():
                    parent.mkdir(mode=0o755);sync_dir(parent.parent);made.append(directory(parent));parents[str(parent)]=made[-1]
                else:require(any(x['path']==str(parent) and x==directory(parent) for x in made),'unowned new parent')
            old=initial[name]
            require(row(p)==old if old else absent(p),'target changed before install')
            journal('INSTALL_INTENT',target=name,preimage=old)
            os.replace(stage/str(targets.index(item)),p);sync_dir(p.parent)
            actual=row(p);post[name]=actual;installed.append(name)
            require(all(actual[k]==item['after'][k] for k in ('bytes','sha256')) and actual['mode']==item['installMode'] and actual['links']==1,'installed postimage')
            if old:require(actual['inode']!=old['inode'] and (actual['uid'],actual['gid'])==(old['uid'],old['gid']),'new inode/owner')
            journal('INSTALLED',target=name,postimage=actual)
        after_inputs,_=inputs();require(after_inputs==input_before,'immutable input bookend')
        for name,expected in post.items():require(row(ROOT/name)==expected,'final exact eight identity')
        status='ADOPTED_EXACT_8_SOURCE_FILES';code=0
    except BaseException as error:
        first=type(error).__name__+': '+str(error)
        for name in reversed(installed):
            try:
                p=ROOT/name;require(row(p)==post[name],'refuse foreign rollback target')
                old=initial[name]
                if old:
                    item=next(x for x in targets if x['target']==name);verify(item['before'])
                    temp=RUN/('restore-'+str(targets.index(item)))
                    write_new(temp,Path(item['before']['path']).read_bytes(),old['mode'],old['uid'],old['gid'])
                    os.replace(temp,p);sync_dir(p.parent)
                else:p.unlink();sync_dir(p.parent)
                journal('OWNED_ROLLBACK',target=name)
            except BaseException as rollback:journal('ROLLBACK_REFUSED_OR_FAILED',target=name,error=str(rollback))
        for d in reversed(made):
            try:
                p=Path(d['path']);require(directory(p)==d,'new parent changed');p.rmdir();sync_dir(p.parent)
            except BaseException as error:journal('DIRECTORY_RETAINED',path=d['path'],error=str(error))
    finally:
        after=None;closure=None
        try:
            after=protected();require(before is not None and after==before,'protected bookend differs')
            emit(RUN/'GUARDS-AFTER.json',dict(matches=True,protectedSummary=summary(after)))
        except BaseException as error:
            closure=type(error).__name__+': '+str(error);status='FAILED_FINAL_PROTECTED_BOOKEND';code=1
            emit(RUN/'GUARDS-AFTER.json',dict(matches=False,error=closure,protectedSummary=summary(after) if after else None))
        emit(RUN/'TERMINAL.json',dict(exitCode=code,seconds=time.monotonic()-start,pid=os.getpid()))
        result=emit(RUN/'RESULT.json',dict(status=status,exitCode=code,firstFailure=first,closureFailure=closure,
            installed=post,sourcePin='a80df69bfdb7c40b1d75e9fe812f82d7a7af731093b162d4c6dd726d263ef8c0',
            notices='a51ef62c933ef4503046e5ed2784aafdb03d7424558e0253d9e65fa0b9b4f501',
            projection='5d48c5ad9122ad2788c054028821be194c7aa08a',globalMap='99eaddf42959d08ce61c5823acf3bb98c4e608041d8ceec41ab4a933c70d7304',
            oldProducer='cbaf/072c/e23/APP9aac unchanged; Gradle1/originalclosureUNKNOWN; no0c compiled producer',materialized=False,compiler=False))
        fcntl.flock(lock,fcntl.LOCK_UN);os.close(lock)
        emit(RUN/'LOCK-RELEASED.json',dict(released=True,pid=os.getpid(),result=result))
    return code

if __name__=='__main__':sys.exit(main())
