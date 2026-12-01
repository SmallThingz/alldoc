# Native UI

## Current source — 1 December 2026: password foreground and reader fixes

The app uses the latest verified published Kotlin-UI base `dcf301658262091dd76a5fea3118204e42e3d838`
through AllDoc-owned integration `2e19a8ecf049f361ef991e35797caeea10d8fc1a`. Its AllDoc namespace now opts the native
password field into foreground grain while retaining Android masking, reveal,
caret and selection. Page texture stays independently configurable. Unknown
cursor/span artwork remains native. The source patch is retained in
`third_party/native-ui/patches/alldoc-password-foreground.patch`.

Reader changes preserve worksheet pinch ownership when optional thumbnail work
is cancelled and settle hidden Present controls before they are revealed. Copy
qualification now restores its own real clipboard writes on failure and leaves
foreign replacements intact. The worksheet/fullscreen production sources compiled
at the earlier e005 checkpoint. The later clipboard/password integration has
passed source review only; its builds and physical regressions remain pending.

The installed 891c/50fd pair passed the scoped password IME and worksheet gesture
checks. Those passes do not qualify these newer changes. The last qualified
release is 23,601,946 bytes; sub-10 MB size, measured fivefold speedup and full
production readiness remain unmet or unverified.


## Current source — 29 November 2026: source138 foreground and worksheet work

Kotlin-UI uses reviewed local integration `3075cb87` on published base
`27c724d5`. Shared choice, menu, detail and appearance labels
use the existing foreground painter. AllDoc's Home namespace now enables the
existing icon painter before binding its choices, including the large-text top-icon
layout. Native drawing, callbacks and flat return are retained. Document paragraphs
and independently configured page texture are unchanged.

Worksheet scheduling avoids a duplicate coverage traversal immediately after the
same zoom-deferral decision. This adds no persistent cache or new rendering policy.
Tests cover literal and windowed TeX Copy, previewless iWork metadata, and normal
PDF first-page observation. The worksheet final-line reachability test now keeps
its scroll-request rectangle separate and compares local coordinates consistently.

Source review passed; source138 compilation and runtime verification are pending.
The new PDF and literal-TeX measurements retain their existing task-admission
requirements and cannot run over the currently retained Main task. Other permitted
phone checks continue. The last signed release is still 23,601,946 bytes; neither
the 10 MB size target nor a measured fivefold speedup has been achieved.
[Source integration](../../alldoc-storage/source138-ui-performance-integration01/PARENT-ADOPTION.json).

## Earlier source137 retained sheets and control labels

Kotlin-UI is pinned to local integration `b87e7570` on verified published base
`27c724d5`. Common NativeText and explicitly bound button ParagraphView labels
now use the shared foreground grain painter. Native shaping, layout, glyph alpha
and flat-mode drawing are retained. Page texture remains independently configured;
document ParagraphView instances are not opted in. NativeChip labels and other
independent ParagraphView control owners still need coverage.

Appearance setting changes retain their dialog and controls. Warning-only document
metadata updates also retain the Export sheet. Regression checks cover window,
keyboard-focus and scroll retention, plus structural export rows and enablement.
Additional document tests cover explicit-MIME binary Word templates and rendered
JPEG-only iWork previews without invented document text selection.

Source137 compilation, signing and package checks passed. Physical verification remains incomplete.
Source136 compiled and passed signed-package checks, but those checks do not qualify
these new changes. The last signed release remains 23,601,946 bytes; the size target,
measured fivefold performance improvement and full UI qualification remain open.
[Source integration](../../alldoc-storage/source137-ui-qualification-integration01/PARENT-ADOPTION.json).

## Earlier source136 foreground and worksheet fixes

Kotlin-UI is pinned to local integration `5dd27f5a` on the latest
verified published base `27c724d5`. AllDoc's namespace reuses the common grain
painter for folder icons, format labels, recent-row dividers and group outlines.
The divider/outline change preserves the original drawing geometry, alpha and
flat-mode primitives. Authored thumbnails and independent page texture are
unchanged. Broader label foreground coverage remains unfinished.

Worksheet single-row crops now copy directly from their contiguous source
windows, including nonzero horizontal offsets, without a staging buffer or an
unnecessary full-bitmap fallback. Cancellation, opaque-pixel validation and
existing memory limits are unchanged. A new regression checks dense, out-of-order
crops against the source pixels. This is not a measured fivefold speedup.

Parent and independent source reviews passed. The prior source135 build failed
while compiling its Home test because `AppTheme` was not imported; source136
corrects that import. Its reported 41 JVM results belong to the earlier source134
run, not to source135. Source136 compilation and signed-package checks passed; Android tests remain pending.
[Source integration](../../alldoc-storage/source136-foreground-row-integration01/PARENT-ADOPTION.json).
[Preserved source135 failure](../../alldoc-storage/source135-app-tests-uiqa-build01/PARENT-FAILURE-DISPOSITION.json).

## Earlier release evidence — source134 performance correction

The source now avoids constructing ordinary visible tile descriptors when the
worksheet renderer only needs optional fringe tiles. Alignment, order, memory
charging, cached-key checks and frozen-pane exclusions remain unchanged. The
change adds no cache or invalidation state. Parent and independent source
reviews passed. All 41 planner, frozen-pane, required-patch and coverage JVM
tests passed, including the three new regressions. The change is included in
signed release134; physical release qualification and measured speedup remain
unproven.
[Reviewed correction](../../alldoc-storage/source133-worksheet-fringe-proposal01/REVIEW.json).
[Executed regressions](../../alldoc-storage/source134-worksheet-fringe-jvm-run02/PARENT-VERIFIED.json).

The maintained release smoke helper now accepts optional `--case` and `--format`
filters. Its default remains all 30 checks. Reports distinguish selected scope
from full-matrix success and retain completed-check counts during early errors.
Six offline CLI/report cases and two independent exception scenarios passed;
these used mocked subprocesses and establish no application runtime result.
The existing per-check timeout and device coordination remain unchanged.
[Helper review](../../alldoc-storage/source133-release-smoke-filter-proposal01/REVIEW-r2.json).

The optimized source133 release attempt was stopped at the unchanged memory
ceiling: 7,517,470,720 bytes, exceeding the limit by 1,277,952 bytes. Its inputs
were unchanged, owned processes closed and no release artifact was accepted.
The original failure and partial outputs are retained. The signed source133
debug pair and signed source131 release remain available. Kotlin-UI integration
849, the normal native renderer/PDF worker and fast optimization are unchanged.
[Failed build closure](../../alldoc-storage/source133-release-build01/BUILD-FAILED-HANDOFF.json).

Release134 was subsequently built and signed locally with the existing identity.
Its APK is 23,601,946 bytes, SHA-256
`f49a8e520a466e0fe88295989bbcf8952743c68e7b2dd195ea1fbb2b13d50988`.
Package checks, both bounded bytecode reviews and embedded performance-profile
coverage passed. These are artifact checks, not phone performance results.
[Release closure](../../alldoc-storage/source134-release-packaging01/PACKAGE-FINAL-CLOSED.json).

Production readiness remains unproven. The scoped UI, signed-release runtime,
under-10MB size and fivefold-performance goals remain open. The corrected133
debug pair was installed on the RD-connected phone (70458/0); its affected
physical tests continue through coordinated short turns. The earlier shared
phone receipt uncertainty is historical and does not establish current custody.
The shared-button RTL test still fails at its initial LTR color oracle; original
images were collected successfully (70404/0), and the cause is being diagnosed.
No CM testing is selected. Development and builds stay local.

## Previous evidence snapshot — 29 November 2026: source133 debug qualification

The source integrates published Kotlin-UI `27c724d539ad4b59c1a59e610f0e3c61f400d8a1`
through AllDoc integration `849ed9982139a4679fb740adc79fa18c333eab2f`.
The published revision was verified by an ordinary remote read at 18:42 UTC.
AllDoc's library namespace, common components, material palette and foreground
grain remain intact; page texture remains independently configurable. The new
upstream changes concern Reverb adapters. The local app/test build, signing,
package checks and retained artifact checks passed. The signed debug pair is
main `22da56d4…` (35,399,732 bytes) and tests `2f9aac7a…` (10,698,072 bytes),
using the existing signing identity. Affected runtime checks remain pending;
prior artifacts retain their original library identities.
[Debug package closure](../../alldoc-storage/source133-package-verification-prep01/ROOT-CLOSED-HANDOFF.json).

A reviewed worksheet correction extends document paint beneath the controls
through the selection-handle margin. Safe viewport dimensions, selection handle
clearance, export framing and control obstruction checks remain unchanged. The
original restored-dock pixel test failed on the installed 131/132 pair and must
pass on the new build. A separate test correction chooses a fully unobscured
cell for long-press; it preserves the touch, selection, necessary reveal, wrapped
label and Clear assertions. Its original ACTION_DOWN failure is retained.
[Reviewed changes](../../alldoc-storage/source133-worksheet-selection-paint-proposal01/REVIEW.json)
and [test correction](../../alldoc-storage/source133-worksheet-selection-target-proposal01/REVIEW.json).

The last signed release, source131 `e01af89e…`, passed the local release build,
package validation, actual-DEX zoom-action review and all three hot-method
profile coverage checks. It is **23,597,850 bytes**; the renderer occupies
**19,394,482 compressed bytes**. Native renderer `13bf478d…`, PDF worker
`a24e3407…`, fast optimization and the required 47 extensions remain unchanged.
OCR and unwanted standalone text/contact/calendar formats remain excluded.
The under-10MB target is unmet. Baseline-profile coverage does not prove an
installed ART state or speed improvement.
[Signed release closure](../../alldoc-storage/source131-release-packaging01/PACKAGE-FINAL-CLOSED-HANDOFF.json).

The installed phone pair remains main131 `cef63681…` and tests132 `53061c32…`.
Document Find with large text and keyboard handling passed, and both actual
open/returned reader frames were visually reviewed. Page zoom-action ownership,
four isolation contracts and the dedicated fresh fixture retain scoped passes
with successful session closure. The worksheet runway and selection-label
cases failed and led to the changes above. The page zoom endpoint test body
passed, but its session preservation check failed after an unrelated empty task
disappeared; the cause remains unknown. These original failures are not waived.
[Current phone evidence](../../alldoc-storage/source132-phone-install-results01/CURRENT.json).

**Production readiness remains unproven.** Outstanding UI work is the two
corrected worksheet regressions, current dark-cell/image zoom checks, actual
frozen-pane PNG export and the shared button diagnostic. The existing opening/
dismissed-empty status selector needs a run only if no matching retained
receipt is found. Landscape Library at 2× font, enlarged Settings, light Find,
landscape 2× same-URI Retry and 13 representative Normal selection/Copy families
retain their recorded scoped passes with relevant unchanged source; no blanket
version-only replay is needed. The 47 extensions are registry coverage, and the
1,996 Android declarations are inventory rather than executed tests.
[Acceptance review](../../alldoc-storage/source133-release-acceptance-review01/REVIEW.md).

The installed UI diagnostic again failed at its initial flat LTR baseline,
before RTL/grain assertions; its session closure passed. Pixel collection and
cause analysis remain pending. The first collector stopped before reading the
producer files because its helper omitted required identity checks; the original
failure is retained and the corrected helper requires a fresh ordinary turn.
Signed-release runtime and performance qualification also remain outstanding.
Historical dark-document and Adaptive export passes remain scoped to their
recorded artifacts. The measured debug worksheet benchmark does not establish
fivefold improvement or jank-free release behavior.

The isolated native text-cache proposal passed 11 selected host cases. It has
not been adopted into the ARM renderer or APK and establishes no Android speed
or size result. All development and compilation stay local; RD is used only for
coordinated short phone tests and temporary transfers. No CM testing or final
installation is claimed. Source documents, app data, signing identity, rollback
artifacts, four protected user changes and failed checks remain preserved.

## Historical snapshot — 29 November 2026: source129 signed candidate

The current candidate integrates published Kotlin-UI `88f9409ca84b1ae4bd2556cc1b4789e2383b9057`
through AllDoc integration `a10b5540422ad6221016b8a2c3fe2ae0832aac8c`.
AllDoc's associated library namespace and foreground grain are preserved. The
shared button now refreshes its direction-sensitive drawable when RTL changes.
Page texture remains independently configurable.

The reader fixes select the actual first visible cell in frozen panes, remove
the fullscreen accessibility action while Find is open, and expose only zoom
actions available at the current scale bounds. The corrected mounted RTL test
and affected reader tests compiled; their physical qualification remains pending.
The source125 missing-tile allocation and direct raw-tile copying changes remain.
Native renderer `13bf478d…` and PDF worker `a24e3407…` are unchanged.

The source129 local release build passed with normal R8, resource shrinking and
lint; its frozen inputs stayed unchanged. All earlier build, admission and
profile-coverage failures remain preserved. The signed candidate is `c77c06c1…`,
**23,597,850 bytes**, using the existing signing identity. App DEX and mapping
are byte-identical to source126, allowing exact reuse of its bounded emitted-code
reviews. All 47 registered extensions and required payload checks passed; OCR
and the unwanted input formats remain excluded. These static checks do not
establish rendering or performance results.
[Signed artifact custody](../../alldoc-storage/source129-release-packaging01/PACKAGE-CLOSED-HANDOFF.json).

The source126 debug pair (`e528715d…` / `eb1fb784…`) is installed on RD's phone.
Cases13–18 and20 passed there; case19 failed at the served-input assertion after
closing Find. A test-only correction observes input retirement within the same
existing deadline and preserves the final assertions. Its local build, signing
and package checks passed: tests `96df1bc1…` reuse the unchanged main target.
That test APK has not been installed or rerun. Source125's 11 passes and failed
case09 remain recorded on their original artifacts; corrected case09 still
needs execution. Nineteen prior focused JVM passes are reused through their
recorded source-relevance proof, not claimed as new executions. Android test
declarations are not executed-test results.

**Production qualification remains incomplete.** Remaining work includes
large-text Find, dark-cell/image zoom rechecks, affected accessibility and RTL
tests, a saved frozen-pane PNG, and signed-release runtime qualification.
The Adaptive PNG was saved and independently checked for black/teal backgrounds
and readable, correctly colored text. The matched source126 debug benchmark's
test body passed, but its original session closure failed because a foreign
Reverb entry disappeared from Recents; that cause remains unknown. A separately
guarded collection preserved the report. Initial decode plus tile splitting
measured 115.31ms versus 115.83ms on debug119; selected-request-to-publication
measured 194.83ms versus 180.79ms. These limited observations establish neither
a fivefold improvement nor release performance. The original Gallery caller
was restored with preservation checks passing. The owner clarified that its
remaining restrictions are local to Gallery; AllDoc's remaining phone checks
can continue through fresh ordinary admission and short shared-device turns.
[Current phone evidence](../../alldoc-storage/source126-phone-install-results01/CURRENT.md).

Five exact hot-method baseline-profile rules now cover the three worksheet
decoder/copy bodies, including the callers into which R8 inlines two of them.
Source128's first three-rule attempt covered only one body; that failure is
preserved. Source129 passed merged, residual, compiled and APK-embedded coverage
checks for all three bodies against the actual signed DEX. The change reuses
the existing ProfileInstaller/AGP pipeline without a new dependency or optimizer
mode change. Installed ART state and runtime benefit remain unverified.
[Profile coverage](../../alldoc-storage/source129-profile-coverage01/RESULT.json).

An isolated native borrowed-key text-cache candidate passed all nine selected
host tests, including process-isolated font-change cases. Its sources and the
canonical app stayed unchanged during execution. This is focused host evidence;
the candidate has not been adopted into the ARM renderer or packaged APK.

The signed APK is only 4,096 bytes larger than release119; its renderer still
occupies 19,394,482 compressed bytes. The under-10MB and fivefold-performance
targets remain unmet/unproved. Source work and builds remain local, with RD used
for short coordinated phone checks and temporary transfers. User documents,
app data, signing identity, rollback APKs, the four protected user changes and
failed checks remain preserved. This candidate has not been installed on CM.

## Historical snapshot — 29 November 2026: source125 qualification build

Source125 incorporates published Kotlin-UI `f37932c24eb7c37865cee482c512888f1d3a7e8f`
through AllDoc's local integration `c635d0fde3bb099ec05e115050c6cbed0a9b5e60`.
The AllDoc namespace is preserved. Of 1,357 pinned inputs, seven upstream inputs
changed; the shared button's existing AllDoc grain changes remain intact.
The new optional button outline is not enabled by AllDoc. The library and all
app/test consumers were compiled together for its changed style constructor API.

The local build, signing and package checks passed, including 19 focused JVM
tests with no failures or skips. The package contains 1,987 Android test
declarations; those are not executed-test results. The signed debug pair is
target `aad2e4ee…` (35,395,636 bytes) and tests `9b387a2b…` (10,657,112 bytes).
[Build and package closure](../../alldoc-storage/source125-package-verification-prep01/ROOT-CLOSED-HANDOFF.json).

This build contains the Home focus and worksheet foreground-grain corrections,
the missing-tile allocation reduction, and direct copying of admitted worksheet
tiles when the existing pixel-memory envelope permits it. Dense views, full-image
exports and original previews retain the full-image path. Native renderer
`13bf478d…` and PDF worker `a24e3407…` are unchanged. The added large-text Find
test uses an Activity-local font scale and the real PDF reader with a served IME;
it does not change global settings or establish screen-reader qualification.

**Production qualification remains incomplete.** Twenty focused runtime cases,
two existing dark-cell/image zoom regressions, actual saved PNG exports and a
matched worksheet timing run are selected but not yet credited to source125.
The phone's original caller was restored at receipt62019; the preceding failed
attempts remain partial. Completed owned RD temporary files were removed at62112
after verified local retention. Follow the [live phone ledger](../../alldoc-storage/source119-phone-install-results01/CURRENT.md)
for subsequent installation and results.

The optimized release119 remains 23,593,754 bytes, including 19,394,482 compressed
renderer bytes. Source125 is a debug qualification build, not a new optimized
release. The under-10MB and fivefold-performance targets remain unmet/unproved.
Builds and source work stay in the local environment; RD is used for guarded
phone testing and temporary transfers. Source documents, signing identity,
rollback APKs, four protected user changes and failed receipts are preserved.

## Historical snapshot — 29 November 2026: source119 release candidate

The adopted Kotlin-UI revision is `0229e3260dff187eb1bc40b886bfc742adc6dabe`,
combining AllDoc's namespace with published upstream
`01389d071797853c4f85f4c0de06af1662194b04`. All 1,356 previously pinned UI
inputs remain byte-identical; the Gallery-only upstream addition is removed
from AllDoc's release by R8. This records the selected integration, not upstream
Gallery runtime qualification.

The signed source119 release candidate is `71088cde…`, **23,593,754 bytes**.
Its local release build, signing, payload/format checks and bounded optimized-code
checks passed. The new DEX contains the worksheet export correction; it is not
identical to source118. Renderer `13bf478d…` and normal PDF library `a24e3407…`
remain unchanged. The source118 release and source117 rollback are preserved.
[Release closure](../../alldoc-storage/source119-release-build02/PACKAGE-CLOSED-HANDOFF.json).

Visible-sheet PNG export now captures frozen rows and columns as displayed,
retaining the sheet, viewport and appearance selected before the save picker.
The compositor keeps output plus one temporary raster within eight million
pixels and retains cancellation and bitmap cleanup. Nineteen focused JVM cases
and four Android model/fake-session export cases passed. These cases do not
establish actual native PNG appearance or export latency. Large square exports
can require more than 52 render requests; 52 was one tested layout, not a maximum.

The source119 debug pair is installed on the RD-connected phone with its public grants,
data directory identity and original caller checked. Real Adaptive and frozen-pane
PNG exports remain pending. The signed source119 release has not yet been physically
qualified. [Current phone evidence](../../alldoc-storage/source119-phone-install-results01/CURRENT.md).

Earlier scoped evidence remains accepted on its recorded artifacts: representative
format-family selection/Copy, exact ODS copying, PDF cache reuse, large-text
Settings, and dark cells/embedded images through zoom and return. The source118 public
PDF screenshots show readable page1-to-page2 scrolling. Its fullscreen hidden
endpoint preserves the exact page pixels and scale while moving the page upward;
content reaches the available system-bar area and below the overlay dock.
These endpoints do not establish uninterrupted animation smoothness. All earlier
failed and partial checks remain retained.

**Production qualification is incomplete.** The renderer occupies 19,394,482
compressed bytes, so the under-10MB APK target remains unmet. Existing worksheet
measurements do not establish fivefold improvement or absence of jank; a matched
current measurement is selected separately. Reader accessibility/large-text flow
limits and the SDK35 host-test dependency cooldown remain recorded. No new
compile, all-format or performance pass is inferred from this documentation update.

## Historical snapshot — 29 November 2026: source116 installed diagnostic QA

This dated snapshot records source116 installed diagnostic QA, its failed Library
check and other pending physical checks, alongside retained source115 evidence.
It does not establish production readiness.
Earlier “current/latest” labels below describe their historical checkpoints.

The pinned UI is `6a5bf5a05494ce5276567e6d9ec89fb208ded0e5`, including published
upstream `5a9752da020a02447b753322d9c6e00fc5beafa6`. The local child and its QA
scope are recorded in [source.json](../third_party/native-ui/source.json);
this does not imply publication or complete runtime qualification of that child.

Source115's signed QA pair is target `d7fdf37d…` / tests `5db3358d…`.
Its combined build passed 35 focused JVM cases; 1,972 Android selectors are
package declarations, not 1,972 executed tests. Physical results remain mixed:
Library failed with 23px caption clipping after the recorded DPAD traversal.
Fullscreen's three reader endpoints passed their geometry/pixel scope, while
3 of 10 delivered frames missed deadlines. The parent's pixel-confirmed review
accepts scoped geometry/readability, including restored Home navigation and grain;
there is no missing-header/icons production finding or smoothness claim.
[Source115 signed pair](../../alldoc-storage/source115-signed-artifacts-retained01/signed/pair.json)
· [Library failure](../../alldoc-storage/source115-phone-install-results01/library/PARENT-HANDOFF.json)
· [Fullscreen scope](../../alldoc-storage/source115-phone-install-results01/fullscreen/parent-visual-review.json).

Source116's fresh app/test build, signing and package checks passed, with signed
target `354a06fb…` / tests `dec89705…` retained in ROOT. Its 1,974 Android selectors
are declarations; the 35 relevant JVM results are inherited from115, not rerun.
It includes the Library correction, RAW-alpha scan and dark-cell capture changes,
and the diagnostic PDF `5e45d9c6…`; normal shipping PDF `a24e3407…` was restored
after the build. The pair is installed; Library failed again with the same 23px
caption clipping (expected bottom438, visible bottom415). Pair/caller preservation
passed; other116 physical checks remain pending. This diagnostic QA pair is not
a shipping release. No fresh UIQA/native build occurred in116.
[116 package closure](../../alldoc-storage/source116-package-verification-prep01/PACKAGE-CLOSED-HANDOFF.json)
· [Retained pair](../../alldoc-storage/source116-signed-artifacts-retained01/signed/pair.json)
· [PDF restore](../../alldoc-storage/source116-pdf-debug-target-prep01/pdf-restore.json)
· [116 Library failure](../../alldoc-storage/source116-phone-install-results01/library/PARENT-HANDOFF.json).

Every-foreground consistency, no-jank acceptance, the 5× performance goal and the
under-10MB release target remain unproved or unmet. Historical failures remain
failures; source fixes and package checks do not replace rendered qualification.

## Historical snapshot — 29 November 2026: installed108 / built109

This snapshot is keyed to source109 build closure `22371e/session88563 → e16bcc/0`.
Earlier “current/latest” labels and native HOLD paragraphs below are retained
historical checkpoint statements, not the current installed identity or a blanket
statement about later authorized work.

The installed test-phone pair is **source108**, target SHA-256 `51f53b8b…`
and tests `80dbe1ce…`, built with local UI `e2a511d…`. Installation
`15392→15393/0` verified preservation and caller return; cleanup `15409/0` and
release are recorded. Its original APKs and source preimages remain immutable.
This is an installed QA pair, not a production-readiness declaration.
[Install receipt](../../alldoc-storage/source108-phone-install-results01/pair/PARENT-HANDOFF.json)
· [Signed identities](../../alldoc-storage/source108-signed-artifacts-retained01/signed/pair.json).

NEXT109 adopts UI `04524b66b00048bcd821b16e4cec4d369c96a030`, merging e2 with
confirmed shared main `6a288fbcbfee9121aba837dac47ed27014d88876`. All 46 retained
paths and 18 AllDoc namespace paths are unchanged. The combined build passed in
507 seconds with 18 fresh app JVM tests (zero failures, errors or skips), plus
app, Android-test and shared-UIQA compilation/packaging. **109 is not signed or
installed**: `PINCH-BEGIN-NOTIFICATION`, a source-reachable unmatched pinch-start
notification, requires the pending110 correction. Compilation does not resolve
that finding or establish runtime acceptance. Six focused shared SDK35 host
cases remain unscheduled because the exact native-runtime1.0.18 and instrumented
SDK jar are missing; owner raw evidence/cache handoff remains unanswered
(ui-library46787/46810). Separately, the later scoped source108 documents JNI
build completed with exit0 (`0b6db5d…`); older blanket HOLD wording must not erase
that receipt or authorize work beyond its scope.
[109 adoption](../../alldoc-storage/source109-latest-ui-adoption01/result.json)
· [Actual build result](../../alldoc-storage/source109-app-uiqa-build01/result.json)
· [Original terminal](../../alldoc-storage/source109-app-uiqa-build01/original-terminal.json)
· [Pinch finding](../../alldoc-storage/source109-integrated-independent-review01/result.json)
· [Scoped JNI result](../../alldoc-storage/source108-documents-host-rebuild01/execution01/receipt.json).

**Foreground and page material remain independent.** Shared control palettes
supply foreground grain; document Paper controls page texture. Source103's
reviewed Light/Dark app-chrome portrait captures (Light document mode) changed
the page through Paper OFF/ON/OFF while
sampled toolbar/glyph pixels stayed fixed. Its Home/Reader/Settings material
captures qualify the observed system palette, not every screen or motion state.
AllDoc uses runtime procedural `NoiseDrawable`; stripping an unused generated
noise PNG is not missing foreground texture, and the lossless exporter's smaller
PNG is not an equivalent APK-size saving.
[Captured material scope](../.tmp/repair-20261126/recovery-20261126/source103-physical-results/material1201/PARENT-MATERIAL12-VISUAL-REVIEW.json)
· [045 preservation map](../../alldoc-storage/source109-latest-ui-integration-prep01/preservation-map.json).

**Horizontal and vertical grain have bounded actual acceptance.** Source55's
hardware `ScrollThumbWindowTest#bothAxesPreserveClippedCoverageAndBackdropTransmissionInWindow`
passed (`FULL37310`); source58's corrected software
`NativeScrollIndicatorHorizontalScrollViewTest#sharedPainterPreservesFractionalAlphaColorAndCallerCanvasState`
passed (`FULL37582`). The shared painter blob `ad048f94…` is unchanged in045.
These ready-shader checks cover both-axis clipping, grain, alpha/backdrop
transmission and software canvas state; they do not qualify every host or the
first automatic cold-shader redraw. The original55 quantization-prerequisite
failure remains historical. Source87 separately recorded a native gutter pass
and identical thumb pixels through Paper OFF/ON/OFF, while its local Paper-on
underlay comparison failed; both outcomes remain preserved.
[55/58 reconciliation](../.tmp/repair-20261126/recovery-20261126/source67-scrollbar-paper-reconciliation/REVIEW.md)
· [87 mixed result](../.tmp/repair-20261126/recovery-20261126/source87-physical-results/CURRENT.md).

Every-foreground and no-jank acceptance remains open. NEXT109's amended real-dock
pressed-frame selector is adopted but unexecuted; current108 physical checks retain
their own original receipts in the [live physical receipt index](../../alldoc-storage/source108-phone-install-results01/),
without copying its changing case counts here. Shared publication is pending its exact-source QA
and owner coordination. Neither this insertion nor source preservation converts
historical passes into a109 runtime pass or production signoff.
[Qualification mapping](../../alldoc-storage/source109-latest-ui-integration-prep01/qualification-map.json).

## Current integration — source98

Source98 carries the shared UI from source97 (`69387e0`). Local verification
recorded 993 shared UI and 829 app JVM passes. The signed QA pair passed strict
artifact checks and was installed on the test phone. A separate signed release
candidate is retained. The release still awaits phone qualification. A newer
upstream UI handoff remains open.

[Earlier results and failures](#historical-integration-checkpoints)

## Historical integration checkpoints

### 27 November 2026 (Brisbane)

The adopted source at this checkpoint integrated published Kotlin-UI
`0b30641d0028bf49cc49d79eb87f83343688ae61` as local
`df2bb7437260ac6364be59c474e5d5799e49073d`. Its source, bundle, pin, notices and
Settings bindings passed exact adoption verification (parent terminal `4d3937`).
It retains the AllDoc namespace, local grain changes and Home successor, and
includes the independently reviewed, unpublished switch change `843c99dc`.
Fresh build and phone qualification were pending at the start of this checkpoint.
The Home successor changes `smallthingz.ui.alldoc.AllDocHomeTopBar`; its matching
app change budgets measured navigation and collection heights, uses the compact
header where its targets fit, and lets overflowing upper controls scroll without
replacing their actions or focus owners. Exact clipping assertions remain in the
expanded small-window/large-text tests. These source changes are adopted, not yet
rendered or runtime-qualified.
The earlier c9f UI876 runner never executed. The final integration adds four
horizontal switch transition cases, for an expected 880 shared-UI host cases;
these are expected counts, not a passing runtime result.

The first UI880 attempt compiled the library but stopped during tests at the
128 MiB storage reserve. Its original guard closed all owned descendants and
exited one (`c1eaa2`); the partial reports are not acceptance. Warm compilation
outputs and the failed attempt remain preserved. A reviewed shared scrollbar
successor is prepared but not adopted: it isolates translucent thumb grain from
the underlying cells. Its software and hardware paint checks remain open.

Candidate50 was installed on RD with data preserved. Six physical methods
closed with four passes and two keyboard-focus failures. Both failing assertions
compare the page child's local top (93 versus 268); investigation must establish
whether visible document geometry changed or the coordinate oracle is wrong.
The earlier candidate49 failure on an obsolete fixture label is separate.
The matched worksheet comparison retained identical endpoint PNGs. Pinch total
frame p95 changed from 32.03 to 27.10 ms, while pan changed from 28.72 to 30.88 ms;
this mixed single-pair result establishes no overall speedup. The parent inspected
the original baseline captures and verified byte equality with the candidate's
independently collected images.

Upcoming test source adds bounded worksheet callback attribution, three narrow
Home window captures, four ordinary fullscreen window captures, and a corrected
Word font-fallback fixture. These retain existing selectors and add no test-count
delta. The Word fixture no longer assumes that removing a managed import removes
the same family from Android's system catalog; a separate deliberately missing
family still must produce a real substitute and matching eager/WMB1 reports.
The original physical failures remain retained. None of these new test paths has
executed on the phone yet. Diagnostic worksheet timing must not be compared as a
speedup against the uninstrumented candidate49/50 runs.

The signed candidate51 integrates the preceding published Kotlin-UI
`31d5ecc1b8459d4325a268e53403285c045305e0` as local
`b65906ca802eeae87d99a4e7cef17e592b6d6ad6`. The five upstream files reduce
redundant inline layout and ready-font observation; all 11 AllDoc namespace paths
and the existing foreground-grain changes are preserved. Its fresh 876-method
shared-UI host stage passed with zero failures or skips. Candidate51 subsequently
passed all 798 fresh app JVM tests and assembled both Android APKs against this
pin; its source, tests, UI, native09 and prior qualification inputs stayed unchanged.
The original build tool closed with exit zero. Candidate51 signing and artifact
verification also passed, with the same signing identity, exact four JNI members,
1,676 annotated tests and 126 selected compiled methods. Its 35,002,420-byte QA
target (SHA-256 `519757ff4e8907548da540a39c31c976b8c36eef64ec2372fc98241f9400f338`),
test APK and exact binding were copied to RD with matching import hashes.
Physical qualification of candidate51 remains pending. This newer pin is not in
the signed candidate49 or candidate50 APKs. A subsequent published shared-library
change, `28a5f21`, is now adopted in source; candidate51 does not contain that change.

The next renderer source cohort is adopted and host compilation is in progress. It includes
retained PowerPoint layout, semantic ink eligibility and full-page font discovery,
plus the reviewed Merman callback deduplication. Worksheet request-bound
accumulation is also adopted and awaits app qualification. The first renderer
host attempt stopped before compilation because its all-platform offline metadata
query requested the uncached Haiku-only `cc 1.10.0` dependency. The corrected
attempt captures the graph for the actual compiler host; the dependency lock,
compilation command and fast optimization settings remain unchanged. The failed
attempt and its logs are retained. Core-02 subsequently failed on Rust E0282 in
the slide-color closure. An explicit `[u8; 3]` argument type fixes that source
error; normal projection preparation passed. Core-03 compiled those dependencies
but failed on an unsupported whole-digest hex formatter in a test. Formatting
each digest byte as two lowercase hex digits preserves the 64-character witness.
Core-04 reused the compiled dependencies and passed all 14 selected core cases;
its original command exited zero with all owned descendants closed (`963de7`).
The tested executable is independently preserved as `native10-core04-tests`,
SHA-256 `cf85b8b4c0318d99c88051f1009392cfe3c9f5de2193a677c0899172dc375445`.
Together with the eight ODT controls, 22 of 67 selected host cases have passed.
Neither earlier failure was a storage breach or access restriction; warnings and
logs are retained. The remaining host suites, ARM build and phone pixels are open.

The keyboard fixture now compares the exact page position within the measured
Normal reading area, raster geometry, focus and page-local pixels. This avoids
equating a toolbar inset change with a raster change; it adds no tolerance.
The prior 175-pixel failure remains recorded, and the revised fixture has not yet
run on the phone. Parent source adoption completed as `93b431`.

The separate Find control method passed its assertions but left an AndroidX
EmptyActivity task in Recents, so its postcondition remains incomplete. The
source-only fixture fix (`19187f`) replaces that stop/resume helper with a verified
child in the existing test task and checks its destruction and the original
window's resumption. Existing device ownership guards are unchanged. This source
fix does not establish cleanup of the prior physical task or a new passing run.

Worksheet status margins now skip `setLayoutParams` when all four actual margins
already match. Changed or externally modified margins still trigger layout.
Parent adoption `cfdb47` includes one regression covering visible and hidden
status, exact bounds and stale-margin repair. It is unbuilt and has no measured
frame-time result; broader palette and control bindings remain active.

Sixteen closed historical evidence archives were relocated losslessly to memory-
backed storage, reclaiming 157,499,392 allocated overlay bytes. Their lookup
receipts preserve access to the evidence; current source, warm dependencies,
protected user changes and current/rollback APKs passed readback.
Two additional historical archives were later relocated intact, reclaiming
10,268,672 overlay bytes (`c98eaa`). The superseded signed46 pair was retired
after its owner confirmed no pending consumer, freeing 43,569,152 SHM bytes
(`0ca910`). Its receipts remain, but those old binaries can no longer be reinstalled
from this workspace. Current51, installed50, rollback49 and actual A/B controls
passed protected readback. A prior check failed on an 8,192-byte allocation-counter
difference in the original core test executable; its full hash, inode, size and
timestamps matched. The cause remains unknown, and that failed check is retained.

The independent PDF compositing fix passed all 45 native tests and its Android
native producer completed successfully. The new worker, SHA-256
`899f410768e352879ad026135f7326c90568eb8068ef5df093ada8d5d123030b`,
is adopted with the previous worker retained for rollback. It conservatively
keeps authored page colors where text overlaps preserved pictures or eligibility
cannot be proven, rather than inverting a rasterized page. The worker grew by
2,272 bytes. The signed-app and rendered-phone cases remain pending; the native
test result alone does not qualify the visible output.

The app now keeps a validated derivative page open for its immediate first draw,
removing the second page-open call on cold admission and dormant reopen. The
lease is consumed under the existing document monitor and closes before the
renderer; cancellation and failed close recycle unpublished bitmaps. Parent
adoption `8de203` adds five geometry/lifecycle cases. The test-only supplement
`d3b69b` adds a cancelled dormant reopen, backing survival, fresh-token retry and
one-lease draw through the real cache. These changes are unbuilt
and have no measured speed result. PDF03 native inputs and selection/export paths
remain unchanged, and the optional diagnostic tracing overlay is not adopted.

The material audit also corrected the mounted opening page's App Paper binding,
the standalone Markdown status page and its inset-aware shared scrollbar, and
the retained replacement dialog's modal material and palette updates (`fff9c4`).
Foreground grain remains independent of page texture. Five added Android cases
are unbuilt. The four Markdown cases need narrow test-activity teardown before
dispatch; the opening case uses the existing reader fixture. No production caller
admission or device-ownership check has been relaxed.

Candidate50 contains the reviewed PDF detail-retention, terminal-edge coast and
worksheet frame-reuse changes, plus the keyboard fixture's exact page-view action
target correction. Its local build passed 798 fresh app JVM tests with zero
failures or skips. Both signed APKs passed source/artifact verification, including
1,676 annotated tests and 126 selected compiled methods, and were transferred to
RD for separately coordinated phone turns. These checks do not establish a
measured performance improvement. Candidate49's ordinary fullscreen geometry,
four material cases, Access paper and short-viewport large-text status case passed
on the phone. Its keyboard fixture failed before action dispatch on an obsolete
label lookup; the failure remains retained and the corrected fixture awaits its
own phone result. Candidate49's 240 dp, font-scale 2 Home navigation check also
failed: after selecting Library, the complete viewport bounds differed from the
clipped bounds. Source review identifies a 292-pixel test-coordinate shift and a
separate real two-pixel bottom clip. The original failure remains retained; the
isolated correction keeps exact clipping and whole-label assertions. No passing
result is inferred from host tests. Candidate49's Home visual test subsequently
passed, and the parent inspected its four unmodified light/AMOLED activity and
popup images. Labels, focus and texture appear consistent in those full-width
captures; they do not qualify the failing narrow large-text layout or motion.

The local storage move preserved all four generated Gradle cache entries while
relocating 171,212,800 allocated bytes to available memory-backed storage. Gradle
snapshots matched, the subsequent normal offline configuration succeeded, all 20
mapped file identities remained unchanged, and the workspace-storage guard
passed. This is filesystem headroom, not an APK-size reduction. After the UI host
stage closed, exact retirement of three redundant generated transform files
recovered another 151,912,448 allocated bytes. All protected files passed readback;
the raw runtime, source, reports and retained APKs remain available. The cleanup's
result records successful completion; its old interactive process handle was no
longer available on the resumed poll, so no original terminal receipt is invented.
The subsequently closed ARM intermediate cache retirement recovered 1,078,444,032
allocated bytes; its retained sources, outputs, receipts and 7,563 keepers passed
readback. Those intermediates will be regenerated for the next ARM build. Exact
retirement of nine closed historical benchmark executables and one duplicate
archive recovered another 38,281,216 allocated bytes, with all 277 regular
keepers, 18 existing links and proof receipts preserved. Original terminal
receipts exist for both later retirements. No user documents or app data were
selected.
One further closed ZIP parity test executable was retired, recovering 16,445,440
allocated bytes with its three-pass result, source and original logs preserved.
The separately proposed historical archive relocations were not executed.

Candidate48 uses local Kotlin-UI `40db2e79db80631e7313190d6818bcee2fed85e9`,
which integrates canonical `c8f4a394eed8cadad82d2f30a2e06c28c1f71731`.
The retained `smallthingz.ui.alldoc` namespace, shared Material color roles,
foreground grain and independent document-page texture are part of this source.
Reverb's previously inspected application revision is separate historical evidence;
it does not identify the latest shared-library revision.

The local candidate48 build succeeded. All 857 shared-UI JVM tests executed with
zero failures or skips. Gradle accepted the unchanged 795 app-test results as
up to date; those app tests were not re-executed in candidate48. The failed
candidate47 daemon-disappearance attempt remains recorded with its cause unknown.
Signed target/test APK payloads, signing identity, native libraries, input snapshots
and compiled test methods passed artifact/source verification. Both APKs and their
binding were copied to RD for physical validation. Nine subsequent phone checks
closed with eight passes, one fullscreen failure and no skips. The 34,973,748-byte
target is an unshrunk QA APK, not a release-size result.

Candidate48 includes the Home popup focus fix, fullscreen animation observations
that do not advance the animation clock, PowerPoint selection checks independent
of optional text prefetch, and worksheet request deduplication for an unchanged
viewport. Home keyboard focus and PowerPoint zoom/copy now pass on candidate48;
fullscreen still fails. Worksheet fractional pan, unchanged-viewport request
deduplication and exact native XLSX cell-range copying also pass. Three worksheet
captures retain populated cells after pinch and pan, but endpoint images do not
establish smoothness. Source46 passed ODT/EPUB copy, worksheet
telemetry, PDF scan/image color preservation, mixed PDF semantic rendering and
the visible-neighbor Retry regression. Those results do not qualify every format
or all loading, accessibility and responsive-layout states on candidate48.

Source49 additionally integrates published Kotlin-UI `f78460969850f73c9a2703772f5668ee49cd8e1c`
as local commit `7923f4660d47371d88cff6419482b788de2238fc`, with all 11 AllDoc
namespace files preserved. This newer integration is not part of candidate48.
Its staged UI-only host task passed all 870 tests with zero failures or skips,
including the 13 new header and panel methods. Candidate49 subsequently passed
798 freshly executed app JVM tests with zero failures or skips and assembled both
Android APKs. Signing and artifact/source closure passed on the same frozen inputs.
The signed target is 35,002,420 bytes (SHA-256
`6336bc3674a95e991bef923997f729a03eb61d80a8360618b3778b22f48311d8`);
this is an unshrunk QA build, not the optimized release-size measurement. The APK
contains the exact four expected native libraries and excludes OCR. Both APKs
were installed on RD's connected phone with app data preserved (original
110485/110486, closure 110487, release 35303). Physical qualification of this
newer pin remains pending.

Source49 also contains the reviewed Word metadata-only reopen and ODT paragraph
page-break/color fixes, plus a worksheet centroid allocation reduction. They are
packaged in candidate49 but not yet physically tested; no speedup is claimed for
the allocation change.
The new native source passed nine Word and eight ODT host tests, with exact
input and executable hashes retained. Android native compilation completed on
the third local attempt. Its first attempt stopped before compilation on the repository storage
check; the previous native artifacts were restored. The obsolete temporary alias
was retired and the verified Maven namespace moved to persistent build-cache
storage without duplicating its raw jar or modifying the guard. The second
attempt passed the unchanged guard and compiled the document JNI for host and
ARM64, but Cargo received SIGKILL during the renderer build. Its cause remains
unknown. The previous native outputs were restored and both failed attempts and
the raw renderer log are retained. The relocated runtime separately passed a
fresh offline resolution check for all 74 recorded dependency entries.
Before the third attempt, 544 closed host-compilation intermediate files were
retired, releasing 1,123,553,280 allocated bytes while preserving the linked test
executables and 442 keepers. Native03 then completed both producers with all owned
children closed. Its renderer is `da74216ef9502bfc69ca7085de6ad253fddf1c8f43eedad9f11bdcb29211c9ed`.
This does not establish the cause of the earlier SIGKILL or app/phone acceptance.
The Word path is restricted to a matching saved source at page zero, fit zoom and
a non-Original page appearance. ODT source text, UTF-16 selection offsets and
exported text/JSON retain their existing contracts. The native producer and Kotlin
wire decoder are now packaged together in the verified candidate49 pair; their
physical integration checks remain pending.

Source49 also repairs the semantic fullscreen Hide focus handoff and Access-page
paper material, with document paper remaining independent of foreground grain.
Bounded Word/PDF touch-selection fixtures preserve clipboard ownership. The
41 invalid JUnit return signatures found in the signed candidate48 test APK have
source fixes; candidate49 passed the complete compiled-signature audit, including
all 41 repaired methods. This establishes executable test shape, not a runtime
pass. None of these source
changes is a phone pass yet. PowerPoint Adaptive still retains authored colors
with low contrast on the guide's green text boxes; a pre-raster semantic-ink
proposal is separate from the frozen native09 build and is not integrated yet.

Three additional reviewed app fixes are now in source49: move worksheet scroll
thumbs inside its keyboard-focus outline, bind notice ink to the surface currently
being painted during theme transitions, and bind reader panels to the shared
window material. Four new Android regressions remain unexecuted. The source
annotation count is 1,674 after these additions and matches the signed APK audit;
candidate48's 1,660 count is historical.
The Settings switch border contrast discrepancy remains under shared-control
review rather than being hidden by weakening the existing assertion.

The latest measured optimized release remains 23,204,746 bytes, including
19,139,346 compressed renderer bytes, and predates native08. The 10 MB target and
a fivefold overall speed improvement remain unmet. Candidate49's QA APK contains
20,710,144 compressed renderer bytes, 4,324 more than candidate48; its total APK
grew 28,672 bytes. These are paired debug-artifact measurements, not a current
release size or isolated per-feature cost. The duplicate ZIP payloads do not offer
a newly justified release reduction: examples are already excluded and repeated
diagram notices already consolidated in the release recipe. Exact attribution is
in `source49-apk-size-evidence/summary.json` under the recovery directory.
All development and compilation
are local in the connected environment; RD is used for APK transfer and its ADB
phone. CM is not used for testing or installation.

Evidence: `.tmp/repair-20261126/recovery-20261126/candidate-validation-48-result.json`,
`source48-artifact-closure/closure.json`, `instrumentation-candidate48-binding.json`,
`source46-physical-results/REPORT.md`, `source48-physical-results/REPORT.md`,
`source49-native09-source-adoption.json` and `source49-junit-all-signatures-adoption.json`
under that same recovery directory. Candidate49 additionally records
`candidate-validation-49-result.json` and
`native49-signing-closure-handoff/parent-closure01/closure.json` (SHA-256
`5f5216a055dd4a752e29874b6c88a54e2373f4a44ad579525dd28e6b843e2603`).
Existing historical failures and receipts are retained.

## Historical candidate34 validation — 26 November 2026

Candidate34 uses local Kotlin-UI `fd5d38a736c2f3e658cc09844395bed176ecd43f`,
with 1,234 pinned inputs. It extends the reviewed `b23444c` integration below
with the shared `NativeModalSurface.bindSurface` API and an AllDoc namespace
adapter. Five outer floating surfaces now use the modal background material;
their child controls retain foreground grain. Document-page texture remains
independently configurable. This local shared-library change is unpublished;
owner coordination and rendered qualification remain pending.

The local Android native08 build passed. Its renderer is SHA-256
`f79a5bf28d858f9cf618f27b6f1221dfbdd0a9104c0ce1fe866658cd02c8eca5`.
Thirteen native host checks passed after correcting rejection of an inline
image's nonpainting hit-test record. They cover opaque PNG/JPEG pixels,
semantic paint, zoom, selection and print preservation, and conservative
fallbacks. The earlier 11-pass/2-fail result remains recorded. These are host
checks, not phone acceptance.

Candidate32 failed during shared UI Kotlin compilation because the validation
wrapper imposed a 1 GiB heap. Neither JVM test task was reached; its historical
XML counts are not new passes. Candidate33 uses the repository's 2 GiB heap,
one worker and the same local source snapshots. Gradle completed successfully:
795 app and 844 shared UI JVM tests passed with no failures or skips. Its wrapper
looked in the wrong UI report directory and returned a reporting failure; all
138 fresh UI reports exist at the build-directory location configured by the
root project. The original wrapper result remains preserved.

The packaged candidate33 test manifest then failed the exact-three-entry check:
AGP replaced the first maintenance entry with its configured ordinary test
runner. Candidate34 explicitly declares that ordinary runner first, followed by
the two unchanged maintenance entries. Its build passed with unchanged source
snapshots and the same cached JVM results. The actual APK manifest now passes
the exact-three-entry check. Target and test signing, production certificate,
alignment and payload-equality checks passed; the unchanged target APK is reused
without another byte copy. Artifact/source closure passed, and the signed pair
was installed on RD with the original caller and app-data directory identities
preserved. Both own empty fixture tasks were removed through their existing
maintenance entries, with unrelated tasks and data preserved.

Physical source34 results: opaque Word image/text pixels passed at 2× and 4×;
all nine PNGs were hash-verified and decoded, with parent visual review. The black
heading native-grid test passed exact whole-image and text/paper endpoint checks.
The positive PDF derivative benchmark passed eight initial and sixteen revisit
requests; initial median was 28.24 ms and reverse median 2.31 ms at width128.
These are different phases of one candidate run, not a release speedup comparison.

Real Home keyboard setup and initial fullscreen checks failed. Source review found
fixture errors (Recents instead of Library, and a nonexistent reading-area label).
Independently reviewed test-only corrections are applied for candidate35, unbuilt.
Original failures remain retained; no physical Home or fullscreen pass is inferred.
Pending checks include corrected Home keyboard/touch focus and light-label contrast,
fullscreen geometry, remaining Word heading zooms, PDF scan/image and baseline
comparisons, and populated-sheet pinch/pan retention and latency. The last measured release remains 23,204,746 bytes, including
19,139,346 compressed renderer bytes; it predates native08. Neither the 10 MB
target nor a fivefold performance improvement has been established.

## Previous local integration and physical evidence — 26 November 2026

The current source pin is `b23444c8d75dc482608422b028116b7ca194d323`, integrating
published Kotlin-UI `ddf2ae1941185b73bec8901d6e6a9d2eba4f7a7a`. All 1,232
pinned inputs match the reviewed tree. The retained `smallthingz.ui.alldoc`
namespace and shared foreground grain changes remain intact. Reverb's separately
observed source revision remains recorded as its own provenance: app `f4445087`
consumes UI `ff6a592e`, not this newer checkpoint. The source bundle and pin
update passed; compilation and rendered qualification of this update are pending.

App sheets now use the public sheet factory; retained Find and Sort menus receive
the complete shared color scheme before style equality can skip a repaint.
Four local modal-test expectations were corrected to the published background-fill
contract; their earlier failures remain recorded. Candidate24 passed 794 app and
829 shared-library JVM tests with no skips and assembled debug/test APKs. Its
signed pair is installed on RD with unchanged app-data directory identities and
the original caller restored. This is not a blanket rendered-UI acceptance.

Candidate25's bounded Word reference-dimension retention passed the same physical
test that failed on candidate24. It avoids a native reread after raster eviction;
it does not establish a fivefold speedup. A subsequent mixed-page-size review found
an aspect fallback defect. Target26 failed the new physical regression with
the same test28 APK retained for the target28 comparison: after semantic fit,
the landscape page became portrait (0.7728571 expected, 1.2939001 observed).
The same test28 APK passed on target28 (1 test, zero skips, 1.478 s),
including subsequent zoom and palette changes.

The prior target28/test30 pair used UI0e76/6662 and native06. The preserving
update verified unchanged package UIDs, app-data directory identities and caller
across all three snapshots. The Filter shared-fill correction is installed.
The earlier exact-color failure remains retained. The category-focused test30
passed (1 test, zero skips, 3.551 s); all six captures passed hash and full PNG
decoding. Light/dark popup text and focus rings are legible, and foreground grain
remains unchanged with page texture off/on. The synthetic light anchor's outer
background is black, leaving its floating label poorly contrasted; real Home
palette, natural focus and keyboard behavior remain unqualified.
The zoomed Retry route previously delivered DOWN then
CANCEL: the viewport took the button's release. The source fix and three gesture
regressions are compiled and installed. The real route recovery passed on
target28 (1 test, zero skips, 2.201 s): touch Retry reached Ready, drew the
recovered source pixels and updated accessibility state. Drag takeover passed;
two broader gesture fixtures failed and have source-only test repairs awaiting
compilation and physical checks. The separate
selection-cancellation regression passed on candidate24.

UI6662 integration preserves the 15 AllDoc/shared-grain paths and local modal
oracle. Candidate28 passed 794 app and 836 shared-library JVM tests without skips.
Candidate31 passed 794 app tests and produced signed debug/test APKs with the
paired PDF worker update and exact-dimension cache. It is staged on RD, not
installed. These build results do not establish rendered or performance acceptance.

The ordinary fullscreen test30 has not run: its host task parser rejected this
phone's activity-history format before instrumentation. The original failure and
fresh activity/recents reports are retained for a parser correction. No phone
input was dispatched, and the caller remained unchanged. This is a test-harness
compatibility failure, not an execution or device authorization restriction.

Development and compilation stay in connected `/workspace`; RD's ADB phone is
authorized for coordinated testing. CM is not a test device. Earlier execution
holds below are historical records, not current blanket restrictions. Preserve
genuine access controls, device ownership, source documents and app data.

## Earlier local candidate — 26 November 2026

The source pin is local merge `ea3028e31ef7b56f366fb397a94d554df89ed4d3`,
incorporating published Kotlin-UI `a0a12a5a72ec26c8a6f27c2fc40fe2650ccd9e36`.
It records 1,199 build inputs and 25 attribution sources. All 15 retained AllDoc
namespace delta paths were preserved. Reverb provenance remains recorded
separately in `third_party/native-ui/source.json`; this does not claim Reverb
consumes AllDoc's local merge. The newer published `5731b48` delta is under
separate review while this candidate's inputs remain fixed.

Current candidate validation executed 794 app and 780 shared-library JVM tests
with zero failures or skips, compiled both instrumentation suites, and assembled
release/debug/test APKs. Its first full lint daemon disappeared; that failure is
retained. A separate 1 GiB build JVM completed full lint with zero errors and
204 warnings. A follow-up candidate includes removal of unused
cover metadata scans and short format-test selection. The candidate02 debug/test pair was installed on RD with unchanged UIDs and
app-data directory inodes. One physical Word semantic rendering test passed;
its optional PNG-output fixture failed before rendering and is being corrected.
Broader rendered and all-format qualification remains pending. Native Android compilation succeeded locally with
one compiler job and the existing fast optimization profile.

Development and compilation stay in the connected `/workspace` environment.
The user's latest instruction authorizes RD's connected ADB phone for testing;
CM is not a test device. Historical execution-hold statements below are records
of earlier checkpoints, not a current blanket restriction. Preserve genuine
access controls, shared-device ownership, source documents and app data.

## Earlier source integration — 26 November 2026

AllDoc pins local merge `6dfdb2daa4f6ab880f32753e200ee77517b524c2`,
combining the retained AllDoc changes with published shared UI
`50fb054eb20f9f903fe4159bc7497e83aa9db4b9`. This includes the actual Reverb
UI gitlink `a9d8874f8c7934e3019d119d905e277340c0747f`, observed in Reverb
`d635b2b2861d5102a8c29b6a498f35bd9dce01b2`. The pin distinguishes that
observation from the newer shared upstream. All 14 AllDoc delta paths remain
unchanged, including foreground grain independent of document paper texture.

The source pin includes 1,179 build inputs and 25 attribution sources. The
updater requires `--reverb-ui-commit` separately from `--upstream` so adopting
a newer shared release cannot incorrectly label it as Reverb's current gitlink.
The new full source bundle and prior source bundles remain available locally.

Build and physical qualification are pending for this integration. The earlier
`54711ca`/`d743` APK was installed on CM with its exact hash verified; that does
not qualify this update or establish all-format selection or performance.
Development and builds remain local; existing execution holds remain in force.

The shared Launcher outline update is available without changing AllDoc's Home
identity: AllDoc's associated UI-library view supplies background-only palette
grain, which the new generic launcher does not provide. Its accepted artwork,
adaptive mask and foreground remain intact; no local duplicate is introduced.

The preceding `068f41d`/`d6e2` checkpoint passed 778 shared tests, both Android
fixture compiles and release assembly. Its final lint daemon disappeared with
an unknown cause; the failed result and terminal remain preserved in
`.tmp/cloud-qualification/latest8bf-ui-validation-20261126/`. It was not packaged
or installed as a successful candidate. The upcoming qualification includes the
selection-handle accessibility fix and this reviewed shared revision.

## Previous 972 integration

AllDoc now pins local merge `d7431dee0905320d6bc78ce27e0b06fbf0342263`,
combining its retained `111a7da` changes with published UI
`97230768ade93320a3b2642c2264763207bf1d7d`. The observed Reverb work reference
`71d6b12489f597382bb56de2e5f7fbbb28aa14a0` uses that published UI revision.
All 14 AllDoc delta paths, including Home identity grain, are preserved.

The source pin covers 1,174 build inputs, including the foreground exporter
and `scripts/generate_reverb_brand_plate.py`, plus 25 attribution sources.
`scripts/update-native-ui-pin.py` creates the full source bundle, records an
explicit reviewed integration and regenerates notices. The original Reverb
provenance remains historical; the latest observation has its own pin field.

This source update does not establish build, CM installation or all-format
UI/selection/performance acceptance. Development and builds remain local.
The native compiler and instrumentation execution holds remain unchanged.

## Historical a93 integration

The current integration is `a93de6a1d6460caaf85f296c5e3aa03f5961f687`, merging
local UI50 `50aa741a0d1569f6a9c47b667860dff41af7fae7` with published
`kotlin-ui/main` `a10ad7493871642d1495bc607459483b38247f31`. The merge retains
the local swatch/slider grain and shared scroll-indicator painter unchanged;
the painter's authored identity remains UI50. Upstream adds the segmented-chip
factory, pinned-dialog layout changes and foreground-resource exporter.
This is a local integration, not a shared-main publication. No UIa93 build or
runtime acceptance is established.

The last verified Reverb reference remains app
`57c635c7d519e3bd9ba788111590c83a5ccd16b4` with native-ui Git link
`db6c8be6115541010d6d682c2307d0df157fbf4d`. That is ancestry/provenance; neither
Reverb consumption of a10ad nor consumption of this local merge is claimed.

`NativeScrollIndicatorPainter` now shares the existing horizontal indicator's
opaque-mask/SRC_IN/SRC_ATOP treatment with the vertical indicator and AllDoc's
worksheet thumbs. Callers keep their geometry, underlay-aware ink and input
handling. Foreground grain comes from the app palette; document paper remains
independently configurable. The existing Android fixture adds fractional-edge,
alpha, color, Canvas-state and foreground/background-independence assertions.
An interior alpha115/255 property checks for double attenuation with an explicit
8-bit rounding allowance. These pixel assertions have not been executed.

The selected-swatch badge fix from e40 remains. Installed APK3ebf had a scoped
physical Settings check: document Paper OFF/ON/OFF, unchanged textured badge and
app foreground patches, restored Settings/Home pixels apart from the clock,
exact incoming caller return and release. This does not qualify every theme,
fractional edge, animation or the new painter. Its review is
`.tmp/cloud-qualification/db6-e40fa77-60d6052-apk-review/qualification-settings-through8-addendum.json`.

`third_party/native-ui/source.json` binds this integration's 1,155 actual build
inputs, including the explicit committed exporter outside `src/`:
`scripts/foreground-resource-exporter/ExportNativeForegroundResources.kt`.
The 25 attribution inputs remain unchanged. Merge/input-binding preparation is
under `.tmp/cloud-qualification/a10ad-integration-20261126/`; targeted controls
review is in `.tmp/cloud-qualification/a10ad-controls-review-20261126/REVIEW.md`.
This source inventory does not establish generator execution, generated-resource
linking or runtime behavior.

The latest installed APK is ca191, built from app
`2795f9453e23609cdd7e53843a2ac82705207417` and UI50, installed through
install327 / FULL32830. That installed checkpoint does not qualify UIa93.
The never-installed worksheet candidate273f and latest360 candidate6a2e
remain preserved as verified RD recovery copies; their obsolete local APK
duplicates were retired after ca191 was installed. Their archives and receipts
remain local. The recovery binding and result are under
`.tmp/cloud-qualification/obsolete-uninstalled-apk-storage-20261126/`. The original native
compiler execution HOLD remains unchanged: no rustc/Cargo/native build, alternate
compiler/path or bypass is authorized by this UI integration. Historical records
below retain the scope and state of their own checkpoints.

## Previous 099 checkpoint and retained evidence

This checkpoint adopts verified published `kotlin-ui/main`
`5808c65d5d5b8c6ecc9eb003521384b5d4c98e84` through local merge
`ddab978c84e414caeda29ac2dab61942c2b47010`, whose parents are previous local
`5a9f8ae2c5051bfe81abb8023a6451249573bdcd` and published5808.
The current pin is `099eec113c8edfff0debd0255536bccb2018ae2c`, retaining the complete
d5ea552 lineage and cherry-picking published
`8a1784e2a700e6a4b8daece65cc34e9a7d884987` with `-x` provenance. Only an initial
key DOWN may acquire a keyboard gesture; the existing owned-repeat, UP, pointer
and lifecycle behavior is unchanged. The four standalone `tools/qa/fresh-keydown/`
files remain outside production and Gradle source sets. No build or test was run
for this adoption; the published host evidence does not qualify Android dispatch.
Earlier horizontal/vertical indicators, gutters, slider grain, status viewport and
contrast fixtures remain unchanged.
Neither the local merge nor the follow-up is claimed published upstream or
consumed by Reverb. No remote push was performed.

The independently verified published Reverb reference
`refs/heads/work/ui-consistency-20261124` points to
`62fe697ec1c0a0a9ec9987d5d30faad1a891195c`; its `native-ui` Git link is exactly
`5808c65d5d5b8c6ecc9eb003521384b5d4c98e84`. These fields identify that published
branch, not Reverb's older `master` or this local integration. Earlier published
943a/c9ee365 and other consumer bindings remain in their historical records.

The adopted tree is `951f33d5521f6ac765f2578cfb70c6dfcd9e309c`; production
`src/main` is `0753feb5e989057b1e88038454954dd25c9d49b2`. All 1,306 committed
blobs, 1,135 exact build inputs and 25 unchanged attribution inputs were checked.
The existing checkout `/workspace/ui-checkpoint-review-9807e39/source` is reused;
its directory name does not identify its revision. Stable app-owned output is
still `build/native-ui`.

`third_party/native-ui/alldoc-099eec1.bundle` contains complete history without
prerequisites, advertises `refs/heads/integration/alldoc-published5808-local`,
and is 2,929,381 bytes, SHA-256
`5cfdee1c9df2907d89602c05be2c722fbec60165c2b2eb8ac13ee39b33dc4d04`.
It is a local-integration bundle, not a published-main/Reverb-consumer bundle.
Historical bundle working copies are consolidated as documented below; frozen evidence remains unchanged.

## Retained local changes and current scope

Published5808 has ten changed paths relative to published943a, disjoint from
the four prior local paths. Merge ddab preserves these four files byte-for-byte:
SliderPaint, SliderDotGrainIntegrationTest, TextSurfaceContrastTest and
AllDocStatusViewport. Authored `f4a58e28124032eb2cbd504e8cdd3ceba9ae39c2` was
based on publishedef13240; `7be81a0dee311e901db7133fe8920d08d73a1780` supplies
the conservative-raster contrast fixture, and 5a9 supplies the status viewport.
Their original ancestry and reviews are retained, with no duplicate implementation.

Published5808 adds an optional physical-right scroll indicator and Reverb
bindings/fixtures, with a default/copy field in NativeUiAppearance. AllDoc Home
uses a stock RecyclerView and Catalog a shared vertical viewport, so adopting
5808 does not automatically bind an indicator on those app surfaces.

Earlier local cdda added NativeScrollIndicatorScrollView and its fixture.
Earlier e391d35 added a shared content-gutter calculation and permits measurement
overrides. App `54c7ca440bcb5feb4ae55349eae8421a8e706562` applies the shared
indicator to twelve scroll containers, with stable editor and Jump-dialog gutters.
The full source review packet is
`.tmp/cloud-qualification/foreground-scrollview-coverage-bc05376/v2/`.
App688/e391 subsequently passed 758 shared and 66 affected app JVM tests,
Android fixture compilation, release assembly and app lint. Those results do not
qualify the new horizontal implementation or complete physical acceptance.

Current app `cf72d3507c5be74c128a9d4362649a6e3653b616` replaces the two enabled platform
horizontal thumbs in text/table/source and diagram-image hosts. It binds app
grain independently of the actual document-paper underlay, reserves a physical
bottom gutter, and retains table offsets, image measurement and selection input.
The common component is `smallthingz.ui.scroll.NativeScrollIndicatorHorizontalScrollView`.
Frozen review packets are `.tmp/cloud-qualification/horizontal-scroll-indicator-e391/`
and `.tmp/cloud-qualification/horizontal-reader-indicator-688-draft/`. The horizontal
changes still require fresh build and rendered qualification.
The adapter uses the existing platform ScrollView engine for input, focus and
accessibility, the published5808 indicator geometry, and common foreground grain
and contrast. It replaces the platform thumb artwork with a visible palette-bound
passive indicator; it does not replace scrolling or implement thumb dragging.
The app commit `f206b7eafe7660db8a2cd63ee9a3db0bb3d335c1` binds the selection
popup scroller to app palette and actual painted-underlay updates before the
style fast path. Hide clears the retained scroller reference. Shared and app
fixtures are source-reviewed; their software pixels/attached PixelCopy/root taps,
accessibility and focus assertions still need execution to establish behavior.

The preceding app margin correction `30ed78ffd1e623d68fc064eff794ada9e5b69861`
updates the reader status route and fixture. AllDocStatusViewport continues to
compose existing shared viewport/pointer/scroll/accessibility APIs; the route
composes status bodies/actions and binds admission after visibility. The four
retained local shared files and both reviewed margin app files are unchanged by
this pin adoption. Document page appearance remains independently configurable;
app foreground grain follows the app palette/preset. Native renderer, supported
formats, compiler profiles and the selected-text accessibility fix are unchanged.

Current pin evidence is in `.tmp/cloud-qualification/control8a-adoption-bf65be0/`.
Earlier d5 pin evidence remains in `.tmp/cloud-qualification/horizontal-indicator-integration/`.
Earlier e391 pin evidence remains in `.tmp/cloud-qualification/foreground-scrollview-coverage-bc05376/integration/`.
Earlier adoption evidence remains in `.tmp/cloud-qualification/ui5808-thumb-adoption/`.
The object-only merge packet is in `.tmp/cloud-qualification/ui5808-offtree-merge-preparation/`;
the exact thumb source/review packet is in `.tmp/cloud-qualification/selection-scroll-thumb-draft/`.
Prior status, margin and contrast evidence remains in its original directories.

## App-owned build outputs

AllDoc now configures `:native-ui` outputs under its own `build/native-ui`,
rather than creating a new `build/native-ui-<commit>` tree for every pin.
The library projectDir and exact file-set/SHA-256 source checks in
`scripts/native-ui.settings.gradle` are unchanged. This does not redirect
outputs into the shared checkout, move old outputs, clean caches or change
compiler profiles. Ordinary Gradle input tracking determines reuse; no measured
build-speed, APK-size or storage saving is claimed from this source-only change.

Future validation and freeze collectors must explicitly use the stable path
for test XML and lint partial/vital reports, with no old-directory fallback.
Each checkpoint must retain its actual source/pin hashes and task outcomes;
surviving XML from an unexecuted task is not new evidence. Complete output
freeze and reader closure before a later pin reuses this mutable directory.
Previous versioned outputs and frozen reports remain historical evidence.

## Qualification boundary

The original dced860/be44 graph21168 failed in shared units: 749 tests, one
failure at the obsolete flat-ripple equality assertion (white ink alpha40
expected versus alpha39 accepted by the conservative range). Its original XML,
logs and bindings remain frozen under
`.tmp/cloud-qualification/slider943-dced860-validation/failure-evidence.tar.gz`,
SHA-256 `238bbd11e004bdff9a5ffdd16ce97a9649c3e648b313d5d708a18a7f9af4bccf`.
That failure does not demonstrate a lost-contrast product regression. The later
reviewed contrast fixture retains production bounds and checks independent raster
models, accepted-opacity prefixes, maximality and exact endpoints.

The f682495/UI5a9 graph54006 subsequently completed successfully: 751 shared
and 66 app tests, both Android fixture compilations, release assembly, and app
lint with 0 errors and 206 warnings. It closed before current source adoption.
Its unpackaged freeze has 223 members in
`.tmp/cloud-qualification/reader-status-f682495-validation-freeze/build-evidence.tar.gz`,
SHA-256 `e26cd5ee75303161f1f5eafb46930a850e760747c41df7c0414a8a93711439fa`.
No f682 APK was packaged or signed. Compiled Android fixtures were not executed,
and that app lint result is not blanket shared-library lint clearance.

The current combined margin/thumb/published5808 checkpoint still requires fresh
shared and app tests, both fixture compilations, release/lint, artifact audit and
bounded physical verification. Earlier f682 results do not qualify this newer
tree, and no current passing graph or physical execution is claimed here.

The fe764d2/UI888 graph66697 and its package, audit, transfer and evidence writers
closed before this adoption. The app's selected-text accessibility fix remains
unchanged. Signed131381d0 belongs to fe/UI888; installed801 and rollback777 retain
their original source and physical evidence bindings. The superseded never-installed
3d signed bodies were separately retired with their source/archive/receipts retained.
This adoption performs no build or phone action. Future shared/app JVM checks,
Android-fixture compilation, release and app lint must use this new checkpoint.
The two retained slider fixtures were previously compiled on c10/UI888, but not
executed; that evidence does not compile or qualify this changed shared tree.
Their detached owners do not establish animated-frame timing or GPU behavior.
Selected-text accessibility and all new candidate runtime acceptance remain pending.
Physical observations of earlier APKs remain separately bound.

The app lint report does not aggregate shared dependency incidents. Historical
upstream findings and failed runs remain recorded; this source-only adoption
does not establish their current count or resolution. No suppression, new shared
lint success or whole-library/runtime readiness is claimed. Original failures,
archives, user documents, source changes and genuine holds remain preserved.

## Consumer entrypoint provenance at this adoption

`app/src/main/AndroidManifest.xml:5-6` applies `Theme.AllDoc` to the launcher.
`res/values/styles.xml:2-6` uses the shared light window-background alias;
`res/values-night/styles.xml:2-3` uses the shared AMOLED alias. The API29+
`res/values-v29/styles.xml:2-6` keeps the same Base inheritance and disables
platform force-dark. No app API31+ splash override exists: startup uses the
inherited platform splash path. Saved app mode opposite to the OS at startup
remains physically unqualified; no speculative splash fork is introduced.

`ReaderModel.kt:634-638,1077-1080` retains and loads saved app appearance.
`NativeReaderTheme.kt:81-101` resolves explicit/system mode through
`ReverbDesign.appearance.colorScheme`, preserving the tint preference and app
paper separately. Shared `ReverbDesign.kt:17` inherits NativeUiAppearance.Default;
`NativeUiAppearance.kt:23` selects NativeDefaultColorScheme. `MainActivity.kt:164`
installs NativeReaderApp; `NativeReaderHost.kt:641` applies effective appearance
before route binding. `NativeReaderHomeRoute.kt:175-186` paints the Home backdrop
and passes the shared pageControls palette to controls. Document preview colors
remain sourced independently from effectivePreviewSettings. Existing shared
AllDocAppearance delegates foreground paint to NativeForeground; document paper
is not used to disable control grain. No entrypoint source change was needed.

## Previous integration evidence

This integration passed independent source, offline-bundle and attribution review.
Source `4bab1d99b02b5a6cf59c641589b417f632f85a82` built successfully: 761 JVM tests
passed, 17 were skipped, Android fixtures compiled without execution, and release
lint reported 0 errors and 208 warnings. Signed ARM64 APK `681ff088` is 24,004,461
bytes; its payloads, signature, alignment, R8 mapping and observer removal were
independently verified. Bounded physical Home and fraction-selection checks passed;
fresh fraction Copy/Paste also passed: the selected numerator `y` and denominator
`2` appeared as `y/2` in Find. The query and keyboard were dismissed, the owned
source remained unchanged, and the caller activity/task was restored with a
different window. Landscape, large text and broad gesture behavior remain
unqualified. Shared changes generalize the surface preset for
Reverb's light-theme grain and reuse exact sRGB channel conversions. No selection
grip placement code changed; the two AllDoc namespace files remain unchanged.

Diagnostic candidate `3d` / source `a3228b9f321bf23e599b930362fcb848f20f1777`
remains bound to UI `48f9d85e50b14a192a3150a6be04b1a89cec7590` / `5cc193a`.
Its source manifest and notices remain recoverable from that app commit. UI48 is
preserved under `preserve/alldoc-a322-ui48f9d85` with existing offline bundle
`third_party/native-ui/alldoc-48f9d85.bundle`, SHA-256
`3e3c493423a77859aa7c82d8ca8a6a52883833c3af0c4e5a9cfcc1d899337bbe`.
The following earlier build and physical results also belong to UI48, not this
new integration. No general compound-formula or RTL credit is claimed.

The combined release build passed on AllDoc source
`e0cc2c14eeffb0d33c32476d69bae3f44d08109a`: 750 JVM tests passed, 17 remained
skipped, Android fixtures compiled without execution, and release lint reported
0 errors and 208 warnings. The signed ARM64 candidate is `79347e36` (23,922,541
bytes); its payload, signing identity, notices and R8 mapping were independently
verified. A preserving physical update retained app data and signing identity.
Home and Settings rendered correctly in the bounded portrait visit. The owned
fraction-selection check still failed: its leading grip covered the denominator.
The document and exact caller scene were restored. These observations do not
qualify modal motion, landscape, large text or general selection behavior.
Source35 / APK `cbb69754` was built against UI
`e644727afcb474b4e223f040649a22889cabb7af` on `dd0f213`; any physical evidence
for that APK does not qualify this newer UI. That library commit remains under
`preserve/alldoc-source35-e644727`, with self-contained rollback bundle
`third_party/native-ui/alldoc-e644727.bundle`, SHA-256
`cf9ab5746745548a9c6b1e7c8e88b9c2b094f092ca2eb3e91469e14d0ec40b73`.
Its exact manifest, notices and generator remain in AllDoc source35 commit
`35aded988308a19a94315a528788e2132f269d68`.
Historical APK qualification using `1f300fa` does not qualify this newer library.
The original commit remains under `preserve/alldoc-qualified-1f300fa` in the shared
checkout. Its self-contained `third_party/native-ui/alldoc-1f300fa.bundle` remains
for qualified rollback, SHA-256
`48bdc4e13503739f1d7e18f582f18e4b98e7c0a3cc62de18214706a9085ac26c`.
The original source manifest and notice bytes remain in AllDoc commit
`00b6321057e5fa607f0bc729e402fe49272d036c`; retain that provenance with rollback.

The default source directory is `~/kotlin/native-ui-frozen/<revision>`. Use
`-PnativeUiDir=/path/to/native-ui` or `NATIVE_UI_DIR` to reuse any exact checkout.
Use the offline reconstruction below to prepare the exact shared checkout once.
Application-specific components belong in `smallthingz.ui.alldoc` inside the
shared library, with common and Reverb components reused for presentation policy.

For an independent checkout, the tracked bundle supports offline reconstruction.
Run from the app root and preserve any existing revision directory.

```sh
(
  set -eu
  # Read the current pin; do not substitute a historical bundle or branch.
  pin=$(python3 - <<'PY_PIN'
import json, re
from pathlib import Path
source = json.loads(Path("third_party/native-ui/source.json").read_text())
revision, tree = source["base_commit"], source["source_tree"]
name, digest = source["bootstrap"]["bundle"], source["bootstrap"]["bundle_sha256"]
assert re.fullmatch(r"[0-9a-f]{40}", revision)
assert re.fullmatch(r"[0-9a-f]{40}", tree)
assert re.fullmatch(r"[A-Za-z0-9_-]+\.bundle", name)
assert re.fullmatch(r"[0-9a-f]{64}", digest)
print(revision, tree, name, digest)
PY_PIN
  )
  read -r revision tree bundle_name bundle_sha <<EOF_PIN
$pin
EOF_PIN
  bundle="$PWD/third_party/native-ui/$bundle_name"
  directory="$HOME/kotlin/native-ui-frozen"
  checkout="$directory/$revision"
  printf '%s  %s\n' "$bundle_sha" "$bundle" | sha256sum -c -
  test ! -e "$checkout"
  test ! -L "$checkout"
  mkdir -p "$directory"
  stage=$(mktemp -d "$directory/.native-ui.XXXXXX")
  trap 'rm -rf "$stage"' 0
  git -C "$stage" init --quiet
  git -C "$stage" remote add origin https://github.com/SmallThingz/kotlin-ui.git
  git -C "$stage" bundle verify "$bundle"
  bundle_ref=$(git bundle list-heads "$bundle" | awk -v revision="$revision" '
    $1 == revision { ref=$2; count++ }
    END { if (count != 1) exit 1; print ref }
  ')
  test "$(git bundle list-heads "$bundle" "$bundle_ref")" = "$revision $bundle_ref"
  git -C "$stage" fetch --quiet --no-tags "$bundle" "$bundle_ref"
  test "$(git -C "$stage" rev-parse FETCH_HEAD)" = "$revision"
  test "$(git -C "$stage" rev-parse 'FETCH_HEAD^{tree}')" = "$tree"
  git -C "$stage" fsck --full --no-reflogs "$revision"
  git -C "$stage" checkout --quiet --detach "$revision"
  mv -T --no-clobber "$stage" "$checkout"
  test ! -e "$stage"
)
```

The app entrypoint uses native View routes for Home, settings, documents, text,
worksheets, selection and notes. Legacy Compose screens and their adapters have
been removed from production source. The app no longer applies the Compose compiler
plugin or declares Compose UI dependencies. Activity, lifecycle and paging use
their native Android artifacts.

Activity's navigation-event metadata carries binary Compose annotation references.
Those annotation definitions stay on compile classpaths; `runtime-annotation` and
`runtime-annotation-android` are excluded from runtime classpaths. A fresh resolved
debug/release inventory and APK inspection must verify the resulting graph and
packaged classes. Source retirement alone is not build, rendered-device or behavior
qualification; retained native tests cover the migrated interaction contracts.

The bundled native UI notice is generated from the pinned library LICENSE and
SOURCE provenance documents, including shared icon records and the original
AndroidX copyright header. AndroidX Material Rounded 1.7.8 retains Apache-2.0;
Reverb OneShot/ExportRange domain artwork retains GPL-3.0. Both license texts
and source/ownership records are included without a blanket relicensing claim.
`verifyNativeUiNotices` checks its exact bytes before app builds. The About
Licences action has been removed at the user's request; attribution assets and
restoration of an already-open catalog remain intact. After an
intentional source/provenance update, regenerate it with:

```sh
python3 scripts/native-ui-notices.py --source "$HOME/kotlin/native-ui-frozen/e391d35514f9b3fdc894b6ffe35ca46a8d9ff93b" \
  --pin third_party/native-ui/source.json \
  --output third_party/native-ui/assets/native-ui-notices.txt
```

## Fraction handle placement

Physical observation on diagnostic APK `3d3a6ce6` / source `a3228b9` retained the
selection failure: the full leading artwork is 116 pixels wide. Stacking it hits
the following whole text holder at y=510; placing it beside the trailing artwork
would start at x=-24.10079 and is rejected after viewport fitting. Operations
220/222 record finite geometry only. The owned 307-byte TeX source was unchanged,
and operation229 restored the exact caller before operation230 released the turn.

Candidate `681ff088` adds a bounded adjacent-pair fit when the single-grip candidate
clips horizontally. Both complete artworks and their swept obstacle rectangles
must remain clear. Logical selection anchors remain unchanged. For accepted pairs,
a horizontal mapping frozen at DOWN maps the visible edges to themselves and DOWN
to its original logical anchor; MOVE and UP share that map. This keeps text at
both edges reachable and preserves stationary and move-return gestures. Exact-edge
DOWN or invalid/degenerate geometry retains ordinary grab translation, since one
pointer location cannot simultaneously preserve a different anchor and recover an
edge. Other handle placements retain their existing drag behavior.

The opt-in finite numeric observer now uses schema2 for pair outcomes; historical
schema1 collectors cannot qualify this source. Production builds default to the
observer disabled; the tag and observer class are absent from the actual `681ff088`
DEX. In physical operation237, the denominator stayed readable with both grips
below the fraction and clear of the next text row. Stationary touches on the leading
and trailing grips (238/241) retained the identical selected-view PNG. An entirely
on-screen leading drag from x58 to x20 (242) reached the first numerator character.
Back243 restored the original reader image; source bookends235/244 matched the
307-byte original. Operation249 returned to the same caller activity/task, with a
different window identity; release250 succeeded. This visit did not test Copy/Paste,
same-gesture move-return, release-only movement, RTL, or far-right cross-text reach.
Retained receipts and exact screenshots are in the candidate's qualification record.

## Historical bundle recovery

Twenty-one redundant historical bundle working copies were retired to recover
50,483,200 allocated bytes. Their exact original bytes remain reachable in app
commit f9a0f2d92e2d8804fda01cdf727c4123d087d326; no Git history or objects were
removed. The manifest third_party/native-ui/retired-bundles.json records each
path, blob, byte count and SHA-256. Recover one into a separate destination:

    git show f9a0f2d92e2d8804fda01cdf727c4123d087d326:third_party/native-ui/BUNDLE_NAME.bundle > /chosen/recovery/BUNDLE_NAME.bundle

Replace BUNDLE_NAME with a manifest entry and verify its recorded SHA-256.
The current d5ea552 bundle, installed e391d35 binding and eight explicit
rollback/held/diagnostic bundles remain on disk. Historical branches that are
not ancestors of the current UI pin must be recovered from their recorded app
Git blobs; the current UI bundle is not a substitute for those branches.
Current builds consume source.json and the verified UI checkout. They do not
regenerate retired historical bundles. This cleanup changes no app code,
formats, native binaries, compiler profile, user files or signing identity.

2026-11-27 continuation: core95 original-path generated artifacts retired in actual parent0a9af4/session39706→0f4b36 exit0 (640471040 allocated bytes). Independent core04 test keeper verified d73831, current/rollback/source/protected readbacks preserved. Failed allocation-only preflight88d0e0 retained; content/inode/timestamps unchanged, cause unknown. Four Markdown material fixture teardown patchc993657c adopted2f5523, unbuilt and no runtime claim. Local controlled mirror preparation begins; no RD compilation.

2026-11-27 local continuation: controlled-core actual8f0cbd/36179→afd9fe PASS adaptive_lazy_font_worker_geometry, 24 selected host passes including ODT8/core14/fontdb1. Owned descendants closed; minimum overlay139096064/SHM197742592 above134217728 floor. Executable69800d14 preserved by same-inode move46fd05/verifye038a8; failed keeper predicate db8bd0 retained and corrected for exact Cargo rlib test identity. Generated controlled mirror retired5f47ca after4855-entry proof; source/keepers untouched. Two historical bundle pairs consolidated502652 preserving all paths/bytes (+7208960 overlay), eight historical evidence archives losslessly offloadedb12ace (+32264192 overlay); single-archive fallback unused. Latest-published-base0b30641+private scrollbar6e027 adopted69e42c and verified312902. Runtime QA projection16d8ae adopteddcfa0f (1712 app +4 shared =1716 selected Android methods), UI880 binder58fb3a ready but unexecuted pending closed-cache cleanup. PDFNormal grip fixture6429ff9e adopteda53874; actualsource50 first-expansion failure112929 remains failed with cause unproved; no production/PDF mutation, no unchanged rerun. Shared publication/rendered acceptance and5x/<10MB goals remain open.


Local continuation: UI6e027 executed 880 tests in 145 fresh reports, zero failures/errors/skips; guard and descendants closed (6e95e0). App JVM/native/physical qualification remain separate. Native10 Deck5 and Office1 passed (7e8596,946fee), both host libtest opt-level2; tested binaries preserved by verified same-filesystem keeper moves. Selected host total30 including prior ODT8/core14/fontdb1/controlled-core1. RD source51 Home and Word zoom/text passed; Markdown resize-anchor check failed at ReaderMarkdownTest108 and remains under diagnosis. No latest-source52 physical readiness claim.

Native release witness first attempt failed before timing pairs: Cargo worker-build command received SIGKILL, final-link execution and cause unproved; both storage floors held and owned descendants closed (983d59). Completed release dependencies remain warm. To reclaim memory-backed storage, three closed libtest binaries were losslessly archived and decompressed-hash verified (946d9f), freeing 225,513,472 measured bytes. Additive gzip lookups replace current raw-path availability; historical receipts are unchanged and raw verifiers require explicit restoration. Current production/test changes also include the actual sibling-order selection-notice guard and stronger Markdown reflow/Recolor/Keep/Auto test oracles; no new physical qualification is claimed.

Local continuation: the independently reviewed four real-document cross-element Copy tests were adopted (8119b4; +4 Android methods, unbuilt). They cover PDF lines, DOCX paragraphs, XLSX cells and PPTX shapes with exact authored clipboard literals and conditional restoration. The source51 compact error-sheet visibility failure remains a failure; its test now waits for the same fully visible panel to settle on distinct frames, retains all Close assertions, and records clipping geometry (9b77aa; unbuilt, no production fix claimed). Closed failed host-release intermediates were retired locally (a473b0; 505 generated leaves, 861065216 allocated bytes; source, keepers and rollback verified). Local ARM64 native10 build started under the storage guard (2aa656/session8974); host latency/operation evidence and 37 Merman cases remain open. RD device work remains with Kuhn.
