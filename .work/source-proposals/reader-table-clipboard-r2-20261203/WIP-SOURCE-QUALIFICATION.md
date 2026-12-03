# R2 table clipboard — accepted source WIP

**SOURCE ACCEPTED; PRIVATE, UNADOPTED, UNCOMPILED, UNRUN.** Sol's independent actual code/test council and Main's source acceptance cover this exact three-file R2 delta. They provide no compiler, registration, platform, clipboard, timing or runtime credit.

R1 published WIP168 is a prerequisite. R2 is additive and R1-relative, **not a standalone canonical patch**: NativeTextSelection starts from canonical b28e6ce1; ReaderTextView and MountedTest start from R1 a2e3ba0d/fd584a9a. Neither R1 nor R2 has been canonically adopted by this preparation.

Checkpoint eligibility is **PROPOSAL.patch plus this WIP-SOURCE-QUALIFICATION.md only**. Exclude raw source/pins, council files, control JSON, evidence, binaries, archives and user data. Sole Descartes owns publication; this preparation performs no Git or publication operation.

PROPOSAL.patch: **18,684 bytes**, SHA-256 **40dd672ac7ceeece348e9bf56c12585f3cea62aadcc39075ec87ee6d7309315e**. Apply only to the exact preimages below; require the exact resulting postimages. All hashes are SHA-256.

| Target | Preimage bytes / SHA-256 | Postimage bytes / SHA-256 |
| --- | --- | --- |
| app/src/main/java/app/smallthingz/alldoc/ui/NativeTextSelection.kt | 63705 / b28e6ce180cf056b5c9501b925c17093f7912a7539ac9f9e600f79f4e972713e | 64609 / e44a093e19c02403d01000276970452f412201192505f285034b5542b867bd39 |
| app/src/main/java/app/smallthingz/alldoc/ui/NativeReaderTextView.kt | 101289 / a2e3ba0d1021ab4080b5d29a1e53e56ee9e3f1a117d372c1f3339362cb6c0338 | 101526 / 5ef7dbce4dbfcdf9ad597d32f4df907fb0fb39f48626c7df2e8a87ff3f3edaf7 |
| app/src/androidTest/java/app/smallthingz/alldoc/ui/NativeMarkdownTablePanLifecycleTest.kt | 17241 / fd584a9a36e9847074aac8d236fdb89f2822e99c1da4a6170fc5d21cf9f4d48e | 29254 / 375b03dd70d4ca5c4dda001933f210a43501d8e2d06839ee354ecdccb1d9f843 |

Frozen private SOURCE-PINS.json: **52ff06d06297bb1e77bdafc8f442dbdfe343ca4eb96b98be575312210ff77460** (4,996 bytes). Its referenced original SOURCE-QUALIFICATION.md **52bf70dca410f4e2d2f0236f8fd412ae60ee2b3804572383c9cdc6a7478087d4** (4,062 bytes) remains an immutable historical pending-author snapshot. This new companion records the subsequent acceptance without changing either artifact. Actual Sol council: **09b961f66fea86860e58aa33eedc82a40f045749535cf0a26a89d426540f9e80**, 8,761 bytes; Main fully read and accepted it. Those private receipts are not checkpoint payloads.

The owned app hook mirrors Pages' one-shot synchronous debug mechanism: DEBUG/MainLooper admission, no active nested scope, consume the marker once, and finally clear it. NativeReaderTextView delegates to its existing NativeTextSelection. The real app-created ClipData receives the existing metadata key immediately before the actual clipboard write. Default copy label/content, selection, cancellation and dismissal stay unchanged. The authored table fixture has no diagram fences and takes synchronous nativeSelectionCopy/publishCopy; no asynchronous-copy qualification is claimed.

The mounted fixture retains real row ACTION_COPY and the authored cross-cell text, glyph, column and style assertions. Its local guard requires a readable/restorable original snapshot, unchanged pre-write value/time, current Activity/root/token/row/source/contexts and the same ClipboardManager as the actual publisher. Unique sentinel/result markers, exact plain shape/label/text and platform timestamp continuity establish ownership. Cleanup restores only the proven current own write, preserves foreign contents and retains primary/suppressed failures. Authored controls cover false/no-write, claimed-success/no-write, throw before Copy, real Copy then throw, rejected nested scope, and same-content foreign injection with separate legitimate cleanup ownership. These are source assertions, not executed results; no new sleep or timestamp manipulation was added.

Private R2-CONTROL-CLOSURE.json **66f33867e634a092b140c48fe43761f8b6804597277d3809776844c45acc4f46** retains **19 source selectors**, 15 Java/Kotlin sources plus unchanged manifest/service: 17 files, 176,230 bytes. Both proposed future APP arms share R2 NativeTextSelection e44a093e, R2 ReaderTextView 5ef7dbce and R1 TableProjection 9372f6d8; they differ only in Pages34868787 versus original-policy a43bfae8, both providing API3. The old f8 APP lacks the new hooks/three-argument fixture API and is invalid for this closure. This is a separate future R2 proposal, not a retarget of immutable R1 combined19 or independent Timer-only10 plan05aff.

All reviewed R2 code, patch, pins, original note and control closure remain frozen. No tests, compilation, SDK/native/device work, helper execution, canonical adoption or publication occurred. Existing sign11 priority, durable4a76 APP, native3 unbuilt/17 skips, formats and fast profile remain unchanged. No phone-wide or Kotlin freeze is introduced.
