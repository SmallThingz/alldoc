"""Ordinary, single historical TEST137 root. Definitions are inert until explicitly called."""
import argparse
import fcntl
import gzip
import hashlib
import io
import json
import os
import stat
import sys
import tarfile
import types
from pathlib import Path

S = Path(__file__).absolute().parent
B = Path('/dev/shm/alldoc-control8a-build-c64cc5a')
LOCK = Path('/dev/shm/alldoc-prod-combined-debug-build.lock')
TARGET = B/'source-proposals/post-ui71-save-route-full-test-compile-20261205/successor-02-reader-control-label-closure-20261205/full-test-actual-02/classes'
SCOPE = 'historical-test137-ordinary-lossless-custody'


def exact(row):
    path=Path(row['path'])
    if path.resolve(strict=True)!=path:raise ValueError('Physical Source/record required')
    fd=os.open(path,os.O_RDONLY|os.O_NOFOLLOW)
    try:
        before=os.fstat(fd)
        with os.fdopen(os.dup(fd),'rb') as f:data=f.read()
        after=os.fstat(fd);named=path.lstat()
        keys=('st_dev','st_ino','st_size','st_mtime_ns','st_ctime_ns')
        if not stat.S_ISREG(before.st_mode) or any(getattr(before,k)!=getattr(after,k) or getattr(before,k)!=getattr(named,k) for k in keys):raise ValueError('Record changed')
        if len(data)!=row['bytes'] or hashlib.sha256(data).hexdigest()!=row['sha256']:raise ValueError('Record SHA differs')
        return data
    finally:os.close(fd)


def local_pin(path):
    data=Path(path).read_bytes();row=dict(path=str(Path(path).absolute()),bytes=len(data),sha256=hashlib.sha256(data).hexdigest())
    exact(row);return row


def definitions(row):
    module=types.ModuleType('test137_codec');module.__file__=row['path']
    exec(compile(exact(row),row['path'],'exec'),module.__dict__)
    return module


class DigestSink:
    def __init__(self,output=None,expected=None):self.output=output;self.expected=expected;self.size=0;self.digest=hashlib.sha256()
    def write(self,data):
        if self.expected is not None and self.size+len(data)>self.expected['bytes']:raise ValueError('Measured encoding size changed; KEEP raw/partial')
        if self.output is not None and self.output.write(data)!=len(data):raise OSError('Short keeper write')
        self.size+=len(data);self.digest.update(data);return len(data)
    def flush(self):
        if self.output is not None:self.output.flush()
    def result(self):
        value=dict(bytes=self.size,sha256=self.digest.hexdigest())
        if self.expected is not None and value!=self.expected:raise ValueError('Counted encoding identity changed')
        return value


def encode(r,manifest,sink):
    raw=r.encoded(manifest)
    with gzip.GzipFile(filename='',mode='wb',fileobj=sink,compresslevel=6,mtime=0) as gz:
        with tarfile.open(fileobj=gz,mode='w|',format=tarfile.PAX_FORMAT) as archive:
            archive.addfile(r.header('MANIFEST.json',len(raw)),io.BytesIO(raw))
            for row in manifest['files']:
                fd=r.raw_fd(row);h=hashlib.sha256();n=0
                class Reader:
                    def read(self,size):
                        nonlocal n
                        data=os.read(fd,size);h.update(data);n+=len(data);return data
                try:
                    archive.addfile(r.header(row['archiveName'],row['bytes']),Reader())
                    r.need(not os.read(fd,1) and (n,h.hexdigest())==(row['bytes'],row['sha256']),'Count/write original EOF/SHA')
                    r.need(r.gen(os.fstat(fd))==r.gen(Path(row['path']).lstat())==row['generation'],'Raw changed during stream')
                finally:os.close(fd)
    sink.flush();return sink.result()


def room(path,size,floor):
    v=os.statvfs(path);rounded=((size+v.f_frsize-1)//v.f_frsize)*v.f_frsize
    if v.f_bavail*v.f_frsize-rounded<floor:raise OSError('Measured write does not fit actual free space/floor')
    return rounded


def lock_check(fd):
    for st in [os.fstat(fd),LOCK.lstat()]:
        if not stat.S_ISREG(st.st_mode) or (st.st_dev,st.st_ino,st.st_uid,st.st_gid,st.st_nlink)!=(26,952175,1000,1000,1):raise ValueError('Named physical lock differs')


def selected(r,cfg):
    item=cfg['selected'];proof=r.read(item['result']);out=proof['output']['files']
    r.need(item['classesRoot']==str(TARGET) and item['count']==669 and item['result']['sha256']=='7a5557881f4a71cf1d51f980e0fd3e08175fc3cdfb597bd579c58ac071da4c6c','Only old TEST137')
    r.need(len(out)==669 and proof['guardsMatch'] and proof['errors']==[],'Original exact669 proof')
    files=[]
    for name,row in sorted(out.items()):
        r.safe(name);r.need(row['path']==str(TARGET/name),'Exact member map path')
        files.append(dict(role='TEST137',name=name,archiveName='TEST137/'+name,**row))
    return files


def snapshot(r,cfg):
    files=selected(r,cfg);dirs=[];found=[];ids=set()
    r.need(TARGET.resolve(strict=True)==TARGET,'Physical selected root')
    def walk(path):
        st=path.lstat();r.need(st.st_uid==st.st_gid==1000,'Selected owner')
        if stat.S_ISDIR(st.st_mode):
            # Save access time BEFORE our own listing, rather than calling rglob first.
            dirs.append(dict(path=str(path),generation=r.gen(st),atimeNs=st.st_atime_ns))
            with os.scandir(path) as entries:names=sorted(x.name for x in entries)
            for name in names:walk(path/name)
        else:r.need(stat.S_ISREG(st.st_mode),'Selected alias');found.append(str(path))
    walk(TARGET)
    r.need(set(found)=={x['path'] for x in files},'Exact669 membership')
    for row in files:
        st=Path(row['path']).lstat();key=(st.st_dev,st.st_ino)
        r.need(st.st_nlink==1 and st.st_size==row['bytes'] and key not in ids,'Singlelink unique selected leaf')
        ids.add(key);row.update(generation=r.gen(st),atimeNs=st.st_atime_ns)
    return dict(kind='ORDINARY_TEST137_MANIFEST',files=files,directories=dirs,member_maps=[{k:cfg['selected'][k] for k in ['result','pointer','classesRoot','count']}])


def current_state(r,cfg,manifest):
    # Fresh named frozen/current memberships, not an unused compiler wrapper or accounting authority.
    paths=[x['pin']['path'] for x in r.read(cfg['frozenPathset'])['pins']]
    for pin in cfg['lastReaderClosures']:
        value=r.read(pin)
        r.need(value['actualToolExitCode']==0 and value['released'] and value['fdClosed']
               and value['originalExecution']['bothProcessesAbsent'],'Existing ordinary compiler original closure')
    old=r.read(cfg['selected']['collection'])
    r.need(old['actualToolExitCode']==old['compilerExitCode']==0 and old['guardsMatch'],'Original TEST137 reader closure')
    for pin in cfg['currentClassResults']:
        value=r.read(pin);r.need(value['compilerExitCode']==0 and value['errors']==[],'Current producer proof')
        paths.extend(x['path'] for x in value['output']['files'].values())
    paths.append(cfg['programme']['raw']['path'])
    selected_paths={x['path'] for x in manifest['files']};selected_ids=set()
    for name in selected_paths:
        if os.path.lexists(name):
            st=Path(name).lstat();selected_ids.add((st.st_dev,st.st_ino))
    rows=[]
    for name in sorted(set(paths)):
        path=Path(name);st=path.lstat()
        r.need(name not in selected_paths and (st.st_dev,st.st_ino) not in selected_ids,'Current/frozen intersection')
        rows.append([name,r.gen(st)])
    return hashlib.sha256(r.encoded(rows)).hexdigest()


def visible_readers(r):
    hits=[];unreadable=0
    for proc in Path('/proc').iterdir():
        if not proc.name.isdigit() or int(proc.name)==os.getpid():continue
        try:
            if proc.stat().st_uid!=os.getuid():continue
            names=[os.readlink(proc/'cwd')]
            for fd in (proc/'fd').iterdir():
                try:names.append(os.readlink(fd))
                except FileNotFoundError:pass
            for line in (proc/'maps').read_text().splitlines():
                parts=line.split(None,5)
                if len(parts)==6:names.append(parts[5])
            for name in names:
                name=name.removesuffix(' (deleted)')
                if name==str(TARGET) or name.startswith(str(TARGET)+'/'):hits.append([int(proc.name),name])
        except (FileNotFoundError,ProcessLookupError):pass
        except PermissionError:unreadable+=1
    r.need(not hits,'Selected current reader still present')
    return dict(selectedVisibleReaders=hits,unreadableOwnProcessRows=unreadable,scope='selected paths only; not global absence')


def closed(r,pin,mode):
    life=r.read(pin);v=r.read(life['result']);t=r.read(life['terminal']);u=r.read(life['release'])
    r.need(v['mode']==t['mode']==u['mode']==mode and v['status']=='CLOSED0' and v['errors']==[]
           and t['exitCode']==0 and t['result']==life['result'] and u['result']==life['result']
           and u['terminal']==life['terminal'] and u['released'] and u['fdClosed'] and u['errors']==[]
           and v['pid']==t['pid']==u['pid'],'Closed original local records')
    expected=dict(pid=v['pid'],exitCode=0,mode=mode,result=life['result'],terminal=life['terminal'],release=life['release'])
    outside=r.read(life['collection']);r.need(set(life['mapping'])==set(expected),'Actual outside collection mapping')
    for key,value in expected.items():r.need(r.pointer(outside,life['mapping'][key])==value,'Original collection mismatch')
    return v


def main():
    parser=argparse.ArgumentParser();parser.add_argument('mode',choices=['COUNT','CUSTODY','RETIRE','RESTORE'])
    for name in ['source-sha256','council','council-sha256']:parser.add_argument('--'+name,required=True)
    parser.add_argument('--prior');parser.add_argument('--keeper-parent')
    parser.add_argument('--root-floor',type=int,required=True);parser.add_argument('--shm-floor',type=int,required=True)
    args=parser.parse_args();source=local_pin(S/'PINS.json')
    if source['sha256']!=args.source_sha256 or not sys.dont_write_bytecode:raise ValueError('Exact Source and Python -B')
    seal=json.loads(exact(source))
    for row in seal['files']:exact(row)
    council=local_pin(args.council);c=json.loads(exact(council))
    if council['sha256']!=args.council_sha256 or c['decision'] not in ['ACCEPT','ACCEPT_SOURCE_ONLY'] or c['scope']!=SCOPE or c['findings'] or c['sourceManifest']!=source:raise ValueError('Exact Source council')
    cfg=json.loads(exact(next(x for x in seal['files'] if x['path']==str(S/'INPUTS.json'))));r=definitions(cfg['codec'])
    codec_seal=r.read(cfg['codecSource']);codec_council=r.read(cfg['codecCouncil']);old_controls=r.read(cfg['codecControls'])
    r.need(cfg['codec'] in codec_seal['files'] and codec_council['sourceManifest']==cfg['codecSource']
           and codec_council['decision'] in ['ACCEPT','ACCEPT_SOURCE_ONLY'] and not codec_council['findings']
           and old_controls['sourceSeal']==cfg['codecSource'] and old_controls['controlsRun']==old_controls['passed']==22
           and old_controls['actualToolExitCode']==0 and old_controls['released'] and old_controls['fdClosed'],'Existing corrected codec provenance, no replay')
    authorities=seal['files']+[source,council,cfg['codec'],cfg['frozenPathset']]+cfg['currentClassResults']+cfg['lastReaderClosures']
    authorities+=list(cfg['selected']['originalRecords'].values())+[cfg['selected']['collection'],cfg['programme']['result'],cfg['programme']['closure'],cfg['codecSource'],cfg['codecCouncil'],cfg['codecControls']]
    authorities+=[x['result'] for x in cfg['allHistoricalMaps']]
    def authentic():
        for row in authorities:exact(row)
    mode=args.mode;phase=Path(cfg['phaseRoot'])/(mode.lower()+'-01');owned=False;held=False;keeperfd=None;manifestfd=None;error=None;failures=[];detail={};removed=[];created=[]
    fd=os.open(LOCK,os.O_RDONLY|os.O_NOFOLLOW);result_pin=None;terminal_pin=None;release_pin=None
    def emit(name,value):
        payload=r.encoded(value);room(B,len(payload),args.shm_floor);return r.emit(phase/name,value)
    def progress(name,index):
        out=os.open(phase/name,os.O_WRONLY|os.O_CREAT|os.O_APPEND|os.O_NOFOLLOW,0o600)
        try:
            data=(str(index)+'\n').encode();r.need(os.write(out,data)==len(data),'Progress short write');os.fsync(out)
        finally:os.close(out)
    try:
        lock_check(fd);fcntl.flock(fd,fcntl.LOCK_EX|fcntl.LOCK_NB);held=True;lock_check(fd);authentic()
        r.need(min(args.root_floor,args.shm_floor)>=0,'Real floor values, no negative free credit')
        root=Path(cfg['phaseRoot']);r.need(root.resolve(strict=False)==root,'Physical phase parent')
        root.mkdir(mode=0o700,exist_ok=True);phase.mkdir(mode=0o700);owned=True;r.syncdir(root)
        if mode=='COUNT':manifest=snapshot(r,cfg)
        else:
            r.need(args.prior is not None,'Collected original predecessor required')
            prior_pin=local_pin(args.prior);authorities.append(prior_pin)
            prior=closed(r,prior_pin,dict(CUSTODY='COUNT',RETIRE='CUSTODY',RESTORE='RETIRE')[mode])
            r.need(prior['source']==source,'Same ordinary Source')
            manifest=r.read(prior['manifest']);detail=dict(manifest=prior['manifest']);authorities.append(prior['manifest'])
            manifestfd=os.open(prior['manifest']['path'],os.O_RDONLY|os.O_NOFOLLOW);manifestgen=r.gen(os.fstat(manifestfd))
            r.keeper_check(manifestfd,prior['manifest'],manifestgen)
            r.need(r.fd_hash(manifestfd)==(prior['manifest']['bytes'],prior['manifest']['sha256']),'Held manifest original')
            r.need([{k:x[k] for k in ['role','name','archiveName','path','bytes','sha256']} for x in manifest['files']]==selected(r,cfg),'Exact immutable669 map')
        before=current_state(r,cfg,manifest);use=visible_readers(r)
        authentic();epoch={row['path']:r.gen(Path(row['path']).lstat()) for row in authorities}
        def source_names():
            for row in authorities:r.need(r.gen(Path(row['path']).lstat())==epoch[row['path']],'Frozen Source/record generation')
            if manifestfd is not None:r.keeper_check(manifestfd,detail['manifest'],manifestgen)
        emit('START.json',dict(mode=mode,pid=os.getpid(),source=source,council=council,use=use,lastReaders=cfg['lastReaderClosures'],programmeRole='KEEP_FUTURE_TEST_D8',freshProtection=before))
        if mode=='COUNT':
            manifest_pin=emit('MANIFEST.json',manifest)
            measured=encode(r,manifest,DigestSink())
            r.tree_state(manifest,False)
            detail=dict(manifest=manifest_pin,measured=measured,archiveCreated=False,rawKept=True)
        elif mode=='CUSTODY':
            parent=Path(args.keeper_parent or '');r.need(str(parent) in cfg['keeperParents'],'Placement only in owned project Root or B')
            for row in manifest['directories']:r.need(r.gen(Path(row['path']).lstat())==row['generation'],'Counted directory generation changed')
            # Exact compressed size is now known. Fund this file and actual small records, no raw-credit.
            base=parent.parent;floor=args.shm_floor if str(parent).startswith(str(B)+'/') else args.root_floor
            room(base,prior['measured']['bytes']+os.statvfs(base).f_frsize,floor)
            parent.mkdir(mode=0o700);r.syncdir(base);room(parent,prior['measured']['bytes'],floor)
            archive_path=parent/'test137.tar.gz';outfd=os.open(archive_path,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600)
            detail['unqualifiedKeeper']=str(archive_path)
            try:
                with os.fdopen(outfd,'wb',closefd=False) as out:measured=encode(r,manifest,DigestSink(out,prior['measured']));os.fsync(outfd)
            finally:os.close(outfd)
            r.syncdir(parent);archive=r.pin(archive_path);keeperfd=os.open(archive_path,os.O_RDONLY|os.O_NOFOLLOW);keepergen=r.gen(os.fstat(keeperfd))
            r.verify_archive(archive,manifest,r.compare_raw,keeperfd);r.tree_state(manifest,False)
            detail.update(archive=archive,measured=measured,rawKept=True,qualified=True,keeperRole='ROOT_FSYNC_REOPEN_VERIFIED' if archive_path.stat().st_dev==Path('/workspace/alldoc').stat().st_dev else 'PROJECT_SHM_VOLATILE_NO_REBOOT_CLAIM')
        else:
            archive=prior['archive'];detail.update(archive=archive,keeperRole=prior['keeperRole'])
            keeperfd=os.open(archive['path'],os.O_RDONLY|os.O_NOFOLLOW);keepergen=r.gen(os.fstat(keeperfd))
            r.verify_archive(archive,manifest,r.compare_raw if mode=='RETIRE' else None,keeperfd)
            r.tree_state(manifest,mode=='RESTORE')
            if mode=='RETIRE':
                for row in manifest['directories']:r.need(r.gen(Path(row['path']).lstat())==row['generation'],'Original directory generation before first unlink')
            intent=emit('INTENT.json',dict(mode=mode,source=source,council=council,prior=prior_pin,archive=archive,manifest=detail['manifest'],legacyWholeRestoreRequired=True))
            r.read(intent);authentic();lock_check(fd);visible_readers(r)
            if mode=='RETIRE':
                def one(row,blocks,kfd,kgen):
                    with r.raw_parent_fds(row) as (raw,parentfd):
                        h=hashlib.sha256();n=0
                        for data in blocks:
                            got=os.read(raw,len(data));r.need(got==data,'Last whole raw-byte comparison');h.update(got);n+=len(got)
                        r.need(not os.read(raw,1) and (n,h.hexdigest())==(row['bytes'],row['sha256']),'Last raw EOF/SHA')
                        lock_check(fd);source_names();r.keeper_check(kfd,archive,kgen)
                        parent=Path(row['path']).parent;r.need((os.fstat(parentfd).st_dev,os.fstat(parentfd).st_ino)==(parent.stat().st_dev,parent.stat().st_ino),'Parent CAS')
                        r.need(r.gen(os.fstat(raw))==r.gen(os.stat(Path(row['path']).name,dir_fd=parentfd,follow_symlinks=False))==row['generation'],'Final held raw/name CAS')
                        os.unlink(Path(row['path']).name,dir_fd=parentfd);removed.append(len(removed));progress('REMOVED.jsonl',removed[-1]);os.fsync(parentfd)
                r.verify_archive(archive,manifest,one,keeperfd);r.tree_state(manifest,True)
                detail.update(removed=len(removed),rawAbsent=True,legacyWholeRestoreRequired=True)
            else:
                # No raw deletion has financed this restore; raw allocation and all records must fit first.
                needed=sum(((x['bytes']+4095)//4096)*4096 for x in manifest['files']);room(B,needed,args.shm_floor)
                def one(row,blocks,kfd,kgen):
                    r.keeper_check(kfd,archive,kgen);lock_check(fd);source_names()
                    parent=Path(row['path']).parent;r.need(parent.resolve(strict=True)==parent,'Physical restore parent')
                    parentfd=os.open(parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW);out=None
                    try:
                        r.need((os.fstat(parentfd).st_dev,os.fstat(parentfd).st_ino)==(parent.stat().st_dev,parent.stat().st_ino),'Restore parent CAS')
                        out=os.open(Path(row['path']).name,os.O_RDWR|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600,dir_fd=parentfd);created.append(len(created))
                        progress('CREATED.jsonl',created[-1])
                        with os.fdopen(out,'wb',closefd=False) as f:
                            for data in blocks:f.write(data)
                            f.flush()
                        r.need(r.fd_hash(out)==(row['bytes'],row['sha256']),'Restored full readback');os.fchmod(out,row['generation'][7])
                        r.need(r.gen(os.fstat(out))==r.gen(os.stat(Path(row['path']).name,dir_fd=parentfd,follow_symlinks=False)),'Restored FD/name CAS');os.fsync(out)
                    finally:
                        try:
                            if out is not None:os.close(out)
                        finally:
                            try:os.fsync(parentfd)
                            finally:os.close(parentfd)
                r.verify_archive(archive,manifest,one,keeperfd);r.finish_restore(manifest)
                detail.update(restored=len(created),newInodes=True,rawAbsent=False)
        authentic();lock_check(fd);r.need(current_state(r,cfg,manifest)==before,'Current/frozen closure changed')
        if keeperfd is not None:r.keeper_check(keeperfd,detail['archive'],keepergen);r.verify(detail['archive'])
    except BaseException as exc:error=type(exc).__name__+': '+str(exc)
    finally:
        if held:
            try:
                authentic();lock_check(fd)
                if 'before' in locals():r.need(current_state(r,cfg,manifest)==before,'Closure current/frozen changed')
                if manifestfd is not None:r.keeper_check(manifestfd,detail['manifest'],manifestgen)
                if keeperfd is not None:r.keeper_check(keeperfd,detail['archive'],keepergen);r.verify(detail['archive'])
            except BaseException as exc:error=error or str(exc);failures.append('closure: '+str(exc))
        if owned:
            try:result_pin=emit('RESULT.json',dict(mode=mode,pid=os.getpid(),source=source,status='CLOSED0' if not error else 'FAILED',externalExitNotInferred=True,errors=[] if not error else [error],removedIndices=removed,createdIndices=created,**detail))
            except BaseException as exc:failures.append('result: '+str(exc))
            try:terminal_pin=emit('TERMINAL.json',dict(mode=mode,pid=os.getpid(),exitCode=0 if not error and not failures else 1,result=result_pin))
            except BaseException as exc:failures.append('terminal: '+str(exc))
        for ownedfd in [keeperfd,manifestfd]:
            if ownedfd is not None:
                try:os.close(ownedfd)
                except BaseException as exc:failures.append('owned-fd-close: '+str(exc))
        released=not held;fd_closed=False
        try:
            if held:fcntl.flock(fd,fcntl.LOCK_UN);released=True
        except BaseException as exc:failures.append('unlock: '+str(exc))
        finally:
            try:os.close(fd);fd_closed=True
            except BaseException as exc:failures.append('lock-close: '+str(exc))
        if owned:
            try:release_pin=emit('LOCK-RELEASED.json',dict(mode=mode,pid=os.getpid(),released=released,fdClosed=fd_closed,result=result_pin,terminal=terminal_pin,errors=[] if not error and not failures else ['FAILED: preserve raw/partials/keepers']))
            except BaseException as exc:failures.append('release: '+str(exc))
    ok=not error and not failures and all([result_pin,terminal_pin,release_pin])
    print(json.dumps(dict(mode=mode,pid=os.getpid(),exitCode=0 if ok else 1,result=result_pin,terminal=terminal_pin,release=release_pin,error=error,closureErrors=failures,removed=len(removed),created=len(created))))
    return 0 if ok else 1


if __name__=='__main__':raise SystemExit(main())
