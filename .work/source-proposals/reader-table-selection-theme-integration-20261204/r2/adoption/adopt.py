#!/usr/bin/env python3
"""One exact13 source cut using retained guarded source transaction primitives."""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import sys
import time

ROOT=Path('/workspace/alldoc')
HERE=ROOT/'.work/source-proposals/reader-table-selection-theme-integration-20261204/r2/adoption'
PACKET=HERE.parent
RUN=HERE/'transaction-01'
LOCK=Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
SUPPORT=ROOT/'.work/source-proposals/shared-ui-0c890359-20261204/adoption/adopt.py'
assert hashlib.sha256(SUPPORT.read_bytes()).hexdigest()=='c7a9b5a094e285542ab069cfadadb6f8a6efdd3294e908a8f2c7f5826ea25788'
s=runpy.run_path(str(SUPPORT),run_name='retained_source_transaction_primitives')
row,emit,require=s['row'],s['emit'],s['require']
write_new,sync_dir,directory=s['write_new'],s['sync_dir'],s['directory']


def verify(pin):
    a=row(pin['path'])
    require(all(a[k]==pin[k] for k in ('bytes','sha256')),'pin differs: '+pin['path'])
    return a


def state(path):
    return row(path) if os.path.lexists(path) else dict(path=str(path),absent=True)


def plan():
    p=json.loads((HERE/'ALLOWLIST.json').read_bytes())
    require(p['root']==str(ROOT) and p['lock']==str(LOCK) and len(p['targets'])==13,'scope')
    return p


def inputs():
    p=plan();source=verify(p['source']);council=verify(p['council'])
    require(source['sha256']=='b94ea108786b1b3a39e8e4fa49c32d8d2a81cd15916c9b6ef458d91b098a8212','source seal')
    require(council['sha256']=='7c1b2b2fabd61a6aa74255de7c99780dfdcc0ca5eff81a876e42d178631ceab2','source council')
    j=json.loads(Path(source['path']).read_bytes());c=json.loads(Path(council['path']).read_bytes())
    require(c['decision']=='ACCEPT' and c['sourcePins']['sha256']==source['sha256'],'council/source join')
    signed={(x['path'],x['bytes'],x['sha256']) for x in c['pinnedFiles']}
    approved={x['target']:x for x in j['changes']}
    require(set(approved)=={x['target'] for x in p['targets']} and len(approved)==13,'exact target set')
    result=[source,council,row(HERE/'ALLOWLIST.json'),verify(p['support'])]
    for item in p['targets']:
        require(all(item[k]==approved[item['target']][k] for k in ('preimage','postimage')),'target binding')
        q=item['postimage'];require((q['path'],q['bytes'],q['sha256']) in signed,'unsigned source postimage')
        result.append(verify(q))
    for q in j['artifacts']+j['constituentReferences']+j['readonlyMaintainedSupport']:
        result.append(verify(q))
    own=json.loads((HERE/'SOURCE-PINS.json').read_bytes())
    result.append(row(HERE/'SOURCE-PINS.json'))
    for q in own['bundle'].values():result.append(verify(q))
    term=verify(p['observerTerminal']);release=verify(p['observerRelease']);closed=verify(p['observerResult'])
    a=json.loads(Path(term['path']).read_bytes());b=json.loads(Path(release['path']).read_bytes());d=json.loads(Path(closed['path']).read_bytes())
    require(b['released'] is True and b['result']==p['observerResult'],'observer release/result join')
    require(a['exitCode']==d['exitCode'] and d['actualGradleTerminal']==p['observerTerminal'],'actual closed observer')
    result.extend([term,release,closed])
    return result,p


def protected():
    p=plan();out={}
    for name in p['sixExcluded']+p['gitState']:
        out[str(ROOT/name)]=state(ROOT/name)
    head=(ROOT/'.git/HEAD').read_text().strip()
    if head.startswith('ref: '):
        ref=head[5:];require(ref.startswith('refs/') and '..' not in Path(ref).parts,'HEAD ref')
        out[str(ROOT/'.git'/ref)]=state(ROOT/'.git'/ref)
    for q in p['cohortAuthorities']+p['closedObserverFiles']:out[q['path']]=verify(q)
    return out


def journal(event,**fields):
    b=(json.dumps(dict(event=event,time=time.time(),**fields),sort_keys=True)+'\n').encode()
    fd=os.open(RUN/'JOURNAL.jsonl',os.O_WRONLY|os.O_APPEND|os.O_NOFOLLOW)
    try:
        require(os.fstat(fd).st_nlink==1,'linked journal')
        v=memoryview(b)
        while v:v=v[os.write(fd,v):]
        os.fsync(fd)
    finally:os.close(fd)


def main():
    require(not os.path.lexists(RUN),'one original attempt only')
    lock=os.open(LOCK,os.O_RDWR|os.O_NOFOLLOW)
    try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BlockingIOError:
        os.close(lock);print('BUSY shared lock');return 75
    start=time.monotonic();code=1;status='FAILED';first=None;closure=[];rollback=[]
    initial={};installed={};before=None;immutable=None;result_pin=None;targets=[]
    try:
        require(os.fstat(lock).st_ino==LOCK.lstat().st_ino,'lock replaced')
        require(not os.path.lexists(ROOT/'.git/index.lock'),'concurrent Git index writer')
        RUN.mkdir(mode=0o700);sync_dir(HERE);write_new(RUN/'JOURNAL.jsonl',b'')
        immutable,p=inputs();before=protected();targets=p['targets']
        parents={}
        for item in targets:
            dest=ROOT/item['target'];require(ROOT in dest.parents,'scope escape')
            parents[str(dest.parent)]=directory(dest.parent)
            expected=item['preimage']
            if expected.get('state')=='ABSENT':
                require(not os.path.lexists(dest),'new target already exists');initial[item['target']]=None
            else:
                a=verify(expected);require(a['links']==1,'canonical source must be single-link')
                require(a['mode']==item['installMode'],'target mode changed');initial[item['target']]=a
        sv=os.statvfs(ROOT);block=sv.f_frsize
        allocated=lambda n:((n+block-1)//block)*block
        copy_budget=sum(allocated(x['postimage']['bytes']) for x in targets)+sum(allocated(x['bytes']) for x in initial.values() if x)
        metadata_budget=4*(len(json.dumps(before).encode())+len(json.dumps(immutable).encode())+len(json.dumps(initial).encode()))+65536
        needed=copy_budget+metadata_budget;free=sv.f_bavail*block
        require(free>needed,'observed Root space below scoped transaction estimate')
        (RUN/'staged').mkdir(mode=0o700);(RUN/'backups').mkdir(mode=0o700);sync_dir(RUN)
        for i,item in enumerate(targets):
            name=item['target'];old=initial[name];dest=ROOT/name
            if old:
                data=dest.read_bytes();require(row(dest)==old,'target changed during backup')
                write_new(RUN/'backups'/str(i),data,0o600)
            data=Path(item['postimage']['path']).read_bytes()
            require(len(data)==item['postimage']['bytes'] and hashlib.sha256(data).hexdigest()==item['postimage']['sha256'],'candidate changed')
            owner=old or directory(dest.parent)
            write_new(RUN/'staged'/str(i),data,item['installMode'],owner.get('uid',os.getuid()),owner.get('gid',os.getgid()))
        emit(RUN/'START.json',dict(pid=os.getpid(),time=time.time(),source=verify(p['source']),council=verify(p['council']),
            lockInode=os.fstat(lock).st_ino,sourceOnly=True,observedFreeRootBytes=free,estimatedCopyBytes=copy_budget,estimatedMetadataBytes=metadata_budget))
        emit(RUN/'GUARDS-BEFORE.json',dict(protected=before,inputs=immutable,targets=initial,parents=parents))
        emit(RUN/'READY.json',dict(targets=13,sourcePinLast=True,transaction='Per-file atomic new inode under cooperating EXNB; no global filesystem atomicity'))
        for item in sorted(targets,key=lambda x:x['target']=='third_party/native-ui/source.json'):
            name=item['target'];dest=ROOT/name;old=initial[name]
            require(directory(dest.parent)==parents[str(dest.parent)],'parent identity changed')
            require(row(dest)==old if old else not os.path.lexists(dest),'concurrent target change')
            journal('INSTALL_INTENT',target=name,preimage=old)
            os.replace(RUN/'staged'/str(targets.index(item)),dest);sync_dir(dest.parent)
            actual=row(dest);installed[name]=actual
            require(all(actual[k]==item['postimage'][k] for k in ('bytes','sha256')) and actual['mode']==item['installMode'] and actual['links']==1,'postimage mismatch')
            if old:require(actual['inode']!=old['inode'] and actual['uid']==old['uid'] and actual['gid']==old['gid'],'new inode/owner')
            journal('INSTALLED',target=name,postimage=actual)
        require(inputs()[0]==immutable,'immutable source input bookend differs')
        require(protected()==before,'excluded/index/cohort bookend differs')
        for name,q in installed.items():require(row(ROOT/name)==q,'installed identity changed')
        code=0;status='ADOPTED_EXACT_13_SOURCE_FILES'
    except BaseException as error:
        first=type(error).__name__+': '+str(error)
        for name in reversed(installed):
            try:
                dest=ROOT/name;require(row(dest)==installed[name],'foreign postimage: rollback refused')
                old=initial[name];item=next(x for x in targets if x['target']==name)
                if old:
                    data=(RUN/'backups'/str(targets.index(item))).read_bytes()
                    require(len(data)==old['bytes'] and hashlib.sha256(data).hexdigest()==old['sha256'],'backup differs')
                    temp=RUN/('restore-'+str(targets.index(item)));write_new(temp,data,old['mode'],old['uid'],old['gid'])
                    os.replace(temp,dest);sync_dir(dest.parent);restored=row(dest)
                    require(all(restored[k]==old[k] for k in ('bytes','sha256','mode','uid','gid')),'rollback content/owner differs')
                else:dest.unlink();sync_dir(dest.parent)
                rollback.append(dict(target=name,status='OWNED_ROLLBACK'));journal('OWNED_ROLLBACK',target=name)
            except BaseException as e:
                rollback.append(dict(target=name,status='REFUSED_OR_FAILED',error=str(e)));journal('ROLLBACK_REFUSED_OR_FAILED',target=name,error=str(e))
    finally:
        match=False
        try:
            after=protected();match=before is not None and after==before
            emit(RUN/'GUARDS-AFTER.json',dict(matches=match,protected=after))
            if not match:closure.append('protected bookend differs or unavailable');code=1
        except BaseException as e:closure.append(type(e).__name__+': '+str(e));code=1
        try:
            emit(RUN/'TERMINAL.json',dict(exitCode=code,pid=os.getpid(),seconds=time.monotonic()-start))
            result_pin=emit(RUN/'RESULT.json',dict(status=status if code==0 else 'FAILED_RETAINED',exitCode=code,firstFailure=first,closureFailures=closure,
                before=initial,installed=installed,rollback=rollback,protectedMatches=match,sourcePin='7d9c98ab56fa70dd59032a08f2878bfd6586c0729afc51f4f232d3b8eab4f0f1',
                projection='0fe35364d787cd7c2fff03fed11d73f0821031b7',tests=False,compiler=False,native=False,git=False))
        except BaseException as e:
            code=1;print(json.dumps(dict(receiptFailure=str(e),firstFailure=first,closureFailures=closure)))
        finally:fcntl.flock(lock,fcntl.LOCK_UN);os.close(lock)
        try:emit(RUN/'LOCK-RELEASED.json',dict(released=True,pid=os.getpid(),result=result_pin))
        except BaseException as e:code=1;print('Actual lock released; receipt failure: '+str(e))
    print(json.dumps(dict(status=status if code==0 else 'FAILED_RETAINED',exitCode=code,result=result_pin,rollback=rollback)))
    return code

if __name__=='__main__':sys.exit(main())
