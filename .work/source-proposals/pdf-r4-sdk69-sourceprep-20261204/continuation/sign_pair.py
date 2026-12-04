import hashlib, json, os, re, runpy, subprocess, sys, zipfile
from pathlib import Path

root = Path("/workspace/alldoc")
HERE = Path(__file__).resolve().parent

BINDING_PATH = HERE / 'BINDINGS.json'
BINDING_SHA = os.environ.get('ALLDOC_SDK69_SIGN_BINDINGS_SHA256')
assert BINDING_SHA is not None and re.fullmatch(r'[0-9a-f]{64}', BINDING_SHA), 'Exact accepted SDK69 binding required'
BINDING_PIN = dict(path=str(BINDING_PATH), bytes=BINDING_PATH.stat().st_size, sha256=BINDING_SHA)


def read_pin(row):
    path = Path(row['path'])
    with path.open('rb') as stream:
        before = os.fstat(stream.fileno())
        raw = stream.read()
        after = os.fstat(stream.fileno())
    live = path.stat()
    identity = lambda st: (st.st_dev, st.st_ino, st.st_size, st.st_mtime_ns, st.st_ctime_ns)
    assert identity(before) == identity(after) == identity(live), 'Input changed during read: ' + str(path)
    assert len(raw) == row['bytes'] and hashlib.sha256(raw).hexdigest() == row['sha256'], 'Input pin differs: ' + str(path)
    return raw

bound = json.loads(read_pin(BINDING_PIN))
assert bound['scope'] == 'SDK69_MATCHING_PAIR_DIRECT_SIGN_SOURCE'
assert all(isinstance(bound.get(k), dict) for k in ('unsignedMetadata','sdkResult','sdkTerminal','sdkRelease','sdkGuards','sdkClosure','alignmentResult','alignmentRelease','selectors','sdkInspectorSource')), 'UNBOUND actual SDK69/signing inputs'
assert all(isinstance(v,dict) and v.get('path') and v.get('sha256') for v in bound['unsignedRoles'].values()), 'UNBOUND unsigned APK roles'
metadata = json.loads(read_pin(bound['unsignedMetadata']))
sdk_result = json.loads(read_pin(bound['sdkResult']))
sdk_terminal = json.loads(read_pin(bound['sdkTerminal']))
sdk_release = json.loads(read_pin(bound['sdkRelease']))
sdk_guards = json.loads(read_pin(bound['sdkGuards']))
sdk_closure = json.loads(read_pin(bound['sdkClosure']))
alignment = json.loads(read_pin(bound['alignmentResult']))
alignment_release = json.loads(read_pin(bound['alignmentRelease']))
assert metadata['status'] == sdk_result['status'] == 'PASS_UNSIGNED_PDF_R4_MATCHING69_METADATA'
assert metadata['errors'] == sdk_result['errors'] == []
assert metadata['sdk']['aapt'] == bound['toolPins']['aapt']
assert metadata['inputs'][bound['sdkInspectorSource']['path']] == bound['sdkInspectorSource']
read_pin(bound['sdkInspectorSource'])
assert sdk_result['exitCode'] == sdk_result['sdkChildExitCode'] == sdk_terminal['exitCode'] == 0
assert sdk_result['metadata'] == bound['unsignedMetadata'] and sdk_result['terminal'] == bound['sdkTerminal']
assert sdk_release['released'] is True and sdk_release['knownChildClosed'] is True and sdk_release['errors'] == []
assert sdk_release['result'] == bound['sdkResult'] and sdk_release['terminal'] == bound['sdkTerminal']
assert sdk_guards['matches'] is True and sdk_result['guardsAfter'] == bound['sdkGuards']
assert sdk_closure['metadata'] == bound['unsignedMetadata'] and sdk_closure['result'] == bound['sdkResult']
assert sdk_closure['release'] == bound['sdkRelease'] and sdk_closure['terminal'] == bound['sdkTerminal']
assert sdk_closure['unsignedRoles'] == metadata['artifacts']['unsignedRoles'] == bound['unsignedRoles']
assert set(bound['unsignedRoles']) == {'target', 'tests'}
assert metadata['source']['sourcePins'] == bound['compiledSource'] and metadata['source']['selectorManifest'] == bound['selectors']
assert metadata['selection']['selectedTotal'] == 69 and metadata['selection']['appNamespace'] == 64 and metadata['selection']['uiComponent'] == 5
assert len(metadata['selection']['ownerCounts']) == 18
compiled_source = json.loads(read_pin(bound['compiledSource']))
assert metadata['selection']['selectors'] == compiled_source['selectors'] and metadata['source']['supportProjections'] == bound['compiledSource']
assert metadata['closure']['sourceTestDeclarations'] == compiled_source['expectedOwnedTestAnnotations'] == 139
assert metadata['native']['appNative4'] == bound['expectedNative4'] and metadata['native']['testsHaveNoNativePayload'] is True
assert all(row['elf16KiB'] is True for row in bound['expectedNative4']) and len(bound['expectedNative4']) == 4
assert metadata['signing']['state'] == 'PENDING_ACTUAL_SIGNING'
assert metadata['artifacts']['signedRoles'] is None and metadata['signing']['verifiedCertificateSha256'] is None
assert bound['expectedCertificateSha256'] == metadata['signing']['expectedCertificateSha256'] == '451d06e1441fd8288e80d82b28598c36668478744db78f192c9e17ec459977fd'
assert alignment['status'] == 'PASS_ACTUAL_UNSIGNED_PAIR_ZIPALIGN_16K'
assert alignment['sdkMetadata'] == bound['unsignedMetadata'] and alignment['unsignedInputsUnchanged'] is True
assert alignment['directUnsignedToSignedEligible'] is True and alignment['alignedCopyCreated'] is False
assert alignment_release['released'] is True and alignment_release['result'] == bound['alignmentResult']
assert [row['role'] for row in alignment['rows']] == ['target', 'tests']
for row in alignment['rows']:
    assert row['input'] == bound['unsignedRoles'][row['role']] and row['exitCode'] == 0
    assert row['argv'] == [bound['toolPins']['zipalign']['path'], '-c', '-P', '16', '4', row['input']['path']]
for row in bound['toolPins'].values():
    read_pin(row)
helper_raw = read_pin(bound['helper'])
assert bound['helper']['sha256'] == 'fc4510d43f9b1cb0edde1d67ff8690134829def0005cb6907cb3b96e80babedb'
helpers = {'__name__': '_maintained_package_candidate_', '__file__': bound['helper']['path']}
exec(compile(helper_raw, bound['helper']['path'], 'exec'), helpers)
assert helpers['CERT'] == bound['expectedCertificateSha256']

sdk = Path("/workspace/android-sdk/build-tools/37.0.0")
assert len(sys.argv) == 2, "Use fixed two-role invocation"
out = Path(sys.argv[1]).absolute()
assert out == Path(bound["outputDirectory"]), "Use exact owned project output"
assert not os.path.lexists(out), "Preserve previous output; use one new signing attempt"
out.mkdir(mode=0o700, exist_ok=False)
env = dict(os.environ, JAVA_HOME="/workspace/tools/jdk21")
env["PATH"] = env["JAVA_HOME"] + "/bin:" + env.get("PATH", "")
pairs = [
    (Path(bound['unsignedRoles']['target']['path']), 'target'),
    (Path(bound['unsignedRoles']['tests']['path']), 'tests'),
]

def payload(path):
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        assert len(names) == len(set(names)), "Duplicate APK entries"
        return {n: hashlib.sha256(z.read(n)).hexdigest() for n in names}

def registrations(s):
 blocks=re.findall(r'(?ms)^    E: instrumentation .*?(?=^    E: |\Z)',s)
 rows=[]
 for b in blocks:
  n=re.findall(r'android:name\(0x01010003\)="([^"]+)"',b);t=re.findall(r'android:targetPackage\(0x01010021\)="([^"]+)"',b)
  assert len(n)==len(t)==1;rows.append((n[0],t[0]))
 return rows

expected=[('androidx.test.runner.AndroidJUnitRunner','app.smallthingz.alldoc'),('app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$Reader','app.smallthingz.alldoc'),('app.smallthingz.alldoc.ui.fixturecleanup.FixtureCleanupInstrumentation$AndroidX','app.smallthingz.alldoc.test')]

# Pin both unsigned inputs before any credential access; no aligned-copy fallback.
for source, role in pairs:
    expected_input = bound['unsignedRoles'][role]
    assert source.stat().st_size == expected_input['bytes'] and helpers['sha'](source) == expected_input['sha256'], 'Unsigned input changed'
credentials = json.loads(Path("/workspace/.private/alldoc-signing.json").read_text())
secret_env = dict(env, ALLDOC_STORE_PASS=credentials["store_password"], ALLDOC_KEY_PASS=credentials["key_password"])
receipts = []
try:
    for source, role in pairs:
        original_hash = helpers["sha"](source)
        expected_input = bound['unsignedRoles'][role]
        assert source.stat().st_size == expected_input['bytes'] and original_hash == expected_input['sha256'], 'Unsigned role changed' 
        signed = out / (role + "-signed.apk")
        result = subprocess.run([
            str(sdk / "apksigner"), "sign", "--ks", "/workspace/.private/alldoc.keystore",
            "--ks-key-alias", credentials["alias"], "--ks-pass", "env:ALLDOC_STORE_PASS",
            "--key-pass", "env:ALLDOC_KEY_PASS", "--v1-signing-enabled", "false",
            "--v2-signing-enabled", "true", "--v3-signing-enabled", "true",
            "--v4-signing-enabled", "false", "--out", str(signed), str(source),
        ], env=secret_env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        (out / (role + '-sign.stdout')).write_bytes(result.stdout)
        (out / (role + '-sign.stderr')).write_bytes(result.stderr)
        (out / (role + '-sign-exit.json')).write_text(json.dumps({'role': role, 'exitCode': result.returncode}) + '\n')
        if result.returncode:
            raise RuntimeError("Signing failed for " + role + "; exit " + str(result.returncode))
        for scheme, extra in [(3, []), (2, ["--min-sdk-version", "24", "--max-sdk-version", "27"])]:
            verified = subprocess.run([str(sdk / "apksigner"), "verify", "--verbose", "--print-certs",
                                      *extra, str(signed)], env=env, check=True, text=True, capture_output=True)
            helpers["check_signature_report"](verified.stdout + verified.stderr, scheme)
            (out / (role + "-v" + str(scheme) + ".log")).write_text(verified.stdout + verified.stderr)
        subprocess.run([str(sdk / "zipalign"), "-c", "-P", "16", "4", str(signed)], env=env, check=True)
        assert payload(source) == payload(signed), "APK payload changed"
        assert helpers["sha"](source) == original_hash, "Input changed"
        badging = subprocess.check_output([str(sdk / "aapt"), "dump", "badging", str(signed)], env=env, text=True)
        package = "app.smallthingz.alldoc" + (".test" if role == "tests" else "")
        assert "package: name='" + package + "'" in badging, "Package identity"
        if role == "target":
            assert "application-debuggable" in badging and "versionCode='1'" in badging
        else:
            manifest = subprocess.check_output([str(sdk / "aapt"), "dump", "xmltree", str(signed), "AndroidManifest.xml"], env=env, text=True)
            assert registrations(manifest) == expected, 'Exact three instrumentation name/target pairs required'
            (out / (role + "-manifest.txt")).write_text(manifest)
        (out / (role + "-badging.txt")).write_text(badging)
        receipts.append({"role": role, "sourceSha256": original_hash, "apk": helpers["identity"](signed),
                         "certificateSha256": helpers["CERT"], "payloadEquality": True,
                         "fullZipPayloadEquality": True, "unsigned": expected_input,
                         "unsignedMetadata": bound['unsignedMetadata'], "alignmentResult": bound['alignmentResult']})
finally:
    secret_env.clear()
    credentials.clear()
(out / "pair.json").write_text(json.dumps(receipts, indent=2) + "\n")
print(json.dumps(receipts, indent=2))
