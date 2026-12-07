//! Portable loading for the existing bounded Rust semantic preview formats.
//!
//! Run I/O and parsing on a worker. Android/provider URI handling belongs to the
//! platform adapter; pass the open stream (not the URI) to [`read_external`].

use crate::formats::{self, Admission, Container, Content, Format, Use};
use alldoc_documents::{cancelled, limit, unsupported, INPUT};
use std::{
    fmt,
    fs::{self, File, Metadata},
    io::{self, Read},
    path::Path,
};

pub use alldoc_documents::{Document, Error, Result};

/// Load a semantic document directly from bytes; no bridge or transport encoding.
pub fn load(input: &[u8], name: &str, cancel: &mut dyn FnMut() -> bool) -> Result<Document> {
    // The ordinary Office dispatcher does not implement FictionBook. Reuse
    // the existing bounded, namespace-validating FB2 decoder after the same
    // content admission as the external reader; filenames confer no authority.
    if matches!(formats::admit("", None, formats::probe_prefix(input, false), Use::ExplicitOpen),
        Admission::Read(Format::Fb2)) {
        return alldoc_documents::preview_fb2_for_picker(input, cancel);
    }
    alldoc_documents::preview(input, name, cancel)
}

#[derive(Debug)]
pub enum OpenError {
    Io(io::Error),
    Parse(Error),
}

impl fmt::Display for OpenError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Io(error) => error.fmt(f),
            Self::Parse(error) => error.fmt(f),
        }
    }
}

impl std::error::Error for OpenError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Io(error) => Some(error),
            Self::Parse(error) => Some(error),
        }
    }
}

/// Scope of the selected document's semantic alternative, not a layout route.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) enum ExternalTextKind {
    Document,
    /// Stored cell values with zero-based worksheet coordinates, not number formats.
    Sheet,
    /// Text grouped by slide in source order; section names are not page geometry.
    Slides,
    /// Authored drawing-page text in source order, with no drawing or slide layout.
    DrawingPages,
}

/// Classify decoded content, not a filename, MIME type, or package signature.
/// These are parser families, not verified extensions or OOXML subtypes.
/// Classifying a result alone does not establish visibility. The picker explicitly
/// omits hidden OOXML and ODF sheets/slides; binary Office may include hidden content.
pub(crate) fn external_text_kind(doc: &Document) -> Option<ExternalTextKind> {
    match doc.format.as_str() {
        "RTF" | "DOC" | "DOCX" | "ODT" | "FODT" | "EPUB" | "FB2" => Some(ExternalTextKind::Document),
        "XLS" | "XLSX" | "ODS" | "FODS" => Some(ExternalTextKind::Sheet),
        "PPT" | "PPTX" | "ODP" | "FODP" => Some(ExternalTextKind::Slides),
        "ODG" | "FODG" => Some(ExternalTextKind::DrawingPages),
        _ => None,
    }
}

/// Worker entry for an unnamed provider stream, including a pipe with no length
/// or seek support. Cancellation is cooperative between reads and in the parser;
/// it cannot preempt a stalled provider syscall. The shell bounds its workers.
/// Returns semantic data only; this does not replace the normal layout renderer.
pub(crate) fn read_external(
    input: impl Read,
    cancel: &mut dyn FnMut() -> bool,
) -> std::result::Result<Document, OpenError> {
    let bytes = read_bounded(input, 0, cancel)?;
    check_cancelled(cancel)?;
    let content = formats::probe_prefix(&bytes, false);
    let admission = formats::admit("", None, content, Use::ExplicitOpen);
    let not_readable = || OpenError::Parse(unsupported("No supported text preview for this document"));
    let container = match admission {
        Admission::Read(Format::Fb2) => {
            return alldoc_documents::preview_fb2_for_picker(&bytes, cancel).map_err(OpenError::Parse);
        }
        Admission::Read(Format::Rtf) => None,
        // The typed loader inspects the complete ZIP directory / compound streams.
        // A signature allows validation, not a successful open.
        Admission::InspectZip => Some(Container::Zip),
        Admission::Validate { container: Container::Compound, hint: None } => Some(Container::Compound),
        Admission::Reject if matches!(content, Content::Xml | Content::PlainText) => {
            // The bounded prefix is a routing hint only. The full parser checks
            // a qualified root, media declaration, and matching body before the
            // four flat ODF identities can leave this path.
            let doc = alldoc_documents::preview_for_picker(&bytes, cancel).map_err(OpenError::Parse)?;
            return if matches!(doc.format.as_str(), "FODT" | "FODS" | "FODP" | "FODG") {
                Ok(doc)
            } else {
                Err(not_readable())
            };
        }
        _ => return Err(not_readable()),
    };
    let doc = alldoc_documents::preview_for_picker(&bytes, cancel)
        .map_err(OpenError::Parse)?;
    let matches_container = match container {
        None => doc.format == "RTF",
        Some(c) => c.decoded(&doc.format).is_some(),
    };
    if matches_container && external_text_kind(&doc).is_some() {
        Ok(doc)
    } else {
        Err(not_readable())
    }
}

/// Load a regular file from an app-controlled local path. Do not pass provider
/// URIs or paths that can concurrently be replaced with special files.
pub fn open(
    path: &Path,
    cancel: &mut dyn FnMut() -> bool,
) -> std::result::Result<Document, OpenError> {
    check_cancelled(cancel)?;
    regular_size(fs::metadata(path).map_err(OpenError::Io)?)?;
    let file = File::open(path).map_err(OpenError::Io)?;
    let size_hint = regular_size(file.metadata().map_err(OpenError::Io)?)?;
    let bytes = read_bounded(file, size_hint, cancel)?;
    let name = path.file_name().and_then(std::ffi::OsStr::to_str).unwrap_or("");
    load(&bytes, name, cancel).map_err(OpenError::Parse)
}

fn input_limit() -> OpenError {
    OpenError::Parse(limit("Document input exceeds 16 MiB"))
}

fn regular_size(metadata: Metadata) -> std::result::Result<usize, OpenError> {
    if !metadata.is_file() {
        return Err(OpenError::Io(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Document path is not a regular file",
        )));
    }
    if metadata.len() > INPUT as u64 {
        return Err(input_limit());
    }
    Ok(metadata.len() as usize)
}

fn check_cancelled(cancel: &mut dyn FnMut() -> bool) -> std::result::Result<(), OpenError> {
    if cancel() {
        return Err(OpenError::Parse(cancelled()));
    }
    Ok(())
}

fn read_bounded(
    mut input: impl Read,
    size_hint: usize,
    cancel: &mut dyn FnMut() -> bool,
) -> std::result::Result<Vec<u8>, OpenError> {
    let mut bytes = Vec::with_capacity(size_hint);
    let mut chunk = [0; 32 * 1024];
    loop {
        check_cancelled(cancel)?;
        // The extra byte distinguishes EOF at the exact bound from oversized input.
        let available = (INPUT + 1 - bytes.len()).min(chunk.len());
        let n = match input.read(&mut chunk[..available]) {
            Ok(0) => return Ok(bytes),
            Ok(n) => n,
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(OpenError::Io(error)),
        };
        let needed = bytes.len() + n;
        if needed > INPUT {
            return Err(input_limit());
        }
        if needed > bytes.capacity() {
            let capacity = needed.max((bytes.capacity() * 2).min(INPUT));
            bytes.reserve_exact(capacity - bytes.len());
        }
        bytes.extend_from_slice(&chunk[..n]);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const GUIDE: &[u8] = include_bytes!("../../../app/src/main/assets/examples/office/office-guide.rtf");

    macro_rules! office {
        ($ext:literal) => {
            include_bytes!(concat!("../../../app/src/main/assets/examples/office/office-guide.", $ext)).as_slice()
        };
    }

    #[test]
    fn bundled_rtf_returns_original_blocks_and_bold_title() {
        let doc = load(GUIDE, "not-an-rtf.epub", &mut || false).unwrap();
        assert_eq!(doc.format, "RTF");
        assert!(!doc.truncated);
        let [section] = doc.sections.as_slice() else { panic!("expected one section") };
        assert_eq!((section.title.as_str(), section.kind), ("Document", "document"));
        assert!(section.blocks.iter().map(|block| block.text.as_str()).eq([
            "AllDoc field guide",
            "Normal view scrolls vertically.",
            "Present view shows one page at a time.",
            "Second page",
            "Keep a notebook close and a reading list short.",
        ]));
        let [style] = section.blocks[0].styles.as_slice() else { panic!("expected one style") };
        assert_eq!((style.start, style.end, style.flags), (0, 18, 1));
    }

    #[test]
    fn opens_bundled_word_package_from_a_local_path() {
        let path = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../app/src/main/assets/examples/office/office-guide.docx");
        let doc = open(&path, &mut || false).unwrap();
        assert_eq!(doc.format, "DOCX");
        let blocks = &doc.sections[0].blocks;
        assert!(blocks.iter().any(|block| block.text == "AllDoc field guide"));
        assert!(blocks.iter().any(|block| block.text == "Second page"));
    }

    #[test]
    fn distinguishes_unsupported_malformed_and_cancelled() {
        // Valid empty ZIP, not an Office or EPUB package.
        let mut empty_zip = [0; 22];
        empty_zip[..4].copy_from_slice(b"PK\x05\x06");
        for (bytes, code) in [
            (b"not a document".as_slice(), "UNSUPPORTED"),
            (empty_zip.as_slice(), "UNSUPPORTED"),
            (b"PK\x03\x04".as_slice(), "MALFORMED"),
            (b"{\\rtf1 unclosed".as_slice(), "MALFORMED"),
        ] {
            assert_eq!(load(bytes, "example.docx", &mut || false).unwrap_err().code, code);
        }
        assert_eq!(load(GUIDE, "guide.rtf", &mut || true).unwrap_err().code, "CANCELLED");
    }

    #[test]
    fn selected_fb2_fixture_reaches_prose_reader_without_admitting_generic_xml() {
        let bytes = include_bytes!("../../documents/fixtures/fb2-visible-source.fb2");
        let doc = read_external(bytes.as_slice(), &mut || false).unwrap();
        assert_eq!(external_text_kind(&doc), Some(ExternalTextKind::Document));
        assert!(doc.sections[0].blocks.iter().filter(|b| b.kind == "cell")
            .map(|b| b.text.as_str()).eq(["Mark", "Depth", "Amber", "Nine feet"]));
        for other in ["<FictionBook xmlns='urn:foreign'><body>not FB2</body></FictionBook>",
                      "<html><body><p>not FB2</p></body></html>", "<root/>", "plain text"] {
            assert!(read_external(other.as_bytes(), &mut || false).is_err());
        }
    }

    #[test]
    fn unnamed_fb2_pi_uses_the_strict_typed_document_reader() {
        const BOOK: &str = "<FictionBook xmlns='http://www.gribuser.ru/xml/fictionbook/2.0'><body><section><p>Read the tide.</p><p>Back ashore.</p></section></body></FictionBook>";
        let qualified = |input: &[u8]| {
            let doc = read_external(input, &mut || false).unwrap();
            assert_eq!(doc.format, "FB2");
            assert_eq!(external_text_kind(&doc), Some(ExternalTextKind::Document));
            assert!(doc.sections.iter().flat_map(|section| &section.blocks).map(|block| block.text.as_str())
                .eq(["Read the tide.", "Back ashore."]));
        };
        qualified(format!("<?reader mode='book'?>{BOOK}<?édition?>").as_bytes());
        let utf8 = format!("<?xml version='1.0' encoding='UTF-8' standalone='yes'?>\n<?reader?>{BOOK}");
        qualified(utf8.as_bytes());
        let mut with_bom = b"\xef\xbb\xbf".to_vec();
        with_bom.extend_from_slice(utf8.as_bytes());
        qualified(&with_bom);

        for (le, correct, wrong) in [(true, "UTF-16LE", "UTF-16BE"), (false, "UTF-16BE", "UTF-16LE")] {
            let physical = |declared| {
                let xml = format!("<?xml version='1.0' encoding='{declared}'?><?reader?>{BOOK}");
                let mut bytes = if le { vec![0xff, 0xfe] } else { vec![0xfe, 0xff] };
                for unit in xml.encode_utf16() {
                    bytes.extend(if le { unit.to_le_bytes() } else { unit.to_be_bytes() });
                }
                bytes
            };
            qualified(&physical(correct));
            qualified(&physical("UTF-16"));
            assert!(read_external(physical(wrong).as_slice(), &mut || false).is_err());
            assert!(read_external(physical("UTF-8").as_slice(), &mut || false).is_err());
        }

        // Prefix nomination succeeds in each case; the full FB2 decoder must
        // reject a mismatched encoding, bad declaration grammar or late token.
        for malformed in [
            format!("<?xml version='1.0' encoding='UTF-16'?><?reader?>{BOOK}"),
            format!("<?xml version='1.0' standalone='yes' encoding='UTF-8'?><?reader?>{BOOK}"),
            format!("<?xml encoding='UTF-8'?><?reader?>{BOOK}"),
            format!("<?xml version='1.0' version='1.0'?><?reader?>{BOOK}"),
            format!("<!--bad -- comment--><?reader?>{BOOK}"),
            format!("<?reader?>{BOOK}<?xml version='1.0'?>"),
            format!("<?reader?>{BOOK}<?1bad?>"),
            format!("<?reader?>{BOOK}<!--bad -- comment-->"),
        ] {
            assert_eq!(formats::probe_prefix(malformed.as_bytes(), false), Content::Recognized(Format::Fb2));
            assert!(read_external(malformed.as_bytes(), &mut || false).is_err(), "{malformed}");
        }
        for content in ["Tide\u{fffe}", "Tide\u{ffff}", "Tide&#xFFFF;", "Tide&#65534;", "Tide&#0;", "Tide&#x0;"] {
            let bad = format!("<?reader?>{}", BOOK.replacen("Read the tide.", content, 1));
            assert_eq!(formats::probe_prefix(bad.as_bytes(), false), Content::Recognized(Format::Fb2));
            assert!(read_external(bad.as_bytes(), &mut || false).is_err(), "{content:?}");
        }
        let bad_attribute = format!("<?reader?>{}", BOOK.replacen("<p>", "<p id='&#xFFFF;'>", 1));
        assert_eq!(formats::probe_prefix(bad_attribute.as_bytes(), false), Content::Recognized(Format::Fb2));
        assert!(read_external(bad_attribute.as_bytes(), &mut || false).is_err());
        for prefix in ["<?1bad?>", "<?reader?><?xml version='1.0'?>", "<?reader?><!DOCTYPE FictionBook>",
                       "<?reader?><!--outer<!--nested-->", "<?reader?><!--unterminated"] {
            assert!(read_external(format!("{prefix}{BOOK}").as_bytes(), &mut || false).is_err(), "{prefix}");
        }
        let foreign = b"<?reader?><FictionBook xmlns='urn:foreign'><body><p>Tide</p></body></FictionBook>";
        assert_eq!(formats::probe_prefix(foreign, false), Content::Recognized(Format::Fb2));
        assert!(read_external(foreign.as_slice(), &mut || false).is_err());
        for other in [b"<?reader?><html/>".as_slice(), b"<?reader?><svg/>", b"<?reader?><root/>"] {
            assert!(read_external(other, &mut || false).is_err());
        }
    }

    #[test]
    fn unnamed_flat_odf_retains_the_original_path_for_a_unicode_pi() {
        let original = std::str::from_utf8(office!("fodt")).unwrap();
        let (decl, body) = original.split_once("?>").unwrap();
        const PI: &str = "<?édition version='1'?>";
        for source in [format!("{PI}{body}"), format!("{decl}?>{PI}{body}")] {
            assert_eq!(formats::probe_prefix(source.as_bytes(), false), Content::Xml);
            let doc = read_external(source.as_bytes(), &mut || false).unwrap();
            assert_eq!(doc.format, "FODT");
            assert!(doc.sections.iter().flat_map(|s| &s.blocks).any(|b| b.text.contains("AllDoc field guide")));
        }
    }

    #[test]
    fn external_pipe_needs_neither_a_name_nor_a_seek() {
        use std::io::Write;
        let (input, mut output) = io::pipe().unwrap();
        let writer = std::thread::spawn(move || output.write_all(GUIDE).unwrap());
        let doc = read_external(input, &mut || false).unwrap();
        writer.join().unwrap();
        assert_eq!(doc.format, "RTF");
        assert_eq!(doc.sections[0].blocks[0].text, "AllDoc field guide");
    }

    #[test]
    fn unnamed_containers_must_decode_to_a_supported_text_family() {
        for (bytes, format) in [(office!("docx"), "DOCX"), (office!("doc"), "DOC"),
                                (office!("odt"), "ODT"), (office!("epub"), "EPUB"), (office!("fodt"), "FODT")] {
            let doc = read_external(bytes, &mut || false).unwrap();
            assert_eq!(doc.format, format);
            assert_eq!(external_text_kind(&doc), Some(ExternalTextKind::Document));
            assert!(doc.sections.iter().flat_map(|s| &s.blocks).any(|b| b.text.contains("AllDoc field guide")));
        }
        for bytes in [office!("pdf"), office!("pages"), b"# Unnamed text".as_slice(),
                      b"<html><body><p>Not ODF</p></body></html>".as_slice(),
                      br#"<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><p>Not ODF</p></body></html>"#.as_slice(),
                      br#"<?xml version="1.0"?><document xmlns="tag:example.test,2026:generic"><body>Not ODF</body></document>"#.as_slice()] {
            assert!(matches!(read_external(bytes, &mut || false),
                Err(OpenError::Parse(Error { code: "UNSUPPORTED", .. }))));
        }
        // Keep the actual ZIP signature and local parts, lose the end record.
        let docx = office!("docx");
        assert!(matches!(read_external(&docx[..docx.len() - 22], &mut || false),
            Err(OpenError::Parse(Error { code: "MALFORMED", .. }))));
    }

    #[test]
    fn external_sheets_keep_authored_sheet_and_cell_coordinates() {
        for (bytes, format) in [(office!("xlsx"), "XLSX"), (office!("ods"), "ODS"), (office!("fods"), "FODS")] {
            let doc = read_external(bytes, &mut || false).unwrap();
            assert_eq!(doc.format, format);
            assert_eq!(external_text_kind(&doc), Some(ExternalTextKind::Sheet));
            assert!(!doc.truncated);
            let [sheet] = doc.sections.as_slice() else { panic!("expected one sheet") };
            assert_eq!((sheet.kind, sheet.title.as_str()), ("sheet", "Reading plan"));
            assert_eq!(sheet.source_ordinal(), Some(1));
            if format == "FODS" {
                let rows = [
                    ["AllDoc reading plan", "Minutes", "Status"],
                    ["Field guide", "15", "Read"],
                    ["Research notes", "30", "Next"],
                    ["Short story", "20", "Saved"],
                ];
                let expected: Vec<_> = rows.into_iter().enumerate().flat_map(|(r, row)| {
                    row.into_iter().enumerate().map(move |(c, text)| ("cell", r as i32, c as i32, text))
                }).collect();
                let actual: Vec<_> = sheet.blocks.iter()
                    .map(|b| (b.kind, b.row, b.column, b.text.as_str())).collect();
                assert_eq!(actual, expected);
            } else {
                for (row, column, text) in [(0, 0, "AllDoc reading plan"), (1, 1, "15"), (3, 2, "Saved")] {
                    assert!(sheet.blocks.iter().any(|block|
                        (block.kind, block.row, block.column, block.text.as_str()) == ("cell", row, column, text)));
                }
            }
        }
    }

    #[test]
    fn unnamed_biff8_sheet_returns_the_stored_cells_at_their_addresses() {
        let doc = read_external(office!("xls"), &mut || false).unwrap();
        assert_eq!(doc.format, "XLS");
        assert_eq!(external_text_kind(&doc), Some(ExternalTextKind::Sheet));
        assert!(!doc.truncated);
        let [sheet] = doc.sections.as_slice() else { panic!("expected one BIFF8 worksheet") };
        assert_eq!((sheet.kind, sheet.title.as_str()), ("sheet", "Reading plan"));

        let rows = [
            ["AllDoc reading plan", "Minutes", "Status"],
            ["Field guide", "15", "Read"],
            ["Research notes", "30", "Next"],
            ["Short story", "20", "Saved"],
        ];
        let expected = rows.into_iter().enumerate().flat_map(|(r, row)| {
            row.into_iter().enumerate().map(move |(c, text)| ("cell", r as i32, c as i32, text))
        });
        assert!(sheet.blocks.iter().map(|b| (b.kind, b.row, b.column, b.text.as_str())).eq(expected));
    }

    #[test]
    fn unnamed_binary_presentation_keeps_current_slide_text_in_list_order() {
        let doc = read_external(office!("ppt"), &mut || false).unwrap();
        assert_eq!(doc.format, "PPT");
        assert_eq!(external_text_kind(&doc), Some(ExternalTextKind::Slides));
        assert!(!doc.truncated);
        let slides = [
            ["AllDoc field guide", "Five pages. Two ways to read.", "AllDoc / 1 of 5"],
            ["Read without interruption", "Normal view scrolls from top to bottom.", "AllDoc / 2 of 5"],
            ["One page at a time", "Presentation view snaps to a single page.", "AllDoc / 3 of 5"],
            ["Keep the useful details", "Notes and comments stay beside the document.", "AllDoc / 4 of 5"],
            ["Make room for questions", "Return to any page and carry on reading.", "AllDoc / 5 of 5"],
        ];
        assert_eq!(doc.sections.len(), slides.len());
        for (i, (section, expected)) in doc.sections.iter().zip(slides).enumerate() {
            assert_eq!(section.kind, "slide");
            assert_eq!(section.title, format!("Slide {}", i + 1));
            assert!(section.blocks.iter().map(|b| (b.kind, b.text.as_str()))
                .eq(expected.map(|p| ("paragraph", p))));
        }
    }

    #[test]
    fn compound_signature_or_encryption_marker_does_not_admit_a_preview() {
        // Valid signature, incomplete CFB header: preserve the decoder error.
        assert!(matches!(read_external(&office!("xls")[..8], &mut || false),
            Err(OpenError::Parse(Error { code: "MALFORMED", .. }))));

        // Change only the checked-in PPT CurrentUserAtom's clear token to its
        // encrypted counterpart. The payload isn't ciphertext; this checks that
        // the picker's classifier cannot swallow the parser's ENCRYPTED result.
        let mut ppt = office!("ppt").to_vec();
        let header = [0, 0, 0xf6, 0x0f, 36, 0, 0, 0, 20, 0, 0, 0];
        let mut starts = ppt.windows(header.len()).enumerate().filter(|(_, w)| *w == header);
        let offset = starts.next().expect("missing CurrentUserAtom").0 + header.len();
        assert!(starts.next().is_none());
        assert_eq!(&ppt[offset..offset + 4], &0xe391c05fu32.to_le_bytes());
        ppt[offset..offset + 4].copy_from_slice(&0xf3d1c4dfu32.to_le_bytes());
        assert!(matches!(read_external(ppt.as_slice(), &mut || false),
            Err(OpenError::Parse(Error { code: "ENCRYPTED", .. }))));
    }

    #[test]
    fn bounded_external_sheet_keeps_its_partial_result() {
        // Repeated ODF rows and cells exceed the parser's retained block budget.
        let bytes = include_bytes!("../../documents/fixtures/repeated-cells.ods");
        let doc = read_external(bytes.as_slice(), &mut || false).unwrap();
        assert_eq!(external_text_kind(&doc), Some(ExternalTextKind::Sheet));
        assert!(doc.truncated);
        assert_eq!(doc.sections.iter().map(|sheet| sheet.blocks.len()).sum::<usize>(), 4096);
    }

    #[test]
    fn external_slides_keep_authored_order_without_speaker_notes() {
        let titles = ["AllDoc field guide", "Read without interruption", "One page at a time",
                      "Keep the useful details", "Make room for questions"];
        for (bytes, format) in [(office!("pptx"), "PPTX"), (office!("odp"), "ODP"), (office!("fodp"), "FODP")] {
            let doc = read_external(bytes, &mut || false).unwrap();
            assert_eq!(doc.format, format);
            assert_eq!(external_text_kind(&doc), Some(ExternalTextKind::Slides));
            assert!(!doc.truncated);
            assert_eq!(doc.sections.len(), titles.len());
            for (i, (slide, title)) in doc.sections.iter().zip(titles).enumerate() {
                assert_eq!(slide.kind, "slide");
                assert_eq!(slide.source_ordinal(), Some(i + 1));
                if format == "PPTX" {
                    assert_eq!(slide.title, format!("Slide {}", i + 1));
                } else {
                    assert_eq!(slide.title, format!("Page {}", i + 1));
                }
                assert!(slide.blocks.iter().any(|block| block.text == title));
                assert!(slide.blocks.iter().all(|block| !block.text.contains("Speaker note")));
            }
        }
    }

    #[test]
    fn external_drawings_are_authored_pages_not_slides() {
        for (bytes, format) in [(office!("odg"), "ODG"), (office!("fodg"), "FODG")] {
            let doc = read_external(bytes, &mut || false).unwrap();
            assert_eq!(doc.format, format);
            assert_eq!(external_text_kind(&doc), Some(ExternalTextKind::DrawingPages));
            assert!(doc.sections.iter().map(|s| (s.kind, s.title.as_str(), s.source_ordinal()))
                .eq([("page", "Page 1", Some(1)), ("page", "Page 2", Some(2))]));
            if format == "FODG" {
                assert!(!doc.truncated);
                let paragraphs = [
                    ["AllDoc field guide", "Five pages. Two ways to read.", "AllDoc / 1 of 5"],
                    ["Read without interruption", "Normal view scrolls from top to bottom.", "AllDoc / 2 of 5"],
                ];
                for (page, expected) in doc.sections.iter().zip(paragraphs) {
                    let actual: Vec<_> = page.blocks.iter().map(|b| (b.kind, b.text.as_str())).collect();
                    assert_eq!(actual, expected.map(|text| ("paragraph", text)), "{}", page.title);
                }
            } else {
                assert!(doc.sections[0].blocks.iter().any(|b| b.text == "AllDoc field guide"));
                assert!(doc.sections[1].blocks.iter().any(|b| b.text == "Read without interruption"));
            }
            assert!(doc.sections.iter().flat_map(|s| &s.blocks).all(|b| b.row == -1 && b.column == -1));
            let standard = load(bytes, "", &mut || false).unwrap();
            assert_eq!(standard.format, "ODG");
            assert!(standard.sections.iter().all(|s| s.kind == "slide" && s.source_ordinal().is_none()));
        }
    }

    #[test]
    fn cancelled_and_oversized_external_streams_do_not_reach_decode() {
        let mut bytes = GUIDE;
        assert!(matches!(read_external(&mut bytes, &mut || true),
            Err(OpenError::Parse(Error { code: "CANCELLED", .. }))));
        assert_eq!(bytes.len(), GUIDE.len());
        let mut extra = io::repeat(b' ').take(INPUT as u64 + 2);
        assert!(matches!(read_external(&mut extra, &mut || false),
            Err(OpenError::Parse(Error { code: "LIMIT", .. }))));
        assert_eq!(extra.limit(), 1);
    }

    #[test]
    fn honours_actual_read_bound_even_with_zero_size_hint() {
        let exact = io::repeat(0).take(INPUT as u64);
        assert_eq!(read_bounded(exact, 0, &mut || false).unwrap().len(), INPUT);
        let oversized = io::repeat(0).take(INPUT as u64 + 1);
        assert!(matches!(read_bounded(oversized, 0, &mut || false),
            Err(OpenError::Parse(Error { code: "LIMIT", .. }))));
    }
}
