# AllDoc source checkpoint — 3 December 2026

`NativeReaderHomeTest` adds one activity-local 2×-font Library search/clear regression. It checks compact reflow, document identity, scroll restoration and accessible activation. Existing normal-font cases retain their behavior. Source review is complete; this checkpoint does not claim compilation or physical acceptance.

`proposals/matched-caller-dual-window-admission.patch` is the source-only successor proposal for AllDoc's maintained physical PDF qualification collector. It rejects extra visible, focusable caller windows before dispatch and leaves the exact post-run preservation check unchanged. Its donor SHA-256 is `5345b0032ce17acbfbcb4183fd295cb3846c00272d0766dd52e9764b1710a018`; its resulting collector SHA-256 is `a13f68be313c2b64d765462a8088e2c3787c2eb1312a3a84b794f142d9eddac0`. It is qualification-source code, not an application runtime change.

The proposal uses a zero-context unified diff (`git apply --unidiff-zero`) against `run_one.py`; applying it to the exact donor reproduces the reviewed successor bytes.

This checkpoint contains no APKs, binaries, credentials, phone captures or raw qualification receipts. Protected local exclusions are unchanged. Production readiness and the performance/size targets remain unestablished.
