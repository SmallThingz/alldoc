#!/usr/bin/env python3
"""Build a bounded PDF text and contents worker, separate from Android's page renderer."""
import argparse, json, os, subprocess
from pathlib import Path
from prepare_pdf_source import prepared_pdf
from pdf_build_receipt import inputs as build_inputs, tools as build_tools, finish as finish_receipt, producer_configuration as configuration, cargo_executable
p = argparse.ArgumentParser(description=__doc__)
p.add_argument('abis', nargs='*', choices=['arm64-v8a','x86_64','host'])
p.add_argument('--ndk', default=str(Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or Path.home()/'.android/sdk')/'ndk/30.0.16248370'))
p.add_argument('--jobs',type=int,default=None)
p.add_argument('--work-dir', type=Path,
               help='Existing absolute build directory for temporary sources and Cargo target output')
p.add_argument('--offline', action='store_true',
               help='Require cached pinned source archives and Cargo dependencies; do not download')
p.add_argument('--cold-phase-trace', action='store_true',
               help='Build the private offline arm64 PDF timing worker')
a=p.parse_args()
if a.jobs is not None and a.jobs <= 0: p.error('jobs must be positive')
if a.cold_phase_trace and a.abis != ['arm64-v8a']:
 p.error('--cold-phase-trace requires exactly arm64-v8a')
root=Path(__file__).resolve().parents[1]
if a.work_dir is not None:
 if not a.work_dir.is_absolute() or not a.work_dir.is_dir():
  p.error('--work-dir must be an existing absolute directory')
 a.work_dir = a.work_dir.resolve()
 if root.is_relative_to(a.work_dir) or (a.work_dir.is_relative_to(root) and not a.work_dir.is_relative_to(root/'build')):
  p.error('--work-dir must be outside the source tree or under its build directory')
configuration(root, os.environ)
subprocess.run(['python3', str(Path(__file__).resolve().parents[1] / 'scripts/workspace-storage.py')], check=True)
cache=Path('build/native/pdf');cache.mkdir(parents=True,exist_ok=True)
tools=Path(a.ndk)/'toolchains/llvm/prebuilt/linux-x86_64/bin'
offline = a.offline or a.cold_phase_trace or os.environ.get('CARGO_NET_OFFLINE') == 'true'
target_dir=((a.work_dir or cache)/'target').resolve()
with prepared_pdf(root, cache, offline=offline, work_dir=a.work_dir) as source:
 for abi in a.abis or ['arm64-v8a','x86_64']:
  env=os.environ.copy();env.pop('CARGO_ENCODED_RUSTFLAGS', None);env.pop('RUSTFLAGS', None)
  env['CARGO_TARGET_DIR']=str(target_dir)
  if a.work_dir is not None:
   # Cargo can place intermediate artifacts separately from final products.
   env['CARGO_BUILD_BUILD_DIR']=str(target_dir)
  command=['cargo','build','--locked','--release','--bin','allpdf','--no-default-features',
           '--manifest-path',str(source/'Cargo.toml')]
  features=['cold-phase-trace'] if a.cold_phase_trace else []
  target=None
  if offline: command+=['--offline']
  if a.cold_phase_trace: command+=['--features','cold-phase-trace']
  if a.jobs is not None: command+=['-j',str(a.jobs)]
  linker=None
  if abi=='host':
   destination=cache/'allpdf'
  else:
   target='aarch64-linux-android' if abi=='arm64-v8a' else 'x86_64-linux-android'
   linker=(tools/(target+'28-clang')).resolve()
   env['CARGO_TARGET_'+target.upper().replace('-','_')+'_LINKER']=str(linker)
   env['RUSTFLAGS']='-C link-arg=-Wl,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384'
   command+=['--target',target]
   destination=Path('app/src/main/jniLibs')/abi/'liballpdf.so'
  command+=['--message-format=json-render-diagnostics']
  before=build_inputs(root, source)
  configs=configuration(root, env)
  tool_inputs=build_tools(env, linker)
  command[0]=tool_inputs['cargo']['path']
  env['RUSTC']=tool_inputs['rustc']['path']
  if a.cold_phase_trace:
   print('PDF_DIAGNOSTIC_CARGO_ARGV ' + json.dumps(command), flush=True)
  artifact=cargo_executable(command, env, source/'Cargo.toml',
                            target_dir=env['CARGO_TARGET_DIR'], target=target, features=features)
  if build_tools(env, linker) != tool_inputs or configuration(root, env) != configs:
   raise RuntimeError('PDF selected tool versions or paths changed during compilation')
  finish_receipt(root, source, before, tool_inputs, artifact, destination, abi,
                 command, env, cache/'receipts'/(abi+'.json'), configs)
  print(f'{destination}: {destination.stat().st_size} bytes',flush=True)
