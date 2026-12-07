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
