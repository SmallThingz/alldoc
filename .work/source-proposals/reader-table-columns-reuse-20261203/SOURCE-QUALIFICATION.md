# Table column reuse — source qualification

**PRIVATE, UNADOPTED, UNBUILT, UNRUN. Independent actual code/test council: ACCEPT (Meitner).** This note records authored source and assertions, not executed results. No speed, allocation-byte, memory-size or APK saving is claimed. Pages and the parent's existing f8 selection source are outside these targets and unchanged by this proposal.

Checkpoint-eligible files are **PROPOSAL.patch and this note only**. Raw source copies, SOURCE-PINS.json, council/review material, verification copies/evidence and binaries are not checkpoint payloads.

PROPOSAL.patch: **34,747 bytes**, SHA-256 **ceec27c98469fa54d4915bf06fa6d895d89749ea62696238f955570e4c5e5919**. Private source manifest guard: **2319f371ea9293982dc227cca43ee4f16031b9d0fd7e9b2537ea77124b08b478**. The ordinary unified patch has valid per-target `--- a/` / `+++ b/` headers. Strict bidirectional reconstruction matches all four guarded files; read-only `git apply --check` against isolated preimages exits 0. The reported format concern was a display-script false alarm, closed by valid replay without changing the patch or product. No patch was applied to canonical source or an index.

All hashes below are SHA-256. Apply only to these exact preimages; the four resulting postimages must match exactly.

| Canonical target | Preimage | Proposed postimage |
| --- | --- | --- |
| app/src/main/java/app/smallthingz/alldoc/ui/NativeTableProjection.kt | 998563f2ecf8f988bf27b352cd506447a52d1d99000c15d3fb664055d3d3a253 | 9372f6d8bcb99459cf58c90f4f916e1091692cbdec680c2ed7d83b94e9852822 |
| app/src/main/java/app/smallthingz/alldoc/ui/NativeReaderTextView.kt | e4a2dad76b3b93d76aae9bb873ad61f5477a5d352c736111e2eb23b1bb27e7eb | a2e3ba0d1021ab4080b5d29a1e53e56ee9e3f1a117d372c1f3339362cb6c0338 |
| app/src/androidTest/java/app/smallthingz/alldoc/ui/NativeTableProjectionTest.kt | ec36804be842836e0815188e6186bc3f50f8fefcb919933cfdf7e068c35c01ef | 47d9ad982907c5ac0781363d991af650c0cad2ac638d18c1c1b1e4a371b42e24 |
| app/src/androidTest/java/app/smallthingz/alldoc/ui/NativeMarkdownTablePanLifecycleTest.kt | 7b9cbfb11378ed2a940b94cc8e0df88968baea4d36a3869bb1e9b3256ef62aac | fd584a9a36e9847074aac8d236fdb89f2822e99c1da4a6170fc5d21cf9f4d48e |

The bounded production change separates existing whole-group measurement from fragment projection. One holder coroutine shares its immutable MarkdownTableColumns across current B and sibling anchor A using the same captured document, group, paint and content limit. Independent create still measures itself. All cell validation, late widths/columns, both fragment projections/spans/layouts/styles, glyph restoration, cancellation, malformed fallback and publication/placement guards remain required. There is no cross-bind cache or shared mutable width array.

Authored qualification requires real parser/TextPaint/projection output, not a formula-only counter: for N blocks, C matching cells and L logical lines, old two-create work is 2N/2C/2L+4 paint calls versus shared N/C/L+2. The fixture's N=5, C=133, L=147 gives 10/266/298 versus 5/133/149. It compares both actual fragment projections and layouts, all canonical/display boundaries and glyph maps, rounded gap spans, late widest/additional cells, alignment, wrapping, clipped RTL fraction, changed inputs, cancellation and invalid-cell rejection.

The mounted witness must actually pan A to a known canonical glyph/fraction, admit distinct B in the same group, observe one document/cell scan plus both fragment projection lookups, and restore B to an origin distinguishable from the retained group pan. It also asserts B's own bold span/canonical Copy, held remote-A worker replacement, malformed-sibling plain-text fallback, and valid-B recovery with no anchor. These are authored assertions; counts, shaping, clipboard behavior, Kotlin/API compatibility and mounted scheduling have not been executed or qualified at runtime.

Meitner's actual final receipt is 8,039 bytes, SHA-256 **8765918b8960155e12e83f8af095cb85b457ad531d9fae347fd25a45502d2755**. It accepts the exact patch and four postimages above; the receipt itself is not checkpoint payload. Source acceptance does not establish compiler, test-registration or runtime results. No compiler, tests, Gradle, native/SDK/device, dependency download, canonical edit or Git index/ref mutation occurred. Only this note was updated for the verdict; the four candidate files, patch and manifest remain frozen.
