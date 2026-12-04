"""Timer-specific adapter of retained SDK/JUnit/constructor and same-certificate signing recipes."""
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import zipfile
from guard_roles import pin, read, require, verify, emit

OWNER='Lapp/smallthingz/alldoc/ui/NativeReaderPages;'
TIMER='Lapp/smallthingz/alldoc/ui/NativeReaderDetailTimer;'
PREFIX='(Landroid/content/Context;Lapp/smallthingz/alldoc/ui/NativeReaderPagesCallbacks;'
CONSTRUCTORS={PREFIX+')V':3,PREFIX+'Lapp/smallthingz/alldoc/ui/NativeReaderDetailTimer;)V':4}
PAIRS=[['androidx.test.runner.AndroidJUnitRunner','app.smallthingz.alldoc'],
       ['app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$Reader','app.smallthingz.alldoc'],
       ['app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$AndroidX','app.smallthingz.alldoc.test']]


def payload(path):
    with zipfile.ZipFile(path) as archive:
        names=archive.namelist();require(len(names)==len(set(names)),'Duplicate APK entries')
        return {name:hashlib.sha256(archive.read(name)).hexdigest() for name in names}


def app_api(dex,path):
    """Use maintained bounded DEX reader; require actual public API2+3 direct constructors."""
    found={};timer=False;pages=False;classes=0
    with zipfile.ZipFile(path) as archive:
        entries=archive.infolist();require(len(entries)<=dex.MAX_ZIP_ENTRIES,'APP ZIP bound')
        members=[entry for entry in entries if dex._DEX_NAME.fullmatch(entry.filename)]
        require(0<len(members)<=dex.MAX_DEX_FILES and sum(x.file_size for x in members)<=dex.MAX_TOTAL_DEX_BYTES,'APP DEX bounds')
        require('classes.dex' in {x.filename for x in members},'Missing root classes.dex')
        for entry in members:
            require(112<=entry.file_size<=dex.MAX_DEX_BYTES,'DEX member bound')
            data=archive.read(entry);require(len(data)==entry.file_size,'DEX size differs')
            d=dex._Dex(data);count=d.tables['classes'][0];classes+=count
            require(classes<=dex.MAX_CLASSES,'ClassDef bound')
            for index in range(count):
                owner,flags,_,_,_,_,offset,_=d.unpack('<8I',d.table_offset('classes',index))
                name=d.type(owner)
                if name==TIMER:
                    require(not timer and flags&dex.INTERFACE,'Duplicate/non-interface detail timer')
                    timer=True
                if name!=OWNER:continue
                require(not pages and flags&dex.PUBLIC and not flags&(dex.PRIVATE|dex.PROTECTED|dex.ABSTRACT|dex.INTERFACE) and offset>0,'Pages ClassDef differs')
                pages=True
                counts=[]
                for _ in range(4):n,offset=d.uleb(offset);counts.append(n)
                require(sum(counts[:2])<=d.tables['fields'][0] and sum(counts[2:])<=d.tables['methods'][0],'ClassData bound')
                for _ in range(2*sum(counts[:2])):_,offset=d.uleb(offset)
                method_index=0
                for position in range(counts[2]):
                    delta,offset=d.uleb(offset);access,offset=d.uleb(offset);code,offset=d.uleb(offset)
                    require(position==0 or delta>0,'Unordered direct methods');method_index+=delta
                    declared,proto,method=d.unpack('<HHI',d.table_offset('methods',method_index))
                    require(declared==owner,'Encoded constructor owner differs')
                    descriptor=d.prototype(proto)
                    if d.string(method)!='<init>' or descriptor not in CONSTRUCTORS:continue
                    require(descriptor not in found and access&dex.PUBLIC and not access&(dex.PRIVATE|dex.PROTECTED) and code>0,'Required constructor access/code differs')
                    d.bounds(code,16,data=True,alignment=4)
                    registers,incoming,_,tries,debug,size=d.unpack('<HHHHII',code)
                    require(size>0 and registers>=incoming==CONSTRUCTORS[descriptor],'Constructor incoming/code size differs')
                    d.bounds(code+16,size*2,data=True)
                    if tries:d.bounds(code+16+size*2,(size%2)*2+tries*8+1,data=True)
                    if debug:d.bounds(debug,1,data=True)
                    found[descriptor]=dict(access=access,codeOffset=code,incoming=incoming,instructionUnits=size,dex=entry.filename)
    require(set(found)==set(CONSTRUCTORS) and timer,'APP does not contain both API3-compatible constructor paths/timer')
    return dict(status='APP_DEX_TIMER_API2_AND_API3_PRESENT_NOT_RUNTIME',constructors=found,timerInterface=True)


def unsigned_metadata(b,role,path,phase,profile):
    verify(profile['focusedMetadataSource'])
    adapter=runpy.run_path(profile['focusedMetadataSource']['path'])
    evidence={};donor=adapter['load_donor'](evidence)
    dex=donor['load_helper']('dex_checks',evidence)
    legacy=donor['load_helper']('retained_native',evidence)
    legacy.check_unsigned(str(path))
    package='app.smallthingz.alldoc'+('.test' if role=='test' else '')
    aapt=str(Path(profile['sdkBuildTools'])/'aapt')
    env=dict(os.environ,JAVA_HOME=profile['javaHome'])
    badging=subprocess.check_output([aapt,'dump','badging',str(path)],env=env,text=True)
    xml=subprocess.check_output([aapt,'dump','xmltree',str(path),'AndroidManifest.xml'],env=env,text=True)
    require("package: name='"+package+"'" in badging and "sdkVersion:'28'" in badging and "targetSdkVersion:'37'" in badging,'APK package/SDK identity differs')
    report=dict(unsigned=pin(path),package=package,minSdk=28,targetSdk=37,helperInputs=evidence)
    if role=='app':
        require('application-debuggable' in badging and "versionCode='1'" in badging,'APP debug/version identity differs')
        report['appApi']=app_api(dex,path)
        with zipfile.ZipFile(path) as archive:
            expected={row['archivePath'] for row in b['jniArchiveMap']}
            require({n for n in archive.namelist() if n.endswith('.so')}==expected,'Exact APP native4 lib/ paths differ; extra/lib is not allowed')
            for row in b['jniArchiveMap']:
                data=archive.read(row['archivePath']);require(len(data)==row['bytes'] and hashlib.sha256(data).hexdigest()==row['sha256'],'APP lib/ native4 bytes differ')
    else:
        registrations=[]
        for block in re.findall(r'(?ms)^    E: instrumentation .*?(?=^    E: |\Z)',xml):
            name=re.findall(r'android:name\(0x01010003\)="([^"]+)"',block)
            target=re.findall(r'android:targetPackage\(0x01010021\)="([^"]+)"',block)
            require(len(name)==len(target)==1,'Instrumentation attributes differ');registrations.append([name[0],target[0]])
        require(registrations==PAIRS,'Exact instrumentation name/target pairs differ')
        selectors={'app.smallthingz.alldoc.ui.NativeReaderDetailTimerTest#'+name for name in b['testMethods']}
        junit,junit_sha=adapter['load_junit_inventory'](donor,dex,evidence)
        with Path(path).open('rb') as stream:
            annotations=junit(stream,selectors);stream.seek(0)
            selected=dex.inspect_apk(stream,['app.smallthingz.alldoc.ui.NativeReaderDetailTimerTest'],sorted(selectors))
        require(annotations['status']=='PASS' and annotations['runtimeAnnotationCounts'].get('Test')==10 and
                set(annotations['annotatedTests'])==selectors and not any(annotations[key] for key in
                ('methodFailures','classFailures','missingRequiredTests')),'Exact10 JUnit inventory/signatures differ')
        with zipfile.ZipFile(path) as archive:
            require(not any(n.startswith('lib/') or n.endswith('.so') for n in archive.namelist()),'TEST native payload not allowed')
            service='META-INF/services/androidx.test.internal.platform.app.ActivityInvoker'
            require(archive.read(service)==Path(b['testService']['path']).read_bytes(),'Owned ActivityInvoker provider differs')
        report.update(instrumentation=registrations,junit=annotations,selectedMethods=selected['selectors'],junitHelperSha256=junit_sha)
    emit(phase,role+'-BADGING.json',dict(text=badging))
    emit(phase,role+'-MANIFEST.json',dict(text=xml))
    return emit(phase,role+'-UNSIGNED-METADATA.json',report)


def process(b,arm_name,frozen,phase):
    profile=read(b['signingProfile']);verify(profile['signatureHelper'])
    helpers=runpy.run_path(profile['signatureHelper']['path'])
    require(profile['expectedCertificate']==helpers['CERT'],'Signing certificate profile differs')
    arm=b['arms'][arm_name];out=Path(arm['signedDirectory']);out.mkdir(parents=True,exist_ok=False)
    require(out.resolve(strict=True)==out and out.is_relative_to('/workspace/alldoc/.work/qualification'),'Signed output must be own physical Root custody')
    env=dict(os.environ,JAVA_HOME=profile['javaHome']);env['PATH']=profile['javaHome']+'/bin:'+env.get('PATH','')
    records=[]
    for role in ['app','test']:
        unsigned=verify(frozen[role]['apk']);metadata=unsigned_metadata(b,role,Path(unsigned['path']),phase,profile)
        source_payload=payload(unsigned['path']);aligned=out/(role+'-aligned.apk');signed=out/(role+'-signed.apk')
        credentials=json.loads(Path(profile['credentialsPath']).read_text())
        secret_env=dict(env,ALLDOC_STORE_PASS=credentials['store_password'],ALLDOC_KEY_PASS=credentials['key_password'])
        try:
            sdk=Path(profile['sdkBuildTools'])
            subprocess.run([str(sdk/'zipalign'),'-P','16','4',unsigned['path'],str(aligned)],env=env,check=True)
            result=subprocess.run([str(sdk/'apksigner'),'sign','--ks',profile['keystorePath'],
                '--ks-key-alias',credentials['alias'],'--ks-pass','env:ALLDOC_STORE_PASS','--key-pass','env:ALLDOC_KEY_PASS',
                '--v1-signing-enabled','false','--v2-signing-enabled','true','--v3-signing-enabled','true',
                '--v4-signing-enabled','false','--out',str(signed),str(aligned)],env=secret_env,capture_output=True)
            require(result.returncode==0,'Signing failed; credentials/output not logged')
        finally:secret_env.clear();credentials.clear()
        for scheme,extra in [(3,[]),(2,['--min-sdk-version','24','--max-sdk-version','27'])]:
            result=subprocess.run([str(sdk/'apksigner'),'verify','--verbose','--print-certs',*extra,str(signed)],
                                  env=env,check=True,text=True,capture_output=True)
            helpers['check_signature_report'](result.stdout+result.stderr,scheme)
            with (phase/(role+'-v'+str(scheme)+'.log')).open('x') as log:log.write(result.stdout+result.stderr)
        subprocess.run([str(sdk/'zipalign'),'-c','-P','16','4',str(signed)],env=env,check=True)
        require(payload(signed)==source_payload and verify(unsigned)==unsigned,'Signed payload or unsigned input differs')
        with signed.open('rb') as stream:os.fsync(stream.fileno())
        directory_fd=os.open(out,os.O_RDONLY|os.O_DIRECTORY)
        try:os.fsync(directory_fd)
        finally:os.close(directory_fd)
        signed_pin=pin(signed);require(pin(signed)==signed_pin,'Durable signed readback differs')
        records.append(dict(role=role,source=unsigned,signed=signed_pin,metadata=metadata,
                            certificateSha256=profile['expectedCertificate'],payloadEquality=True))
    by_role={record['role']:record for record in records}
    manifest=dict(status='SIGNED_TIMER_ARM_STATIC_METADATA_RUNTIME_PENDING',arm=arm_name,
        records=records,source=b['arms'][arm_name]['source'],qualifiedClassAbi=b['classDataAbi'],
        publicUiCommit='88484a3e5e65c53e693f870ac7452d5ff2d2831c',projectionTree='0ec232da4a34e6a359d91ee00463ce04a1cef7db',
        native4=b['jniArchiveMap'],certificateSha256=profile['expectedCertificate'],runtime=False,
        currentRollbackUnchanged=True,native3Rebuilt=False)
    manifest_pin=emit(phase,'ARTIFACT-MANIFEST.json',manifest)
    install_pin=emit(phase,'INSTALL-BINDING.json',dict(status='PRIVATE_MATCHED_TIMER_PAIR_NOT_INSTALLED',
        arm=arm_name,app=by_role['app']['signed'],test=by_role['test']['signed'],manifest=manifest_pin,
        package='app.smallthingz.alldoc',testPackage='app.smallthingz.alldoc.test',instrumentation=PAIRS,
        selectors=['app.smallthingz.alldoc.ui.NativeReaderDetailTimerTest#'+name for name in b['testMethods']],
        semanticArm='candidate' if arm_name=='candidate' else 'original-policy-API3-control',
        old4aRole='rollback/compression-base-only-not-control',runtime=False))
    return dict(status='TIMER_ARM_SIGNED_STATIC_METADATA_NOT_RUNTIME',arm=arm_name,records=records,
                artifactManifest=manifest_pin,installBinding=install_pin,
                sharedTest=False,runtime=False,alignedCopiesRetained=True,durableCustody='NEW_ROOT_RAW_VERIFIED; no retirement or reference compression executed')
