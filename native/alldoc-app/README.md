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
No instrumentation test entrypoint is provided. The original Android
qualification caller must integrate it with its matched test package;
no test runner, Activity or manifest is added here. A standalone compile of this
helper is not app packaging or device acceptance.
