# AllDoc PDF Unicode Copy source checkpoint

Adds a source-generated PDF fixture with an embedded Type3 font and explicit
Unicode mappings, and one real-backend cross-element selection/clipboard test.
The independently specified text includes combining, supplementary and Hebrew
characters. The existing 15 selectors and gesture/clipboard helpers are retained.

Independent source review and isolated patch reconstruction passed. The new
test is uncompiled and unrun. This does not establish PDF backend correctness,
complex font shaping, release readiness, APK size or performance targets.

This checkpoint includes only the two reviewed Kotlin test sources and this note.
Existing protected exclusions and local artifacts remain excluded. No dependency
repository, binary fixture, APK, evidence archive or credential is published.
