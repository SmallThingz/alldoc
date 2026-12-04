#!/usr/bin/env python3
"""One exact test-golden source correction; never changes the adopted product13."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import runpy
import sys
import time
HERE=Path(__file__).resolve().parent
PACKET=HERE.parent.parent
a=runpy.run_path(str(PACKET/'adoption/adopt.py'),run_name='owned_source_primitives')
row,verify,emit,require=a['row'],a['verify'],a['emit'],a['require']
ROOT=a['ROOT'];RUN=HERE/'correction-transaction-01';TARGET=ROOT/'scripts/test_bootstrap_native_ui.py'

def main():
    p=argparse.ArgumentParser();p.add_argument('--acceptance',required=True,type=Path);p.add_argument('--acceptance-sha256',required=True);args=p.parse_args()
    require(not RUN.exists(),'one original correction only')
    src=row(HERE/'SOURCE-PINS.json');require(src['sha256']=='601de62226f6c663dbbea997028ccb5f122e0e26c20d9f17b5168e73bcd76085','correction source seal')
    source=json.loads(Path(src['path']).read_bytes());council=row(args.acceptance);require(council['sha256']==args.acceptance_sha256,'council SHA')
    c=json.loads(args.acceptance.read_bytes());require(c['decision']=='ACCEPT' and c['sourcePins']['sha256']==src['sha256'],'independent exact golden council')
    for name,q in source['bundle'].items():
        verify(q);require(c['sha256'][name]==q['sha256'],'council bundle')
    lock=os.open(a['LOCK'],os.O_RDWR|os.O_NOFOLLOW)
    try:fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    except BlockingIOError:os.close(lock);return 75
    before=None;post=None;protected=None;first=None;rollback=False;code=1;result=None;start=time.monotonic()
    try:
        RUN.mkdir(mode=0o700);a['sync_dir'](HERE)
        immutable,plan=a['inputs']();protected=a['protected']();before=verify(dict(source['preimage'],path=str(TARGET)))
        require(before['links']==1 and not (ROOT/'.git/index.lock').exists(),'exclusive regular test/index')
        original13=json.loads((PACKET/'adoption/transaction-01/RESULT.json').read_bytes())
        require(original13['status']=='ADOPTED_EXACT_13_SOURCE_FILES','adoption13 actualpass')
        for name,q in original13['installed'].items():require(row(ROOT/name)==q,'product13 changed')
        emit(RUN/'START.json',dict(pid=os.getpid(),source=src,council=council))
        emit(RUN/'GUARDS-BEFORE.json',dict(test=before,protected=protected,immutable=immutable))
        data=Path(source['postimage']['path']).read_bytes();require(hashlib.sha256(data).hexdigest()==source['postimage']['sha256'],'postimage bytes')
        require(os.statvfs(ROOT).f_bavail*os.statvfs(ROOT).f_frsize > len(data)+4*len(json.dumps(protected).encode())+65536,'scoped source/receipt space')
        a['write_new'](RUN/'post',data,before['mode'],before['uid'],before['gid'])
        require(row(TARGET)==before,'concurrent test source change')
        os.replace(RUN/'post',TARGET);a['sync_dir'](TARGET.parent);post=row(TARGET)
        require(post['sha256']==source['postimage']['sha256'] and post['inode']!=before['inode'],'exact fresh test inode')
        require(a['protected']()==protected,'six/index/cohort closure')
        for name,q in original13['installed'].items():require(row(ROOT/name)==q,'product13 closure')
        historical=[]
        for q in immutable:
            if q['path']==str(TARGET):
                saved=verify(source['preimage']);require(saved['bytes']==q['bytes'] and saved['sha256']==q['sha256'],'retained old test association')
                historical.append(dict(originalReported=q,retainedPreimage=saved))
            else:require(row(q['path'])==q,'immutable source closure')
        require(len(historical)==1,'one explicit old readonly test row')
        code=0
    except BaseException as e:
        first=type(e).__name__+': '+str(e)
        if post is not None:
            try:
                require(row(TARGET)==post,'foreign test change; refuse rollback')
                old=Path(source['preimage']['path']).read_bytes();a['write_new'](RUN/'restore',old,before['mode'],before['uid'],before['gid'])
                os.replace(RUN/'restore',TARGET);a['sync_dir'](TARGET.parent);rollback=True
            except BaseException as r:first+='; rollback refused/failed: '+str(r)
    finally:
        try:
            after=a['protected']();match=protected is not None and after==protected
            if not match:code=1
            emit(RUN/'GUARDS-AFTER.json',dict(matches=match,protected=after))
            emit(RUN/'TERMINAL.json',dict(exitCode=code,pid=os.getpid(),seconds=time.monotonic()-start))
            result=emit(RUN/'RESULT.json',dict(status='CORRECTED_EXACT_TWO_GOLDENS' if code==0 else 'FAILED_RETAINED',exitCode=code,before=before,after=post,source=src,council=council,firstFailure=first,rollback=rollback,protectedMatches=match,product13Unchanged=code==0))
        finally:fcntl.flock(lock,fcntl.LOCK_UN);os.close(lock)
        emit(RUN/'LOCK-RELEASED.json',dict(released=True,pid=os.getpid(),result=result))
    print(json.dumps(dict(exitCode=code,result=result,firstFailure=first)))
    return code
if __name__=='__main__':sys.exit(main())
