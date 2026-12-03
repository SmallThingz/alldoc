# PNG dependency source proposal

This unadopted, unbuilt WIP source candidate is based on AllDoc checkpoint `66438e2724f48ddf77d440dd99dc2e6670538667`.

The sole publisher's `source-wip-checkpoint/CHECKPOINT.json` records published WIP commit `ad6e8b40a26a3d3dd6a18e19ae71fe19ae3ce3f9`, parent `66438e2724f48ddf77d440dd99dc2e6670538667`, on `checkpoint/alldoc-code-20261130`. Its only changed paths are this note and the accompanying proposal. This note is the continuation of that existing packet. Descartes coordinates its next checkpoint.

The accompanying `PROPOSAL.patch` has SHA-256 `6b58a9239bbbf75943ecefced4d248d9086ba55576338c2af9b719f249b2b7b0`. It proposes four source changes in the renderer projection, a PNG dependency patch, the core Cargo manifest and the root Cargo lockfile. The intended dependency change removes PNG 0.18.1's unused miniz 0.8 edge and retains miniz 0.9.1.

Independent source council accepted the exact packet. Static checks and patch replay preserve the codec's Rust source, upstream licenses, required format registry and speed-oriented release profile.

Meitner's final source acceptance binds the exact 4,169-byte proposal. The checksum-pinned png 0.18.1 archive is 125,800 bytes with SHA-256 `60769b8b31b2a9f263dae2776c37b1b28ae246943cf719eb6946a1db05128a61`. Its complete 39-member projection retains all 29 Rust files (506,306 bytes), the upstream crate Cargo.lock and both original license texts. Only Cargo.toml and Cargo.toml.orig lose the unused dependency declaration. The 47 supported extensions, current selected features and fast release profiles remain fixed, including O3/ThinLTO/one codegen unit and the existing Merman override.

The four exact target guards and proposed postimages follow. Byte counts and SHA-256 values describe complete file contents. The new PNG patch requires an absent preimage.

| Target under native/render/ | Preimage bytes | Preimage SHA-256 | Postimage bytes | Postimage SHA-256 |
|---|---:|---|---:|---|
| projection.json | 75602 | `db8f1bcf815a04220c0e84ac023bb99cf6dc1a26949aad353b19acea386529da` | 77037 | `04844b71086d64ac3228f4a29d8bab5dcc2625cc4a2528ceb80db8add8263c3b` |
| patches/png.patch | absent | absent | 448 | `7187a85b55d78f623918749794bfa291f8561dd02c4720adc46942a9e3f7ad9b` |
| core/Cargo.toml | 3217 | `2952c27e355a7d0dc0d61aea541269cc921977692b9a29dc99ae13724c357c3b` | 3271 | `a36808df0fdac59d6984cb365d75915856963ea1851e5cf06c0b7f32c218663e` |
| core/Cargo.lock | 72490 | `b2409fcb4aef5d4774ecd701c145ec3194f9150c42742e89abc12b1be1f60461` | 72071 | `ea595bbf1cd9f90827840204439fe340d013b04430443e8cfb6a41a4a82807ca` |

The proposed root Cargo.lock was manually constructed. Cargo resolution, derived dependency notices, compilation, document/PNG corpus checks and runtime qualification remain pending. Native and APK size savings are unmeasured.

Future qualification is scoped to shipped `aarch64-linux-android` with the current selected features and fixed profiles.

1. Resolve the exact Android normal/build dependency graph with the full selected local png projection. Establish locked consistency and verify the proposed removal of miniz 0.8.9 while retaining miniz 0.9.1, shared checksum dependencies and held base64 nodes. The current lock is a manually parsed source proposal.
2. Regenerate the derived renderer dependency/notices inventory from that local projection. Bind PNG attribution to its verified archive and stock MIT/Apache texts, and check the selected dependency closure against the resolved graph.
3. Run the existing PNG codec tests and supported document corpus for the selected feature set. Cover embedded color glyphs/images, stream chunking and finish, malformed/truncated input, checksum policy, errors and allocation/output limits using existing cases and focused regressions where needed.
4. Compare decode/render latency and memory/limit behavior with matched inputs, device conditions, selected features and fixed profiles. Retain failures and exact baseline/candidate source and artifact identities for the comparison.
5. Produce and qualify matched baseline/candidate native binaries and APKs. Check document/pixel behavior and compare actual raw and compressed payloads for those exact artifacts before making any size or performance claim.

Canonical adoption remains pending. Turing's frozen canonical R6 input stays bound to `66438e2724f48ddf77d440dd99dc2e6670538667`. The existing hold on the isolated Cargo metadata and Rust version-probe procedure remains in force.
