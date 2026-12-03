# PNG dependency source proposal

This unadopted, unbuilt WIP source candidate is based on AllDoc checkpoint `66438e2724f48ddf77d440dd99dc2e6670538667`.

The accompanying `PROPOSAL.patch` has SHA-256 `6b58a9239bbbf75943ecefced4d248d9086ba55576338c2af9b719f249b2b7b0`. It proposes four source changes in the renderer projection, a PNG dependency patch, the core Cargo manifest and the root Cargo lockfile. The intended dependency change removes PNG 0.18.1's unused miniz 0.8 edge and retains miniz 0.9.1.

Independent source council accepted the exact packet. Static checks and patch replay preserve the codec's Rust source, upstream licenses, required format registry and speed-oriented release profile.

The proposed root Cargo.lock was manually constructed. Cargo resolution, derived dependency notices, compilation, document/PNG corpus checks and runtime qualification remain pending. Native and APK size savings are unmeasured.

Canonical adoption remains pending. Turing's frozen canonical R6 input stays bound to `66438e2724f48ddf77d440dd99dc2e6670538667`. The existing hold on the isolated Cargo metadata and Rust version-probe procedure remains in force.
