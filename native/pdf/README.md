# PDF text and contents worker

Android renders PDFs with its bundled PDFium through `PdfRenderer`. Android 15 adds native text extraction and password parameters. On Android 9–14, this worker provides text and page-structured JSON without a second rendering engine.

`pdf-extract` 0.12.1 (MIT), backed by `lopdf` 0.47.0 (MIT), runs in a disposable child through `liballrun.so`, which terminates the worker if its owning app process dies. The caller enforces cancellation, a 15-second deadline, 128 MiB input and 16 MiB wire limits. The worker caps text at 2,000,000 UTF-8 bytes and 2,000 pages. Truncation is reported. Reading order is approximate; OCR is not included.

Build from the project root: `python native/build_pdf.py arm64-v8a x86_64`.
The build verifies the pinned `pdf-extract` crate and applies the two-file patch
in `third_party/pdf-extract.json` before Cargo runs. Only the patch is maintained;
upstream sources live in a temporary build view and are removed afterward. The
crate cache is `build/native/pdf/pdf-extract-0.12.1.crate`. Missing cache entries
are downloaded by default. For an ordinary arm64 worker using cached inputs only,
run `python native/build_pdf.py arm64-v8a --offline` from the project root.
Both pinned upstream crate archives must be in `build/native/pdf/`, and Cargo's locked
dependencies must be cached. `CARGO_NET_OFFLINE=true` also applies to the
archive preparation. Neither setting enables timing instrumentation. Offline
builds and notice collection refuse a missing or mismatched cache. No package or lockfile is updated.
Direct Cargo users must first prepare the same view with
`native.prepare_pdf_source.prepared_pdf`; the deleted vendor tree is not an
alternate build input.

PDF Contents reads actual outline objects lazily through the existing `lopdf` dependency on every supported Android version. Local page destinations, named destinations, hierarchy and duplicate titles are preserved. External actions are ignored; headings are not inferred. Traversal is limited to 4,096 entries, 8,192 nodes and depth 32, with titles capped at 256 Unicode scalars. Passwords are passed to the disposable child through stdin, never command-line arguments or cache files. Contents parsing uses an independent descriptor so it does not hold the platform page-rendering lock.

PDF notes read the plain text of markup annotations lazily through the same descriptor, password and worker limits. Author, annotation kind and page are retained. Popups, links, actions and file attachments are excluded. Malformed or empty annotations are skipped; rich-text-only notes are not interpreted. Results cap at 4,096 notes, 20,000 visited annotations, 2,000 pages and 2,000,000 UTF-8 bytes, with 16 KiB per note. Limit omissions are marked as truncated.

The packaged executable is named `liballpdf.so` so Android installs it in the native-library directory; it is a PIE process, not JNI. Cargo.lock pins upstream dependencies. Notices and dependency provenance are adjacent.

MJ PDF was inspected as a behavior reference, not copied: https://gitlab.com/mudlej_android/mj_pdf_reader at `30cca2df37f65c19ff4bf31544fb8ec4e6bc9d2a`. Its PDFView applies whole-page RGB inversion. AllDoc's theme engine is separate.

Regenerate the Android-only notices with `python native/collect_pdf_notices.py` after fetching locked Cargo dependencies. The collector follows both shipped ABI dependency graphs and verifies exact-version attribution. Three upstream MIT packages publish an SPDX declaration without a standalone license file; their bundled notices explicitly preserve that distinction, author attribution and standard MIT terms.

The builder also materializes pinned `lopdf` 0.47.0 plus its glyph-lookup patch
from `third_party/lopdf.json`. No library fork is retained. The sorted, packed
name table preserves every upstream alias and code unit; the focused
`native/test_lopdf_glyphs.py` contract uses the original crate as its oracle.
This lookup test is not full PDF correctness, Android execution, or evidence of
lower compiler memory. The release optimizer/profile and format support remain
unchanged. Both patched packages are included in the observed build receipt.

Use `python3 native/collect_pdf_notices.py --check` with both pinned crates cached
to verify the bundled licenses against the locked Android dependency graph
without changing files. Omit `--check` only when intentionally regenerating them.

The maintained builder selects only Cargo's non-test `allpdf` artifact for the
requested host/Android target and exact normal/diagnostic features. Incremental
cache hits remain allowed; receipts do not claim a fresh link. User Cargo path,
patch or profile overrides are refused rather than labeling a different source
or profile as the authenticated projection. These input/output checks do not
qualify Android rendering, a packaged app, or runtime performance.

Stock Android native-library merges also run `native/check_pdf_receipt.py`.
It compares the worker and its ABI/PIE layout to the observed build receipt and
this checkout's exact PDF source/lock/patch inventory. It reads the recorded
projection postimages without restoring a fork or running the worker. A changed
source or missing/mismatched receipt requires the normal maintained producer;
the check never rebuilds automatically. Only debug's existing `alldocReaderTiming`
opt-in permits the diagnostic worker. Release always refuses it. These checks
are not a signature or full toolchain provenance, and do not replace device,
functional, visual or license qualification. Migration packaging gates remain
unchanged.
