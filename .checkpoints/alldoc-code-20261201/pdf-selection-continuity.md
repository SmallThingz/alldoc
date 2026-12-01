# AllDoc source checkpoint: PDF appearance and selection continuity

The reviewed changes preserve an already-applied immutable PDF page when a same-policy refinement returns an authored fallback, and snap custom accessibility selection actions to complete graphemes. Seven host policy tests and seven Android model/mounted-action tests are added; they are not yet compiled or run.

Kotlin-UI is pinned to local AllDoc integration40c3d56d85145d526f103c741323efcb009cb2f6 on published upstream9f483242bec3ff016c290db4179ab48a856d3ed4. The latest UI change fixes test-only preset visibility without changing assertions or production behavior. Its source bundle and generated notices remain local.

The preceding build compiled UI/app production code, then failed Android-test compilation on an internal palette getter. This checkpoint includes that correction but claims no successful replacement build, physical-phone pass, signed release, fivefold speedup or sub10MB APK. Native renderer/PDF-worker artifacts remain unchanged.

This is a code-only checkpoint, not a production release or self-contained release checkout. Previous exclusions, four protected user changes, binaries, APKs, bundles, credentials, generated outputs and evidence archives remain local. The working branch and real index are untouched.
