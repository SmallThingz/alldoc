# AllDoc source checkpoint — 1 December 2026

This is a code-only continuation of checkpoint d39aed9581145840ab5a0172fe0401db0af09d18, not a release or production-readiness claim.

The reviewed source disables release diagnostic flags, updates the AllDoc UI pin to local integration 7af678e425a896fffeee24be5c89b498b087db3e (published upstream 9f483242bec3ff016c290db4179ab48a856d3ed4), avoids redundant first-base demand calculation, and adds failed-render/explicit-Retry and absent-iWork-preview regressions. The root NOTICE no longer advertises a removed Licenses screen. These changes are source-reviewed; the new candidate is not compiled or physically qualified at checkpoint time.

The earlier first-base R2 proposal remains historical; its current-source R3 composition is now adopted in ReaderModel and ReaderAllocationTest. Other historical proposal labels are unchanged. No new native renderer source or binary is adopted by this checkpoint.

Only this repository is published. Working HEAD, index and concurrent source edits are preserved. The four protected files remain excluded. Prior non-code exclusions also remain, including documentation edits, generated notice assets, Git bundles, binaries, fixtures, screenshots, evidence/recovery archives and credentials. The local library bundle is deliberately not uploaded; the source pin alone does not make this a self-contained build checkout. Remote-only paths retained by the earlier checkpoint remain unchanged.
