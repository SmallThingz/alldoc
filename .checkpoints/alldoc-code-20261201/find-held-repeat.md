# AllDoc Find shortcut ownership checkpoint

Require a fresh initial Ctrl+F press to open Find. A repeat from an initial
press rejected during loading, or from a held press retired by ownership loss,
cannot open or refocus Find when availability returns. Existing modifier,
consumption, disposal and callback restoration behavior is preserved.

One production predicate and the existing mounted shortcut test are adopted
from the independently reviewed two-file proposal. The regression covers both
recovery paths and fresh-press controls. It is uncompiled and unrun.
The actual test package is app.smallthingz.alldoc.ui; no new test method is added.
Current UI50fd source is unchanged. No build, APK, full-lint or runtime credit.
This checkpoint includes only the two Kotlin source files and this note.
Protected files, real HEAD/index, ledger, artifacts and dependency payloads
are unchanged and excluded.
