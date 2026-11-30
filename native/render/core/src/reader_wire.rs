//! Proposed reader-only envelope. Ordinary wire/print/export entry points are unchanged.
//! This module is unbuilt; the optional reader CLI is proposed separately.
use super::{Page, Region, WordDisplayPage, WordReaderPalette, wire_parts};
use std::io::{self, Write};
use wordcraft_doc::Rgb;

fn argb(Rgb(r, g, b): Rgb) -> u32 {
    0xff00_0000 | (u32::from(r) << 16) | (u32::from(g) << 8) | u32::from(b)
}

fn write_display(out: impl Write, result: Result<WordDisplayPage, String>,
    palette: WordReaderPalette, region: Option<Region>) -> io::Result<bool> {
    write_reader_display(out, b"WDR1", result, palette, region)
}

fn write_reader_display(mut out: impl Write, magic: &[u8; 4], result: Result<WordDisplayPage, String>,
    palette: WordReaderPalette, region: Option<Region>) -> io::Result<bool> {
    let (applied, page): (bool, Result<Page, String>) = match result {
        Ok(value) if value.palette == palette && value.page.format == 1 =>
            (value.semantic_applied, Ok(value.page)),
        Ok(_) => (false, Err("Reader paint receipt mismatch".into())),
        Err(error) => (false, Err(error)),
    };
    // Preserve ordinary PNG, selection and error bytes inside a distinct reader envelope.
    // Stream the existing parts: do not concatenate/copy the encoded page allocation.
    let parts = wire_parts(page, region);
    // wire_parts can replace an oversized result with an ordinary error receipt.
    let successful = parts[0].get(4..8) == Some(1u32.to_le_bytes().as_slice());
    out.write_all(&display_prefix(magic, applied && successful, palette))?;
    for part in parts { out.write_all(&part)?; }
    Ok(successful)
}

pub(crate) fn display_prefix(magic: &[u8; 4], applied: bool, palette: WordReaderPalette) -> [u8; 16] {
    let mut prefix = [0u8; 16];
    prefix[..4].copy_from_slice(magic);
    prefix[4..8].copy_from_slice(&u32::from(applied).to_le_bytes());
    prefix[8..12].copy_from_slice(&argb(palette.paper).to_le_bytes());
    prefix[12..16].copy_from_slice(&argb(palette.body).to_le_bytes());
    prefix
}

pub fn write_word_display_file(path: &std::path::Path, result: Result<WordDisplayPage, String>,
    palette: WordReaderPalette, region: Option<Region>) -> io::Result<bool> {
    // A receipt is new request-owned output. Never truncate a source or a prior receipt.
    let output = std::fs::OpenOptions::new().write(true).create_new(true).open(path)?;
    write_display(output, result, palette, region)
}

pub(crate) fn write_pptx_display_file(path: &std::path::Path, result: Result<WordDisplayPage, String>,
    palette: WordReaderPalette, region: Option<Region>) -> io::Result<bool> {
    let output = std::fs::OpenOptions::new().write(true).create_new(true).open(path)?;
    write_reader_display(output, b"PDR1", result, palette, region)
}

pub(crate) fn write_word_bootstrap_file(path: &std::path::Path, result: Result<super::WordBootstrap, String>)
    -> io::Result<bool> {
    let mut output = std::fs::OpenOptions::new().write(true).create_new(true).open(path)?;
    write_word_bootstrap(&mut output, result)
}

pub(crate) fn write_word_bootstrap(mut output: impl Write, result: Result<super::WordBootstrap, String>)
    -> io::Result<bool> {
    let (width, height, pages, note, text) = match result {
        Ok(info) => {
            let text = super::selection::wire(Ok(info.text), 0, info.pages);
            if info.note.len() > 8192 || text.len() > 128 * 1024 {
                return write_word_bootstrap(output, Err("Word bootstrap receipt exceeds limit".into()));
            }
            (info.width, info.height, info.pages, info.note, text)
        }
        Err(error) => (0, 0, 0, error.chars().take(2048).collect(), Vec::new()),
    };
    let success = pages != 0;
    output.write_all(b"WMB1")?;
    for field in [u32::from(success), width, height, pages, note.len() as u32, text.len() as u32, 0] {
        output.write_all(&field.to_le_bytes())?;
    }
    output.write_all(note.as_bytes())?;
    output.write_all(&text)?;
    Ok(success)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn palette() -> WordReaderPalette {
        WordReaderPalette { paper: Rgb(9, 16, 24), body: Rgb(238, 230, 219) }
    }
    fn page() -> Page {
        Page { format: 1, width: 1, height: 1, page: 0, pages: 1,
            note: String::new(), data: vec![137, 80, 78, 71], raster_regions: Some(vec![]),
            page_text: None, shadow_coverage: None }
    }
    #[test]
    fn reader_envelope_retains_applied_and_fallback_without_changing_inner_payload() {
        for semantic_applied in [false, true] {
            let mut bytes = Vec::new();
            assert!(write_display(&mut bytes, Ok(WordDisplayPage { page: page(), palette: palette(),
                semantic_applied }), palette(), None).unwrap());
            assert_eq!(&bytes[..4], b"WDR1");
            assert_eq!(&bytes[4..8], &u32::from(semantic_applied).to_le_bytes());
            assert_eq!(&bytes[8..12], &0xff091018u32.to_le_bytes());
            assert_eq!(&bytes[12..16], &0xffeee6dbu32.to_le_bytes());
            assert_eq!(&bytes[16..], super::super::wire(Ok(page())).as_slice());
        }
    }
    #[test]
    fn cancellation_and_wrong_palette_never_claim_semantic_pixels() {
        let mut cancelled = Vec::new();
        write_display(&mut cancelled, Err("CANCELLED".into()), palette(), None).unwrap();
        assert_eq!(&cancelled[4..8], &[0, 0, 0, 0]);
        assert_eq!(&cancelled[16..], super::super::wire(Err("CANCELLED".into())).as_slice());
        let mut wrong = Vec::new();
        let changed = WordReaderPalette { paper: Rgb::WHITE, ..palette() };
        write_display(&mut wrong, Ok(WordDisplayPage { page: page(), palette: changed,
            semantic_applied: true }), palette(), None).unwrap();
        assert_eq!(&wrong[4..8], &[0, 0, 0, 0]);
        assert_eq!(&wrong[16..], super::super::wire(Err("Reader paint receipt mismatch".into())).as_slice());
    }


    // Shared with routing/kotlin-coverage/golden-spec.json; synthetic protocol data only.
    const GOLDEN_PNG: &str = "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d4944415478da63e01490f80f00018801318d6bbc170000000049454e44ae426082";
    const GOLDEN_ZFT3: &str = "5a465433010000000000000001000000010000000500000001000000020000000000000000000000030000000000003e0000803e0000603f0000403f0100000000000000010000000000003e0000803e0000c03e0000403f0100000001000000030000000000c03e0000803e0000603f0000403f0100000041f09f9880";
    const GOLDEN_WDR1_ZFR4: &str = "5744523101000000181009ffdbe6eeff5a46523401000000010000000100000000000000010000000600000046000000010000007d0000000000003e0000803e0000603f0000403f676f6c64656e89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d4944415478da63e01490f80f00018801318d6bbc170000000049454e44ae4260825a465433010000000000000001000000010000000500000001000000020000000000000000000000030000000000003e0000803e0000603f0000403f0100000000000000010000000000003e0000803e0000c03e0000403f0100000001000000030000000000c03e0000803e0000603f0000403f0100000041f09f9880";

    fn unhex(hex: &str) -> Vec<u8> {
        assert_eq!(hex.len() % 2, 0);
        hex.as_bytes().chunks_exact(2).map(|pair| {
            u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap()
        }).collect()
    }
    fn golden_page() -> Page {
        use super::super::selection::{PageText, TextBox};
        Page { format: 1, width: 1, height: 1, page: 0, pages: 1,
            note: "golden".into(), data: unhex(GOLDEN_PNG),
            raster_regions: Some(vec![[0.125, 0.25, 0.875, 0.75]]),
            page_text: Some(PageText { text: "A\u{1f600}".into(), complete: true,
                boxes: vec![TextBox { start: 0, end: 3,
                    bounds: [0.125, 0.25, 0.875, 0.75], resolved_rtl: Some(false) }],
                glyphs: vec![
                    TextBox { start: 0, end: 1, bounds: [0.125, 0.25, 0.375, 0.75], resolved_rtl: Some(false) },
                    TextBox { start: 1, end: 3, bounds: [0.375, 0.25, 0.875, 0.75], resolved_rtl: Some(false) },
                ] }), shadow_coverage: None }
    }
    fn fractional_region() -> Region {
        Region { left: 0.125, top: 0.25, right: 0.875, bottom: 0.75, width: 1, height: 1 }
    }
    fn u32_at(bytes: &[u8], at: usize) -> u32 {
        u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap())
    }

    #[test]
    fn valid_png_and_selection_match_the_shared_kotlin_golden() {
        let png = unhex(GOLDEN_PNG);
        let image = image::load_from_memory(&png).unwrap().to_rgba8();
        assert_eq!(image.dimensions(), (1, 1));
        assert_eq!(image.get_pixel(0, 0).0, [9, 16, 24, 255]);
        let text = golden_page().page_text.unwrap();
        assert_eq!(super::super::selection::wire(Ok(text), 0, 1), unhex(GOLDEN_ZFT3));
        let expected = unhex(GOLDEN_WDR1_ZFR4);
        let mut bytes = Vec::new();
        write_display(&mut bytes, Ok(WordDisplayPage { page: golden_page(), palette: palette(),
            semantic_applied: true }), palette(), None).unwrap();
        assert_eq!(bytes, expected);
        assert_eq!(&bytes[16..], super::super::wire(Ok(golden_page())).as_slice());
    }

    // At most512 bytes retained; short writes and one exact payload failure are deterministic.
    struct BoundedSink {
        bytes: Vec<u8>,
        chunk: usize,
        fail_at: Option<usize>,
        calls: usize,
        failures: usize,
    }
    impl Write for BoundedSink {
        fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
            self.calls += 1;
            if bytes.is_empty() { return Ok(0); }
            if self.fail_at == Some(self.bytes.len()) {
                self.failures += 1;
                return Err(io::Error::new(io::ErrorKind::BrokenPipe, "fixture payload sink failure"));
            }
            let until_failure = self.fail_at.map_or(usize::MAX, |at| at - self.bytes.len());
            let size = bytes.len().min(self.chunk).min(until_failure);
            if self.bytes.len() + size > 512 {
                return Err(io::Error::new(io::ErrorKind::Other, "fixture byte limit"));
            }
            self.bytes.extend_from_slice(&bytes[..size]);
            Ok(size)
        }
        fn flush(&mut self) -> io::Result<()> { Ok(()) }
    }

    #[test]
    fn streaming_writer_completes_short_writes_and_propagates_a_payload_error() {
        let expected = unhex(GOLDEN_WDR1_ZFR4);
        let mut sink = BoundedSink { bytes: Vec::with_capacity(512), chunk: 3,
            fail_at: None, calls: 0, failures: 0 };
        write_display(&mut sink, Ok(WordDisplayPage { page: golden_page(), palette: palette(),
            semantic_applied: true }), palette(), None).unwrap();
        assert_eq!(sink.bytes, expected);
        assert!(sink.calls > 4 && sink.failures == 0);
        // Envelope16 + ZFR4header40 + one raster rectangle16 + note6, then11 PNG bytes.
        let fail_at = 16 + 40 + 16 + 6 + 11;
        let mut sink = BoundedSink { bytes: Vec::with_capacity(512), chunk: 3,
            fail_at: Some(fail_at), calls: 0, failures: 0 };
        let error = write_display(&mut sink, Ok(WordDisplayPage { page: golden_page(), palette: palette(),
            semantic_applied: true }), palette(), None).unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::BrokenPipe);
        assert_eq!(error.to_string(), "fixture payload sink failure");
        assert_eq!(sink.failures, 1);
        assert_eq!(sink.bytes, expected[..fail_at]);
    }

    #[test]
    fn applied_and_fallback_regions_preserve_fractional_inner_bytes() {
        let region = fractional_region();
        for semantic_applied in [false, true] {
            let mut native = golden_page();
            native.page_text = None;
            let mut authored = golden_page();
            authored.page_text = None;
            let expected = super::super::wire_region(Ok(authored), region);
            let mut bytes = Vec::new();
            write_display(&mut bytes, Ok(WordDisplayPage { page: native, palette: palette(),
                semantic_applied }), palette(), Some(region)).unwrap();
            assert_eq!(u32_at(&bytes, 4), u32::from(semantic_applied));
            assert_eq!(u32_at(&bytes, 8), 0xff091018);
            assert_eq!(u32_at(&bytes, 12), 0xffeee6db);
            assert_eq!(&bytes[16..], expected.as_slice());
            assert_eq!(&bytes[16..20], b"ZFR3");
            // Exact IEEE754 little-endian fractions from the independent golden specification.
            assert_eq!(&bytes[52..68], unhex("0000003e0000803e0000603f0000403f").as_slice());
            assert_eq!(u32_at(&bytes, 24), region.width);
            assert_eq!(u32_at(&bytes, 28), region.height);
        }
    }

    fn assert_native_error(bytes: &[u8], message: &str, region: Option<Region>) {
        assert_eq!(&bytes[..4], b"WDR1");
        assert_eq!(u32_at(bytes, 4), 0);
        assert_eq!(u32_at(bytes, 8), 0xff091018);
        assert_eq!(u32_at(bytes, 12), 0xffeee6db);
        let inner = &bytes[16..];
        let expected = match region {
            Some(region) => super::super::wire_region(Err(message.into()), region),
            None => super::super::wire(Err(message.into())),
        };
        assert_eq!(inner, expected.as_slice());
        assert_eq!(&inner[..4], if region.is_some() { b"ZFR3" } else { b"ZFR2" });
        // Native errors have zero format/dimensions/page/count/data, not a synthetic success shape.
        for offset in [4, 8, 12, 16, 20, 28] { assert_eq!(u32_at(inner, offset), 0); }
        assert_eq!(u32_at(inner, 24), message.len() as u32);
        assert_eq!(u32_at(inner, 32), u32::MAX);
        let header = if region.is_some() {
            assert_eq!(&inner[36..52], unhex("0000003e0000803e0000603f0000403f").as_slice());
            52
        } else { 36 };
        assert_eq!(&inner[header..], message.as_bytes());
    }

    #[test]
    fn full_and_region_errors_keep_native_metadata_and_never_claim_applied() {
        for region in [None, Some(fractional_region())] {
            for message in ["CANCELLED", "Visual reader time limit"] {
                let mut bytes = Vec::new();
                assert!(!write_display(&mut bytes, Err(message.into()), palette(), region).unwrap());
                assert_native_error(&bytes, message, region);
            }
            let mut invalid = golden_page();
            invalid.format = 2;
            let mut bytes = Vec::new();
            assert!(!write_display(&mut bytes, Ok(WordDisplayPage { page: invalid, palette: palette(),
                semantic_applied: true }), palette(), region).unwrap());
            assert_native_error(&bytes, "Reader paint receipt mismatch", region);
        }
    }

    struct ReceiptDirectory(std::path::PathBuf);
    impl Drop for ReceiptDirectory {
        fn drop(&mut self) { let _ = std::fs::remove_dir_all(&self.0); }
    }

    #[test]
    fn reader_file_output_preserves_existing_source_and_prior_receipt() {
        let suffix = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
            .unwrap().as_nanos();
        let directory = std::env::temp_dir().join(format!("alldoc-reader-output-{}-{suffix}", std::process::id()));
        // Cleanup ownership starts only after creating a new directory successfully.
        std::fs::create_dir(&directory).unwrap();
        let directory = ReceiptDirectory(directory);
        let source = directory.0.join("original.docx");
        let original = b"original user document bytes; this fixture does not render them";
        std::fs::write(&source, original).unwrap();
        let result = || Ok(WordDisplayPage { page: golden_page(), palette: palette(), semantic_applied: true });
        let error = write_word_display_file(&source, result(), palette(), None).unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::AlreadyExists);
        assert_eq!(std::fs::read(&source).unwrap(), original);

        let receipt = directory.0.join("receipt");
        write_word_display_file(&receipt, result(), palette(), None).unwrap();
        let saved = std::fs::read(&receipt).unwrap();
        assert_eq!(saved, unhex(GOLDEN_WDR1_ZFR4));
        let error = write_word_display_file(&receipt, Err("CANCELLED".into()), palette(), None).unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::AlreadyExists);
        assert_eq!(std::fs::read(&receipt).unwrap(), saved);
        assert_eq!(std::fs::read(&source).unwrap(), original);
    }
}
