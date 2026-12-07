#!/usr/bin/env python3
"""Build a bounded PDF text and contents worker, separate from Android's page renderer."""
import argparse, json, os, shutil, subprocess
from pathlib import Path
from verify_elf import verify_elf
from prepare_pdf_source import prepared_pdf
p = argparse.ArgumentParser(description=__doc__)
p.add_argument('abis', nargs='*', choices=['arm64-v8a','x86_64','host'])
p.add_argument('--ndk', default=str(Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or Path.home()/'.android/sdk')/'ndk/30.0.16248370'))
p.add_argument('--jobs',type=int,default=None)
p.add_argument('--cold-phase-trace', action='store_true',
               help='Build the private offline arm64 PDF timing worker')
a=p.parse_args()
if a.jobs is not None and a.jobs <= 0: p.error('jobs must be positive')
if a.cold_phase_trace and a.abis != ['arm64-v8a']:
 p.error('--cold-phase-trace requires exactly arm64-v8a')
subprocess.run(['python3', str(Path(__file__).resolve().parents[1] / 'scripts/workspace-storage.py')], check=True)
cache=Path('build/native/pdf');cache.mkdir(parents=True,exist_ok=True)
tools=Path(a.ndk)/'toolchains/llvm/prebuilt/linux-x86_64/bin'
with prepared_pdf(Path(__file__).resolve().parents[1], cache, offline=a.cold_phase_trace) as source:
 for abi in a.abis or ['arm64-v8a','x86_64']:
  env=os.environ.copy();env.pop('CARGO_ENCODED_RUSTFLAGS', None);env.pop('RUSTFLAGS', None)
  env['CARGO_TARGET_DIR']=str((cache/'target').resolve())
  command=['cargo','build','--locked','--release','--manifest-path',str(source/'Cargo.toml')]
  if a.cold_phase_trace: command+=['--offline','--features','cold-phase-trace']
  if a.jobs is not None: command+=['-j',str(a.jobs)]
  if abi=='host':
   artifact=cache/'target/release/allpdf';destination=cache/'allpdf'
  else:
   target='aarch64-linux-android' if abi=='arm64-v8a' else 'x86_64-linux-android'
   env['CARGO_TARGET_'+target.upper().replace('-','_')+'_LINKER']=str((tools/(target+'28-clang')).resolve())
   env['RUSTFLAGS']='-C link-arg=-Wl,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384'
   command+=['--target',target]
   artifact=cache/'target'/target/'release/allpdf'
   destination=Path('app/src/main/jniLibs')/abi/'liballpdf.so'
  if a.cold_phase_trace:
   print('PDF_DIAGNOSTIC_CARGO_ARGV ' + json.dumps(command), flush=True)
  subprocess.run(command,env=env,check=True)
  destination.parent.mkdir(parents=True,exist_ok=True)
  shutil.copy2(artifact,destination)
  if abi != 'host': verify_elf(destination, abi, executable=True)
  print(f'{destination}: {destination.stat().st_size} bytes',flush=True)
