# Reviewed source proposals

These three test-only patches are checkpoints of reviewed candidates, not applied app source, compiled tests or runtime qualification. Their base is 760f0b31fc418e705eabd2d9a346045463256183.

- PowerPoint: joins admitted semantic Dark fit/zoom pixels to exact Copy, using consistent paper probes.
- iWork JPEG: checks authored colors at Dark fit/zoom; retains accepted captures before assertions and checks fixture bytes during failure cleanup.

Both passed source review and git apply --check. Physical validation remains pending. Existing passed JPEG Normal/Present/Normal coverage is unchanged.

The app/UI source at the base commit has passed current Kotlin UI and app compilation. Its AndroidTest compile stopped at the memory-growth guard; no production-readiness or new APK claim is made. These patches do not modify that frozen source set.

- Accessibility progress replacement: observes the actual accepted focus event before the replacement child's first layout, retaining the real service-event and settled-focus assertions. Source review only; not adopted or run.
