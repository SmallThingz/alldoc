// Qt 6.9.2 includes QTBUG-137344 (4316e9a67ff7), fixing the observed
// AT-SPI GetAll crash. This minimum is not certification of every later build.
// Check the loaded runtime, never the compile-time headers or an environment hint.
pub(crate) fn supported(version: &str) -> bool {
    let mut parts = version.split('.');
    let mut next = || parts.next().filter(|part| !part.is_empty() && part.bytes().all(|b| b.is_ascii_digit()))
        .and_then(|part| part.parse::<u16>().ok());
    let (Some(major), Some(minor), Some(patch)) = (next(), next(), next()) else { return false; };
    parts.next().is_none() && major == 6 && (minor, patch) >= (9, 2)
}

#[cfg(test)]
mod tests {
    use super::supported;
    #[test]
    fn rejects_known_crash_runtime_and_unverifiable_versions() {
        for version in ["6.8.2", "6.9.0", "6.9.1", "5.15.9", "7.0.0", "", "6.9", "6.9.3.0", "6.9.3-vendor", "6.+9.3", "6.65536.0"] {
            assert!(!supported(version), "{version}");
        }
    }
    #[test]
    fn accepts_fixed_minimum_and_selected_runtime() {
        for version in ["6.9.2", "6.9.3", "6.10.0"] { assert!(supported(version), "{version}"); }
    }
}
