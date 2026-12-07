# AllDoc terminal text preview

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
The Linux prose view retains the selected document/block and page anchor; it
does not expose Android-style selectable text or provider authority.

## Android Reader geometry observation

`android/src/androidTest/java/io/smallthingz/alldoc/qualification/ReaderTextGeometry.java`
is a read-only helper for the existing Android qualification owner. On the actual
Activity's main thread, after an independently admitted document is mounted and
layout settles, call `capture(activity, exactPublishedText, "Document text")`.
It refuses missing/ambiguous/detached fields, pending layouts and transformed or
animating ancestry, and returns native UTF-16 line and selection offsets,
padding, scale and bounds. It does not launch an Activity,
open a document, set selection, access the clipboard or install a second layout.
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
`fontScale`, and `layoutDirection` (0 LTR or 1 RTL). Supply measured, matched
configuration; historical missing values are not defaults. The result is emitted
under the instrumentation status key `alldoc.reader.geometry`.

`ReaderGeometryTargetTest` exercises the same package gate on the host JVM,
including zero observation calls for a stock target. Compiling the Android
caller and passing that gate test do not qualify APK packaging, the runtime
setup, native pixels, gestures, selection or device ownership.
