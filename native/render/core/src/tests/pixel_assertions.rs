//! Exact byte equality with bounded failure diagnostics; no tolerance or normalization.
#[track_caller]
pub(super) fn assert_exact_pixels(actual: &[u8], expected: &[u8], context: impl std::fmt::Display) {
    if actual == expected { return; }
    let first = actual.iter().zip(expected).position(|(a, b)| a != b)
        .unwrap_or(actual.len().min(expected.len()));
    let differences = actual.iter().zip(expected).filter(|(a, b)| a != b).count()
        + actual.len().abs_diff(expected.len());
    panic!("{context}: pixel bytes differ; actual_len={}, expected_len={}, first_byte={first}, first_pixel={}, rgba_channel={}, differing_bytes={differences}",
        actual.len(), expected.len(), first / 4, first % 4);
}
