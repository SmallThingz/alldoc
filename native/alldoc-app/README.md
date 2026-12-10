# AllDoc terminal text preview

Run the [patched upstream preparation](#patched-upstream-build) first. All Cargo
commands below run from the prepared root, not the source checkout.

Linux terminals can use the same Home and semantic Reader without an Android
picker or clipboard service. This is text preview, not Word page layout.

```sh
cargo run --manifest-path native/alldoc-app/Cargo.toml --profile terminal-release \
  --features terminal --bin alldoc-terminal -- --open /local/notes.rtf --open /local/report.docx
```

Use app-controlled regular files, not provider URIs or concurrently replaced
paths. Up to four explicit files are decoded by one startup worker before the
terminal is acquired. An initial failure opens no Reader. Later failures appear only when chosen,
and **Back to document** restores the previous Reader at its retained page.
Errors are consumed once, without automatic retry. The first document opens
at startup; return **Back to Home**, then choose **Open a document** to advance.
A new Reader starts at the beginning. Closing drops any remaining documents.
Without `--open`, the usual Home starts. `--help` does not acquire the terminal.

RTF tab separators appear as single blanks; decoded text remains unchanged.
FictionBook content uses the existing bounded, namespace-validating decoder;
its filename is not proof of format. No local open creates persistent grants
or database/recents registrations.

The terminal requires panic unwinding to restore terminal modes; the
`terminal-release` profile provides it. Focused production integration tests:

```sh
cargo test --manifest-path native/alldoc-app/Cargo.toml --features terminal --test terminal_sequence
```

Failed-open recovery has its own production integration target, `terminal_recovery`.
The terminal prose view retains the selected document/block and page anchor; it
does not expose Android-style selectable text or provider authority.

## Optional Linux Qt desktop binding (experimental)

`desktop-qt` enables the existing native-ui Qt Widgets application host, not a
second renderer. It is independent of `terminal`; terminal-only builds do not
link Qt. Cargo.lock binds the common core and components revisions. Public Qt
development headers/libraries are required for the normal Cargo build:

```sh
cargo run --manifest-path native/alldoc-app/Cargo.toml --features desktop-qt \
  --bin alldoc-desktop -- --open /local/report.docx --open /local/notes.rtf
```

Up to four explicit files are decoded once by the same bounded `alldoc-open`
startup worker. The existing Home Library presents a separate session-local
entry for each, even if titles or paths match. Use Tab and Space to open an
entry or activate Reader controls. **Back to Home** retains each entry and its
own Reader cursor; choosing it again does not read the file again.
Multi-file entries have stable `Document N: filename` names in the Library,
Reader heading and failure feedback, so equal basenames remain distinguishable
without exposing parent paths. Numbers refer to the original input slots, not
the current sort order; filename sorting and matching remain unchanged. Each
Reader mount issues its own Back/paging actions; controls from another entry or
an earlier mount cannot navigate the current one.
Line/control characters in a multi-file display name become spaces; the original
basename and document identity are unchanged.

An initial failure aborts startup before the GUI. A later failure appears only
when its Library entry is chosen; that failed entry is consumed and removed,
without retry. **Back to document** restores the most recently left local Reader
at its own cursor, or **Back to Home** returns to the Library if no Reader has
yet been opened. Hidden rows and older failure buttons cannot dismiss a current
error. The failure return button names the prior document. More than four inputs
are rejected before any open. Closing drops all
entries, errors and return tickets. No provider URI,
persisted permission, database registration or picker is created by local opening.
Opening/closing a document does not copy text; explicit Copy in the Qt Reader
writes the selected text to the clipboard.

The Home Find field uses the host's committed-text callback; filtering and
canonicalization retain the current Home visit. Reader paragraphs use the
shared native text layout and expose native read-only selection of complete
measured lines. If the next line cannot fit or measurement is unavailable,
paging stops rather than presenting a partial line. Back and resize preserve the app's document identity;
retired controls and accessibility objects do not authorize a successor view.
Settings still reports unavailable-host feedback.

`desktop_navigation` covers app state. Native keyboard, selection, resize and
AT-SPI checks are separate from that test. The qualified Linux runtime is Qt
6.9.3; the observed Qt 6.8.2 AT-SPI GetAll crash is not a supported runtime
configuration. This remains a text-preview binding, not Android/Word layout
parity, external IME or complete screen-reader acceptance. Terminal-only builds
remain independent of Qt. Package redistribution requires the matching runtime
notices, source obligations and application dependency licensing to be resolved.

The Android migration module consumes `liballdoc_app.so` and the matching core
bridge JAR/rules. Its package verifier binds the bridge's class payload, not ZIP
timestamps; optional SAF/PDF artifacts must match the enabled Rust profile.
Staging rejects non-AArch64, PIE/executable, malformed or non-16-KiB shared
libraries, then rechecks the copied bytes and adapter markers. These checks are
not a build or runtime attestation. Staging also requires the matching helper
receipt and its exact preparation record:
`-PalldocAppReceipt=/absolute/app-link.json`,
`-PalldocPreparedSources=/absolute/prepared-sources.json`, and
`-PalldocAppRevision=FULL_SELECTED_APP_COMMIT`. It compares the selected revision,
patched core/SDK identities and feature/capability markers before copying, then
rechecks the same metadata and copied library. Source selection comes from the
caller and this module's `upstream.json`, not a filename or the receipt alone.
The default stock profile rejects both the owned-PDF and resumed-Activity markers.
The Python helper rejects the same invalid shared-library structures before
publishing a receipt; it reads bounded ELF metadata, not a whole-library copy.
`tests/android_app_pipeline.py` exercises helper-to-stager serialization with a
simulated linker, real Gradle task and shared malformed inputs. It is a host
contract test, not an app build. Run it with `JAVA_HOME` and `GRADLE_HOME` set.

### Managed Android editor

Run the migration Gradle project from the selected AllDoc checkout. Add
`-PalldocManagedEditor=true` and `-PnativeUiDir=/absolute/selected-kotlin-ui`
to the normal bridge, SAF, revision, library and receipt arguments. Use the
native link built with `--feature managed-document-editor` from a
`--managed-editor` preparation. Keep `managed-AndroidManifest.xml` beside
`app-link.json` and keep the prepared sources at their original location.

The managed build uses the single receiver from that link. Gradle projects the
recorded Java, Kotlin, resources and library notices into each variant and
uses the bound receiver and editor rules for release shrinking. The shared UI
partition and patched AndroidSVG module come from the selected checkout.
Set up its pinned AndroidSVG submodule as for the stock app. For diagram and math
previews, the variant stages the original `liballrender.so` and `liballrun.so`
from `app/src/main/jniLibs/arm64-v8a`. Keep their normal renderer producer's
`build/native/render/receipt-arm64-v8a.json` in the selected checkout. Android
extracts the pair for the existing preview process launcher.

### Patched upstream build

Keep library modifications in `third_party/patches`, not in a maintained vendor
fork. `upstream.json` pins the upstream revision/tree and the ordered patch
pre/postimages. Prepare before invoking Cargo (a Rust `build.rs` is too late to
replace dependency sources):

```sh
scripts/prepare-native-app /absolute/new-prepared --core /absolute/clean-native-ui \
  --components /absolute/clean-native-ui-components
cd /absolute/new-prepared
cargo build --manifest-path native/alldoc-app/Cargo.toml \
  --locked --profile terminal-release --features terminal --bin alldoc-terminal
```

Both library caches must be at their exact revisions in `upstream.json`;
registry dependencies must already be available to Cargo. Preparation is offline,
reads committed app sources, verifies upstream and patch bytes, and lets Cargo
resolve the path overrides. It rejects any lock change beyond the six native-ui
and two SDK package source identities. The app and SDK then use one patched core, including
JNI macros, rather than mixing a second layout engine or macro revision.

Generated app/patched files are disposable. Unchanged library files refer to the
verified, immutable upstream cache; keep that cache present while building.
Never edit the prepared output, commit it, or delete the only source of an
unsealed change. Rebase patches explicitly when updating upstream; no fuzzy or
already-applied fallback. Retain upstream licenses/notices with distributed code.

The managed-document patch adds optional APIs only. It does not switch the
launcher or enable an unfinished editor. Build Android Java bridges/rules from
this same prepared core; ordinary and managed packaging requirements still apply.
After independently admitting an Android build, run the maintained helper from
that prepared root (Cargo/rustc must already be selected and the target available):

```sh
python3 /absolute/matched-app-source/native/build_app.py \
  --source /absolute/app-git --revision EXACT_PREPARED_COMMIT \
  --output /absolute/new-app-link \
  --linker /absolute/ndk/bin/aarch64-linux-android28-clang \
  --feature external-pdf-page
```

The helper authenticates the entire prepared app/core/SDK input trees, lock and
feature closure before and after the original offline, locked Cargo command. A
fresh target directory and that invocation's single non-test cdylib artifact are
required. It emits `liballdoc_app.so` and `app-link.json` only after validation;
ordinary failed runs do not replace an earlier output. An interrupted run leaves
its exclusive target for live-process/partial-output reconciliation; do not retry
or erase it blindly. Keep the source caches immutable.
The selected tool bytes/versions are recorded, not a complete compiler/sysroot
provenance certificate. Choose the matching Gradle profile separately when packaging the linked output.
A receipt is an observed build binding, not a signature or Android acceptance.

With `--feature managed-document-editor`, the helper also checks the staged
library's dynamic function exports for the NativeActivity entry point and the
API 28–29 descriptor JNI method. It emits `managed-AndroidManifest.xml` beside
the library and binds it, the selected receiver Java source, and both sets of
keep rules in `app-link.json`. The manifest replaces the single stock launcher;
it adds no VIEW/SEND filter. Use the prepared core's
`android/document/consumer-rules.pro` under `crates/native-ui`, **not**
`android/document-rules.pro` (the WebView bridge). Check the final linked
manifest with `check_compiled_theme.py --managed-editor` and the shrunk DEX
files from the same package with `android/tests/check_receiver_dex.py --editor`. These are build inputs and
checks, not permission to stage a managed library in the stock package.

Source preparation/lock resolution is not a linked binary, APK, visual, IME or
accessibility qualification. Direct unprepared Cargo builds are not supported: the app uses APIs supplied
by the pinned SDK patch. Build this prepared source view, including for tests.

`--owned-pdf` also exports the explicit managed input/producer and shared appearance units and PDF
notices from the same committed app revision. Missing units or owned consumer
rules refuse preparation; no whole stock editor/parser source tree is imported.
This only prepares sources. It does not activate the feature, approve native
producer binaries, or enable owned input in the stock launcher.

Format parsers should supply semantic content to the shared native-ui layout and
theme path. Platform text shaping, selection, accessibility and image codecs
remain behind that shared API. Document images retain their colors: dark mode
changes document surfaces/text according to format policy, not a blanket image
inversion. The app retains routing, permissions, save/recovery and cancellation;
upstream adapters and their patches must not fabricate these authorities.

## Android Reader geometry observation

`android/src/androidTest/java/io/smallthingz/alldoc/qualification/ReaderTextGeometry.java`
is a read-only helper for the existing Android qualification owner. On the actual
Activity's main thread, after an independently admitted document is mounted and
layout settles, call `capture(activity, exactPublishedText, "Document text")`.
It refuses missing/ambiguous/detached fields, pending layouts and transformed or
animating ancestry, and returns native UTF-16 line and selection offsets,
padding, scale and bounds. `selection_bounds_layout_local` encloses the native
highlight path in layout pixels. It is null for an absent or collapsed selection
or an empty path. The endpoint fields retain anchor/focus order. It does not launch
an Activity, open a document, set selection, access the clipboard or install a second layout.
The caller must separately bind the APK, input, window, screenshot and gesture
receipts. Text/hint matching does not attest a retained ActionId or visit; bind
those separately before and after the observation, and discard a stale result.
The migration module uses the same `androidx.test.runner.AndroidJUnitRunner`
version as the stock app, with test ID `app.smallthingz.alldoc.migration.test`.
Its selector is `io.smallthingz.alldoc.qualification.ReaderGeometryInstrumentationTest`
`#readsAlreadyMountedMigrationReader`. Package selection is checked before any
Activity observation; the stock app and stock test package are rejected. Stock
tests, their Activity invoker, owned/headless listeners and targets stay unchanged.

The original qualification caller must first establish its admitted Reader in
that instrumented process. The test does not launch, navigate, poll for or restore
an Activity. Runner startup without an already-resumed Reader fails rather than
creating setup or borrowing another caller's window. Required instrumentation
arguments use the `alldocGeometry.` prefix: `text`, `taskId`, `displayId`,
`viewportWidth`, `viewportHeight`, `bodyWidth`, `bodyHeight`, `density`,
`fontScale`, and `layoutDirection` (0 LTR or 1 RTL). The default launcher is
`android.app.NativeActivity`. For a managed build, also pass
`-e alldocGeometry.launcher io.smallthingz.nativeui.DocumentActivity`. The
resumed Activity class and its component must both match the selected launcher.
Supply the measured configuration. The result is emitted under the instrumentation status key `alldoc.reader.geometry`.

`ReaderGeometryTargetTest` exercises the same package gate on the host JVM,
including zero observation calls for a stock target. Compiling the Android
caller and passing that gate test do not qualify APK packaging, the runtime
setup, native pixels, gestures, selection or device ownership.

For the optional owned-PDF route, the existing open worker reads one global
reader-appearance snapshot from its own application's `reader` preferences.
The stock ReaderModel and this adapter use the same decoder. The snapshot
travels with the accepted PDF-open ticket; stale results cannot reset a later
reader. System mode uses the actual window sample; Original and unavailable
snapshots retain authored pages. Unsupported DIM/RECOLOR image preferences also
retain authored pages rather than silently applying a different image policy.
This is not a per-document database restore, a settings UI, or access to the
stock application's separate sandbox. Changes to global defaults affect a new
open, not an already accepted document. The migration package remains gated on
its complete matched managed/native inputs and Android qualification.

### Managed editor owner (integration in progress)

`managed-document-editor` composes the existing reader/picker service binder with
one app `DocumentEditWindow`, bound during the receiving `DocumentActivity`'s
creation. Its non-UI platform fragment retains the original `MarkdownEditModel`
through configuration changes using the existing AndroidX ViewModel factory.
The model is lazy; binding does not mount an editor, read a provider or launch a
worker/picker. A final owner destruction clears the model only after retiring its
physical mount; accepted checkpoint writes retain their existing independent owner.

Use `DocumentEditWindow.retainedEditor()` for that window's actual model. Mounting
an unrelated model, an external-result session or another Activity is rejected.
A process-restored draft ID goes through the original private draft hydration path,
not through its source URI or an incoming Intent. No leave approval is restored.
The normal ComponentActivity reader/result routes remain unchanged.

The opt-in `managed-document-editor` Rust route composes this owner with the
original document worker and guarded service initializer. Native source preparation
requires `scripts/prepare-native-app --managed-editor`: it records the receiving
editor's JNI/model source peers and keep rules from the selected app revision.
Only an explicit feature request can link this profile; picker/PDF aliases cannot
enable it implicitly. This source projection is not a standalone Kotlin module or
its dependency/resource closure.

The managed Gradle profile pairs the receiver, editor sources, resources and shrinker
rules with their native link receipt. The editor rules preserve the names used by
JNI and restoration. Check the packaged arm64 app and both preview workers against
the receipts used for that build. Put the Android SDK build-tools on PATH.

```sh
python3 native/alldoc-app/android/tests/check_managed_package.py path/to/app.apk \
  --app-link path/to/app-link.json --renderer-receipt build/native/render/receipt-arm64-v8a.json \
  --app-revision "$SELECTED_APP_REVISION" --renderer-sources-sha256 "$SELECTED_RENDERER_SOURCES_SHA256"
```

For the rendered-page fixture, add `--require-pdf-page`. For
`keyboardPdfZoomAndPanShowTheRequestedCropAndRestoreFit`, use `--require-pdf-zoom`
instead: Fit and zoom share a Java drawing method, but only the zoom-enabled native
library has regional controls. A zoom receipt paired with a library lacking the zoom
marker (including older unmarked zoom builds) cannot qualify. This checks the
package before the device run; it does not compare pixels or exercise input. The
device test uses the already-indexed, original-color Office guide in a window
where Pan Up reveals the blue banner and the bottom crop still contains a line
of text. It uses Tab and keyboard activation to reach the bottom, checks that
Pan Down is disabled there, and compares the entire lower crop after leaving
and returning to it. Accessibility-node checks are not a TalkBack speech test.

For a native link with `external-pdf-owned-input`, prepare with both
`--managed-editor --owned-pdf` and use the managed Gradle profile. It stages
the owned-input bridge, keep rules, PDF notice, and a fourth native payload:
`liballpdf.so`. The normal arm64 PDF producer receipt must be present at
`build/native/pdf/receipts/arm64-v8a.json`; the staging task checks the copied
worker against that receipt and the selected revision. It never builds a worker.
If the PDF build owner has a separate disk-backed build volume, pass
`--work-dir /absolute/path/to/pdf-work` to `native/build_pdf.py` from the
checkout root. Use an existing dedicated directory outside the checkout or under its `build/`. The
builder prepares temporary sources there and uses its `target/` for both final
Cargo products and intermediate files, even if Cargo config specifies a separate build directory.
Pinned archives still come from `build/native/pdf`, and neither the staged
worker nor its receipt changes location. Omit the option for the original layout.

Add `--pdf-receipt build/native/pdf/receipts/arm64-v8a.json` to the APK check
above. Use `--pdf-worker PATH` if the matching worker is outside the conventional
checkout location. A normal worker enables solid PDF paper; textured paper
also needs the stock `-PalldocQualifiedPdfPaperWorkerSha256` pin for separately
qualified worker bytes.

Use the same full commit SHA selected independently for the build with
`-PalldocAppRevision`; do not derive it from the receipt under test. Select the renderer independently too: from the root of the intended prepared
renderer tree, using its build's Cargo cache, compute the digest of the normal producer's input map:

```sh
python3 -c 'import hashlib,json,runpy; m=runpy.run_path("native/render/build.py")["source_hashes"](); print(hashlib.sha256(json.dumps(m,sort_keys=True,separators=(",",":")).encode()).hexdigest())'
```

Omitting either selector leaves that component checked against its own receipt only;
a stale payload paired with its own stale receipt can then pass.

The check also reads the APK's compiled theme, launcher, native extraction setting
and JNI members across its DEX files. Mounted editor behavior requires execution
of the same APK on Android.

The receiving editor now uses the original `MarkdownCopyPicker` policy shared
with `MainActivity`. Its retained state Fragment hosts AndroidX's existing
`ActivityResultRegistry` and `CreateDocument` contract; only the platform launch
transport differs. A mounted Save-copy action rechecks its route/draft/admission
and actual resume before launch. Result registration waits for model hydration,
retains the durable request key across recreation, and never relaunches on restore.
Result-state metadata is not a persisted URI grant. A closed physical mount cancels
neither an accepted model write nor its receipt. This callback source does not
establish mounted Android save/IME/result acceptance.

Receiving-window recreation carries the original route presentation through its
retained state owner. Only the same private draft receives selection/focus after
hydration; no source permission, incoming attempt or leave approval is restored.
Configuration retirement retains presentation; ordinary retirement clears it.
A failed mount cannot consume a newer snapshot. The original model also retains
its current private-draft load ID across another save, never a failed/replaced
request. Matched Android lifecycle/IME execution remains unqualified.

The in-create binder registers only the window lifecycle observer. NativeActivity
runs its native entry before Activity restores fragments, so the app attaches its
retained state owner in that same Activity's `onActivityCreated`, before Start.
`isReady()` remains false beforehand; initialization failure retires only this
window and is available through `initializationFailure()`. Neither readiness nor
a lifecycle callback grants editor-leave approval. Do not rebind or poll on redraw.

`observeDrafts` installs one main-thread observation of that window's actual model,
starting only after state-owner readiness. It reports 0/1 after hydration and 2
for initialization failure. The callback must publish to its original ticketed
mailbox before signaling the existing result wake; false/throw retires the watch
without replay. Closing a watch cancels only its collector, never accepted writes.
Rust Shell consumption and real Android execution are not established by this API.

The draft observer's JNI adapter uses the pinned `jni` Rust-field owner for one
`DocumentDraftCallbacks`, with a UI-local guard. Its original-ticket predicate and
typed publication callback may capture the weak mailbox and original result wake,
not the window/model/Activity. Publication must insert the exact receipt before
signaling and remove only that receipt on failed signal. False or stale
publication retires this subscription without replay or canceling an accepted
model write; an unwinding callback also retires before the JNI error policy. This callback adapter does not supply the still-required UI-local
initializer handoff, Shell mailbox consumption or mounted editor integration.
The service binder alone retains the strong window owner. Its `editor()` returns
a weak UI-local handle; acquiring that handle starts nothing and cannot keep an
old registration alive. The handle can later install one observation without
borrowing an unrelated JNI frame. Only the existing service initializer may
transfer it into the corresponding Shell; that shared handoff is still pending.


The managed editor's Home observer now publishes into a bounded, per-visit weak
mailbox. Shell consumes it only from its original `ready` callback while that
Home is current. Resize and ordinary Home redraw retain the watch; navigation
or close drops it before another visit can be observed. Failed signaling removes
only the matching sample, and unavailable observation does not retry on redraw.
This is availability only, not permission to open a draft or leave an editor.

With `managed-document-editor`, the pre-Opened initializer passes the bound
UI-local `Services` and that registration's result-only wake to
`Shell::install_managed_editor`. It does not activate the picker or start
hydration. The stock NativeActivity package does not enable this profile.

The managed editor JNI adapter now retains the original `DocumentEditWindow.mount`
result. Move `MountedEditor` into the shared frame's retire closure; store only its
weak `EditorMount` in the route. `canMount` is presentation readiness, not approval,
and returns false before STARTED without creating a model or scheduling polling.
Supply the app's real appearance/Back/font callbacks; no defaults are invented.

Within `request_managed_leave`, pass its exact Activity, slot and DecisionReply to
`EditorMount::request_leave`, retaining the move-only request before `start`. The
original Kotlin editor settles IME/checkpoint state and reports its result through
that same DecisionReply/FIFO. Start success is not approval. On ManagedDecision,
recheck ownership and, for acceptance only, use `LeaveRequest::consume` inside
the original attempt's compare-consume. Denial consumes only the app pending
request; it must not consume or leave the editor. Recheck its UI publication fence plus the original proof/ticket.
Drop cancels this waiter, not an accepted model write; withdrawal must also cancel
the matching shared attempt. Full Shell route/initializer, package and same-editor
Android acceptance are still required; JNI metadata and callback tests are not those
acceptance results.

The managed mount now publishes ordinary Back as a bounded, exact Kotlin mount
receipt. `Editor::mount` takes the original registration's result-only wake
closure; `MountCallbacks` still requires the actual appearance, captured route
owner and document-font callbacks. On the current editor route, `Shell::ready`
must call `EditorMount::take_back` and navigate only on `true`, never replay Back.
The original editor still settles IME input and awaits its accepted checkpoint.
The receipt rechecks the same mount, resumed interval, draft, editor admission,
navigation, authority epoch and settled text at consumption. A failed wake drops
only its native receipt; withdrawal retires only this waiter, not an accepted
model write. This adapter does not itself complete the pending Shell route,
initializer/appearance integration, APK or device acceptance.

The genuine Home draft action now has a `ManagedEditor` Shell route: it prepares
one retained app model and reads `AppAppearanceStore` off-main, then mounts the
original `NativeReaderEditRoute` through the shared managed frame. No editor is
created at binding. This standalone route retains no Reader document and refuses
to steal an existing document-font owner. A stored appearance failure is not a
default theme. Its one-shot preparation and Back receipts use the original result
wake/mailbox; route retirement cancels their waiters, not accepted model writes.
The selected UI-local initializer binds the same Activity services and result wake;
that source composition is not evidence of a running Shell, Android package,
mounted IME, incoming-document editor leave, or production readiness.
