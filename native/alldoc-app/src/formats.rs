//! Document admission for the reader, library and explicit opens. A filename/MIME hint
//! is usable before I/O; only the content path decides which reader may open the bytes.
//! Container inspection and rendering belong to their respective decoders.

use std::borrow::Cow;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Reader {
    Pdf, OpenXmlWord, BinaryWord, OpenXmlSheet, BinarySheet, OpenXmlSlides, BinarySlides,
    OdfText, OdfSheet, OdfSlides, OdfDrawing, Rtf, Epub, FictionBook, Markdown, Tex,
    Mermaid, Graphviz, IworkPreview,
}

const WORD: &str = "application/msword";
const PPT: &str = "application/vnd.ms-powerpoint";
const MD: &str = "text/markdown";
const DOT: &str = "text/vnd.graphviz";
const MMD: &str = "text/vnd.mermaid";

macro_rules! registry {
    ($($id:ident, $ext:literal, $mime:expr, $reader:ident;)*) => {
        #[derive(Debug, Clone, Copy, PartialEq, Eq)]
        pub enum Format { $($id,)* }
        impl Format {
            pub const ALL: &'static [Self] = &[$(Self::$id,)*];
            pub const fn extension(self) -> &'static str {
                match self { $(Self::$id => $ext,)* }
            }
            pub const fn mime(self) -> &'static str {
                match self { $(Self::$id => $mime,)* }
            }
            pub const fn reader(self) -> Reader {
                match self { $(Self::$id => Reader::$reader,)* }
            }
        }
    };
}

// Within each shared MIME the first spelling is the canonical route for an unnamed file.
registry! {
    Pdf, "pdf", "application/pdf", Pdf;
    Docx, "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", OpenXmlWord;
    Docm, "docm", "application/vnd.ms-word.document.macroenabled.12", OpenXmlWord;
    Dotx, "dotx", "application/vnd.openxmlformats-officedocument.wordprocessingml.template", OpenXmlWord;
    Dotm, "dotm", "application/vnd.ms-word.template.macroenabled.12", OpenXmlWord;
    Doc, "doc", WORD, BinaryWord;
    Xlsx, "xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", OpenXmlSheet;
    Xlsm, "xlsm", "application/vnd.ms-excel.sheet.macroenabled.12", OpenXmlSheet;
    Xltx, "xltx", "application/vnd.openxmlformats-officedocument.spreadsheetml.template", OpenXmlSheet;
    Xltm, "xltm", "application/vnd.ms-excel.template.macroenabled.12", OpenXmlSheet;
    Xls, "xls", "application/vnd.ms-excel", BinarySheet;
    Pptx, "pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation", OpenXmlSlides;
    Pptm, "pptm", "application/vnd.ms-powerpoint.presentation.macroenabled.12", OpenXmlSlides;
    Ppsx, "ppsx", "application/vnd.openxmlformats-officedocument.presentationml.slideshow", OpenXmlSlides;
    Ppsm, "ppsm", "application/vnd.ms-powerpoint.slideshow.macroenabled.12", OpenXmlSlides;
    Potx, "potx", "application/vnd.openxmlformats-officedocument.presentationml.template", OpenXmlSlides;
    Potm, "potm", "application/vnd.ms-powerpoint.template.macroenabled.12", OpenXmlSlides;
    Ppt, "ppt", PPT, BinarySlides;
    Pps, "pps", PPT, BinarySlides;
    Pot, "pot", PPT, BinarySlides;
    Odt, "odt", "application/vnd.oasis.opendocument.text", OdfText;
    Ott, "ott", "application/vnd.oasis.opendocument.text-template", OdfText;
    Odm, "odm", "application/vnd.oasis.opendocument.text-master", OdfText;
    Oth, "oth", "application/vnd.oasis.opendocument.text-web", OdfText;
    Ods, "ods", "application/vnd.oasis.opendocument.spreadsheet", OdfSheet;
    Ots, "ots", "application/vnd.oasis.opendocument.spreadsheet-template", OdfSheet;
    Odp, "odp", "application/vnd.oasis.opendocument.presentation", OdfSlides;
    Otp, "otp", "application/vnd.oasis.opendocument.presentation-template", OdfSlides;
    Odg, "odg", "application/vnd.oasis.opendocument.graphics", OdfDrawing;
    Otg, "otg", "application/vnd.oasis.opendocument.graphics-template", OdfDrawing;
    Fodt, "fodt", "application/vnd.oasis.opendocument.text-flat-xml", OdfText;
    Fods, "fods", "application/vnd.oasis.opendocument.spreadsheet-flat-xml", OdfSheet;
    Fodp, "fodp", "application/vnd.oasis.opendocument.presentation-flat-xml", OdfSlides;
    Fodg, "fodg", "application/vnd.oasis.opendocument.graphics-flat-xml", OdfDrawing;
    Rtf, "rtf", "application/rtf", Rtf;
    Epub, "epub", "application/epub+zip", Epub;
    Fb2, "fb2", "application/x-fictionbook+xml", FictionBook;
    Md, "md", MD, Markdown;
    Markdown, "markdown", MD, Markdown;
    Tex, "tex", "application/x-tex", Tex;
    Mmd, "mmd", MMD, Mermaid;
    Mermaid, "mermaid", MMD, Mermaid;
    Gv, "gv", DOT, Graphviz;
    Dot, "dot", DOT, Graphviz;
    Pages, "pages", "application/vnd.apple.pages", IworkPreview;
    Numbers, "numbers", "application/vnd.apple.numbers", IworkPreview;
    Key, "key", "application/vnd.apple.keynote", IworkPreview;
}

impl Format {
    pub const fn group(self) -> &'static str {
        use Reader::*;
        match self.reader() {
            Pdf => "pdf",
            OpenXmlWord | BinaryWord => "word",
            OpenXmlSheet | BinarySheet => "spreadsheet",
            OpenXmlSlides | BinarySlides => "presentation",
            OdfText | OdfSheet | OdfSlides | OdfDrawing => "opendocument",
            Rtf => "rtf", Epub => "epub", FictionBook => "fictionbook", Markdown => "markdown",
            Tex => "tex", Mermaid => "mermaid", Graphviz => "graphviz", IworkPreview => "iwork",
        }
    }

    pub fn for_extension(ext: &str) -> Option<Self> {
        Self::ALL.iter().copied().find(|f| ext.eq_ignore_ascii_case(f.extension()))
    }

    pub fn for_mime(mime: &str) -> Option<Self> {
        let mime = media_type(mime);
        Self::ALL.iter().copied().find(|f| mime.eq_ignore_ascii_case(f.mime())).or_else(|| {
            const ALIASES: &[(&str, Format)] = &[
                ("text/x-tex", Format::Tex), ("text/rtf", Format::Rtf),
                ("application/x-rtf", Format::Rtf), ("text/x-rtf", Format::Rtf),
                ("application/x-iwork-pages-sffpages", Format::Pages),
                ("application/x-iwork-numbers-sffnumbers", Format::Numbers),
                ("application/x-iwork-keynote-sffkey", Format::Key),
            ];
            ALIASES.iter().find(|(m, _)| mime.eq_ignore_ascii_case(m)).map(|&(_, f)| f)
        })
    }

    fn text_hint(self) -> bool {
        matches!(self.reader(), Reader::Markdown | Reader::FictionBook | Reader::Tex |
            Reader::Mermaid | Reader::Graphviz)
    }

    fn flat_xml(self) -> bool {
        matches!(self, Self::Fodt | Self::Fods | Self::Fodp | Self::Fodg)
    }

    fn compound(self) -> bool {
        matches!(self.reader(), Reader::BinaryWord | Reader::BinarySheet | Reader::BinarySlides)
    }

    // Like the catalog, an incomplete ZIP keeps a compatible *family* as a provisional
    // hint (even .doc or .fodt). The decoded family determines the eventual reader.
    fn archive_family(self) -> bool {
        matches!(self.group(), "word" | "spreadsheet" | "presentation" | "opendocument" |
            "epub" | "iwork")
    }
}

fn provider_space(c: char) -> bool {
    matches!(c, '\u{9}'..='\u{d}' | '\u{1c}'..='\u{20}' | '\u{a0}' | '\u{1680}' |
        '\u{2000}'..='\u{200a}' | '\u{2028}' | '\u{2029}' | '\u{202f}' | '\u{205f}' | '\u{3000}')
}
fn media_type(mime: &str) -> &str { mime.split(';').next().unwrap_or("").trim_matches(provider_space) }
fn suffix(name: &str) -> &str { name.rsplit_once('.').map_or("", |(_, ext)| ext) }

fn excluded_name(name: &str) -> bool {
    let ext = suffix(name.trim_end_matches(provider_space));
    ["html","htm","xhtml","vcf","vcard","ics","ifb","ical","txt","log"]
        .iter().any(|e| ext.eq_ignore_ascii_case(e))
}

fn excluded_mime(mime: &str) -> bool {
    ["text/html","application/xhtml+xml","text/vcard","text/x-vcard","application/vcard",
     "application/x-vcard","text/directory","text/calendar","text/x-vcalendar",
     "application/ics","text/ics","application/ical","application/icalendar"]
        .iter().any(|m| media_type(mime).eq_ignore_ascii_case(m))
}

/// Provider/catalog metadata only. A picker carrier (e.g. text/plain) alone identifies nothing.
pub fn metadata_hint(name: &str, supplied_mime: Option<&str>) -> Option<Format> {
    let mime = media_type(supplied_mime.unwrap_or(""));
    if excluded_name(name) || excluded_mime(mime) { return None; }
    match Format::for_extension(suffix(name)) {
        Some(Format::Dot) if mime.eq_ignore_ascii_case(WORD) => Some(Format::Doc),
        Some(named) => Some(named),
        None => Format::for_mime(mime),
    }
}

/// Catalog visibility for a persisted provider record. A subsequent open probes bytes.
pub fn supported_record(name: &str, supplied_mime: Option<&str>) -> bool {
    let mime = media_type(supplied_mime.unwrap_or(""));
    if excluded_name(name) || excluded_mime(mime) { return false; }
    if mime.is_empty() || mime.eq_ignore_ascii_case("application/octet-stream") {
        return Format::for_extension(suffix(name)).is_some();
    }
    let content = if mime.eq_ignore_ascii_case("text/plain") { Content::PlainText }
        else if ["application/xml", "text/xml"].iter().any(|m| mime.eq_ignore_ascii_case(m)) { Content::Xml }
        else if mime.eq_ignore_ascii_case("application/x-ole-storage") { Content::Compound }
        else { return Format::for_mime(mime).is_some(); };
    !matches!(admit(name, supplied_mime, content, Use::Catalog), Admission::Reject)
}

/// History stored raw text and generic provider types in earlier releases.
pub fn supported_history(name: &str, supplied_mime: Option<&str>) -> bool {
    let mime = media_type(supplied_mime.unwrap_or(""));
    if mime.eq_ignore_ascii_case("text/plain") { return false; }
    if ["application/xml", "text/xml"].iter().any(|m| mime.eq_ignore_ascii_case(m)) {
        return !excluded_name(name) && Format::for_extension(suffix(name)).is_some();
    }
    supported_record(name, supplied_mime)
}

/// In priority order, as used by the shipped iWork preview reader. PDF selection depends
/// on an actual text backend/layer. JPEG has pixels only. Neither represents IWA body text.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SavedPreview { Pdf, Jpeg, WebJpeg, Thumbnail, MicroJpeg }

impl SavedPreview {
    pub const fn member(self) -> &'static str {
        match self {
            Self::Pdf => "QuickLook/Preview.pdf", Self::Jpeg => "preview.jpg",
            Self::WebJpeg => "preview-web.jpg", Self::Thumbnail => "QuickLook/Thumbnail.jpg",
            Self::MicroJpeg => "preview-micro.jpg",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Preview {
    /// Only file metadata and the missing-preview warning can be shown.
    Missing,
    /// Signature checked. The preview decoder must still validate the whole member.
    Member(SavedPreview),
    /// Preserve the identified iWork package and surface its preview open failure.
    Invalid(SavedPreview),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Content {
    Recognized(Format), PlainText, Xml, Compound, ZipSignature, UnresolvedZip, Unsupported,
    /// A content-types Override names the main part, but the directory lacks that member.
    DeclaredOffice(Format),
    /// Only a validated directory can supply this evidence. A saved preview alone
    /// still requires iWork identity from the filename/provider.
    Iwork { document_index: bool, preview: Preview },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Use { Catalog, ExplicitOpen }

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Container { Zip, Compound }

impl Container {
    /// Narrow completion path for the format returned by native/documents::preview.
    /// A signature or provisional hint cannot stand in for a successfully parsed document.
    pub fn decoded(self, format_id: &str) -> Option<Format> {
        match (self, format_id) {
            (Self::Compound, "DOC") => Some(Format::Doc),
            (Self::Compound, "XLS") => Some(Format::Xls),
            (Self::Compound, "PPT") => Some(Format::Ppt),
            (Self::Zip, "DOCX") => Some(Format::Docx),
            (Self::Zip, "XLSX") => Some(Format::Xlsx),
            (Self::Zip, "PPTX") => Some(Format::Pptx),
            (Self::Zip, "ODT") => Some(Format::Odt),
            (Self::Zip, "ODS") => Some(Format::Ods),
            (Self::Zip, "ODP") => Some(Format::Odp),
            (Self::Zip, "ODG") => Some(Format::Odg),
            (Self::Zip, "EPUB") => Some(Format::Epub),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Admission {
    Reject,
    Read(Format),
    /// Initial PK signature only. Inspect the directory before catalog admission.
    InspectZip,
    /// Never select authored iWork text from this result.
    Iwork { format: Format, preview: Preview },
    Validate { container: Container, hint: Option<Format> },
}

pub fn admit(name: &str, supplied_mime: Option<&str>, content: Content, usage: Use) -> Admission {
    if excluded_name(name) { return Admission::Reject; }
    let hint = metadata_hint(name, supplied_mime);
    let supplied = supplied_mime.and_then(Format::for_mime);
    match content {
        Content::ZipSignature => Admission::InspectZip,
        Content::DeclaredOffice(f @ (Format::Docx | Format::Xlsx | Format::Pptx)) =>
            Admission::Validate { container: Container::Zip, hint: Some(f) },
        Content::DeclaredOffice(_) => Admission::Reject,
        Content::Recognized(format) if format.reader() == Reader::IworkPreview => Admission::Reject,
        Content::Recognized(format) => Admission::Read(format),
        Content::PlainText | Content::Xml => hint.filter(|f| {
            if content == Content::Xml {
                (f.text_hint() && *f != Format::Tex) || f.flat_xml()
            } else { f.text_hint() }
        }).map_or(Admission::Reject, Admission::Read),
        Content::Iwork { document_index, preview } => {
            let archive_hint = if !document_index && !supplied_mime.is_some_and(excluded_mime) {
                hint.filter(|f| f.archive_family()).or(supplied)
            } else { hint };
            let named = archive_hint.filter(|f| f.reader() == Reader::IworkPreview);
            match (named, document_index, preview) {
                (Some(format), _, Preview::Member(_)) | (Some(format), true, _) =>
                    Admission::Iwork { format, preview },
                (None, true, _) => Admission::Iwork { format: Format::Pages, preview },
                // A saved preview alone has the same catalog/explicit-open policy as
                // an inconclusive ZIP. It does not establish the archive's type.
                (None, false, Preview::Member(_)) => admit(name, supplied_mime, Content::UnresolvedZip, usage),
                _ => Admission::Reject,
            }
        }
        Content::Compound | Content::UnresolvedZip => {
            let (container, candidate) = if content == Content::Compound {
                let named = if suffix(name).eq_ignore_ascii_case("dot") { Some(Format::Doc) }
                    else { hint.filter(|f| f.compound()).or(supplied.filter(|f| f.compound())) };
                (Container::Compound, named)
            } else {
                if supplied_mime.is_some_and(excluded_mime) { return Admission::Reject; }
                (Container::Zip, hint.filter(|f| f.archive_family()).or(supplied.filter(|f| f.archive_family())))
            };
            if candidate.is_some() || usage == Use::ExplicitOpen {
                Admission::Validate { container, hint: candidate }
            } else { Admission::Reject }
        }
        Content::Unsupported => Admission::Reject,
    }
}

/// Query an already validated complete ZIP directory. The callback returns None for a
/// missing member, otherwise it fills the requested prefix up to EOF and returns its size.
/// An empty buffer requests presence only. ZIP limits, cancellation and CRC checks belong
/// to the owning archive reader. Propagate I/O failures; never treat them as missing parts.
pub fn probe_zip<E>(
    mut prefix: impl FnMut(&str, &mut [u8]) -> Result<Option<usize>, E>,
) -> Result<Content, E> {
    for (part, fmt) in [
        ("META-INF/container.xml", Format::Epub), ("word/document.xml", Format::Docx),
        ("xl/workbook.xml", Format::Xlsx), ("ppt/presentation.xml", Format::Pptx),
    ] {
        if prefix(part, &mut [])?.is_some() { return Ok(Content::Recognized(fmt)); }
    }
    if prefix("[Content_Types].xml", &mut [])?.is_some() {
        // A normal OOXML package hit its main part above. Only allocate on this fallback.
        let mut xml = vec![0; 32 * 1024 + 1];
        if let Some(n) = prefix("[Content_Types].xml", &mut xml)? {
            if n >= xml.len() { return Ok(Content::UnresolvedZip); }
            if let Some(fmt) = declared_office(&xml[..n]) { return Ok(Content::DeclaredOffice(fmt)); }
        }
    }
    let mut mime = [0; 128];
    if let Some(n) = prefix("mimetype", &mut mime)? {
        if n < mime.len() {
            if let Some(f) = std::str::from_utf8(&mime[..n]).ok()
                .and_then(|s| Format::ALL.iter().copied().find(|f| f.mime() == s.trim()))
            {
                if f == Format::Epub || (f.group() == "opendocument" && !f.flat_xml()) {
                    return Ok(Content::Recognized(f));
                }
            }
        }
    }

    let document_index = prefix("Index/Document.iwa", &mut [])?.is_some();
    for preview in [SavedPreview::Pdf, SavedPreview::Jpeg, SavedPreview::WebJpeg,
                    SavedPreview::Thumbnail, SavedPreview::MicroJpeg] {
        let magic: &[u8] = if preview == SavedPreview::Pdf { b"%PDF-" } else { b"\xff\xd8\xff" };
        let mut buf = [0; 5];
        if let Some(n) = prefix(preview.member(), &mut buf[..magic.len()])? {
            return Ok(if n == magic.len() && buf.starts_with(magic) {
                Content::Iwork { document_index, preview: Preview::Member(preview) }
            } else if document_index {
                Content::Iwork { document_index, preview: Preview::Invalid(preview) }
            } else { Content::Unsupported });
        }
    }
    Ok(if document_index { Content::Iwork { document_index, preview: Preview::Missing } }
        else { Content::Unsupported })
}

// Only direct Override children of the Types root can nominate the outer document.
// Ignore embedded Defaults, comments, quoted text and lookalike subpaths.
fn declared_office(xml: &[u8]) -> Option<Format> {
    use quick_xml::{events::Event, Reader};
    let mut reader = Reader::from_reader(xml);
    let mut depth = 0usize;
    loop {
        let (tag, opens) = match reader.read_event().ok()? {
            Event::Start(tag) => (tag, true),
            Event::Empty(tag) => (tag, false),
            Event::End(_) => {
                depth = depth.checked_sub(1)?;
                if depth == 0 { return None; }
                continue;
            }
            Event::Eof | Event::DocType(_) => return None,
            _ => continue,
        };
        if depth == 0 && tag.local_name().as_ref() != "Types" { return None; }
        if depth == 1 && tag.local_name().as_ref() == "Override" {
            for attr in tag.attributes() {
                let attr = attr.ok()?;
                if attr.key.as_ref() == "PartName" {
                    match attr.value.as_ref() {
                        "/word/document.xml" => return Some(Format::Docx),
                        "/xl/workbook.xml" => return Some(Format::Xlsx),
                        "/ppt/presentation.xml" => return Some(Format::Pptx),
                        _ => {}
                    }
                }
            }
        }
        if opens { depth += 1; } else if depth == 0 { return None; }
    }
}

pub const PREFIX_BYTES: usize = 8192;

/// Identify a bounded prefix. Set `more` if the source continues beyond it. A ZIP
/// signature asks for directory/decoder inspection; it cannot positively identify a file.
pub fn probe_prefix(bytes: &[u8], more: bool) -> Content {
    let partial = more || bytes.len() > PREFIX_BYTES;
    let b = &bytes[..bytes.len().min(PREFIX_BYTES)];
    if b.starts_with(b"%PDF-") { return Content::Recognized(Format::Pdf); }
    if b.starts_with(b"{\\rtf") { return Content::Recognized(Format::Rtf); }
    if b.starts_with(b"PK\x03\x04") {
        // A complete input must at least fit a local file header and an end record.
        return if partial || b.len() >= 30 + 22 { Content::ZipSignature } else { Content::Unsupported };
    }
    if b.starts_with(b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1") { return Content::Compound; }
    if b.starts_with(b"8BPS") || b.starts_with(b"GIF87a") || b.starts_with(b"GIF89a")
        || b.starts_with(b"\xff\xd8\xff") || b.starts_with(b"\x89PNG\r\n\x1a\n")
        || b.starts_with(b"II*\0") || b.starts_with(b"MM\0*")
        || (b.starts_with(b"RIFF") && b.get(8..12) == Some(b"WEBP"))
        || b.get(4..8) == Some(b"ftyp") || bmp_header(b)
    { return Content::Unsupported; }

    let Some(text) = decode_text_prefix(b, partial) else { return Content::Unsupported; };
    let mut units = 0;
    let mut control_count = 0;
    for c in text.chars() {
        if c == '\0' { return Content::Unsupported; }
        units += c.len_utf16();
        if c < ' ' && !matches!(c, '\r' | '\n' | '\t' | '\x0c') { control_count += 1; }
    }
    if control_count > units / 50 { return Content::Unsupported; }

    let head = text.trim_start();
    let root = xml_root(head);
    // Only the newly observed root is a routing hint. If the bounded PI
    // probe declines, retain the original ODF/generic/metadata path.
    let root = xml_root_after_pi(root).unwrap_or(root);
    if html(root) || starts_ci(head, "BEGIN:VCARD") || starts_ci(head, "BEGIN:VCALENDAR")
        || head.starts_with("-----BEGIN CERTIFICATE-----") || root_name(root) == Some("svg")
    { return Content::Unsupported; }
    if root_name(root) == Some("FictionBook") { return Content::Recognized(Format::Fb2); }
    if head.starts_with("<?xml") || (head.starts_with('<') &&
        head.contains("urn:oasis:names:tc:opendocument:xmlns:office:1.0")) { return Content::Xml; }
    if dot_declaration(head) { return Content::Recognized(Format::Gv); }
    Content::PlainText
}

fn bmp_header(b: &[u8]) -> bool {
    if !b.starts_with(b"BM") || b.len() < 26 || b[6..10] != [0; 4] { return false; }
    let field = |i: usize| u32::from_le_bytes([b[i], b[i+1], b[i+2], b[i+3]]) as u64;
    let dib = field(14);
    (12..=b.len() as u64 - 14).contains(&dib) && field(10) >= 14 + dib && field(2) > field(10)
}

fn decode_text_prefix(b: &[u8], partial: bool) -> Option<Cow<'_, str>> {
    let le = b.starts_with(&[0xff,0xfe]);
    if b.starts_with(&[0xff,0xfe,0,0]) || b.starts_with(&[0,0,0xfe,0xff]) {
        let words = b[4..].chunks_exact(4);
        if !partial && !words.remainder().is_empty() { return None; }
        let s = words.map(|w| {
            let a = [w[0],w[1],w[2],w[3]];
            char::from_u32(if le { u32::from_le_bytes(a) } else { u32::from_be_bytes(a) })
        }).collect::<Option<String>>()?;
        return Some(Cow::Owned(s));
    }
    if le || b.starts_with(&[0xfe,0xff]) {
        let words = b[2..].chunks_exact(2);
        if !partial && !words.remainder().is_empty() { return None; }
        let mut units = words.map(|w| if le { u16::from_le_bytes([w[0],w[1]]) }
                                      else { u16::from_be_bytes([w[0],w[1]]) });
        if partial && units.clone().next_back().is_some_and(|u| (0xd800..=0xdbff).contains(&u)) {
            units.next_back();
        }
        return char::decode_utf16(units).collect::<Result<String, _>>().ok().map(Cow::Owned);
    }
    let b = b.strip_prefix(b"\xef\xbb\xbf").unwrap_or(b);
    let text = match std::str::from_utf8(b) {
        Ok(text) => text,
        Err(e) if partial && e.error_len().is_none() => std::str::from_utf8(&b[..e.valid_up_to()]).ok()?,
        Err(_) => return None,
    };
    Some(Cow::Borrowed(text))
}

fn starts_ci(s: &str, prefix: &str) -> bool {
    s.get(..prefix.len()).is_some_and(|v| v.eq_ignore_ascii_case(prefix))
}

fn xml_root(mut s: &str) -> &str {
    loop {
        if s.starts_with("<!--") {
            let Some((_, rest)) = s.split_once("-->") else { return ""; };
            s = rest.trim_start();
        } else if starts_ci(s, "<?xml") {
            let Some((_, rest)) = s.split_once("?>") else { return ""; };
            s = rest.trim_start();
        } else { return s; }
    }
}

// Extra opt-in root nomination; not XML validation or an instruction handler.
// The selected FB2 reader verifies the whole document.
fn xml_root_after_pi(s: &str) -> Option<&str> {
    use quick_xml::events::Event;
    if !s.starts_with("<?") { return None; }
    let mut xml = quick_xml::Reader::from_str(s);
    xml.config_mut().check_comments = true;
    loop {
        let start = xml.buffer_position() as usize;
        match xml.read_event().ok()? {
            Event::PI(pi) => {
                let target = pi.target();
                let mut name = target.bytes();
                if target.eq_ignore_ascii_case("xml")
                    || !name.next().is_some_and(|c| c.is_ascii_alphabetic() || c == b'_')
                    || !name.all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-' | b'.')) {
                    return None;
                }
            }
            Event::Comment(_) => {}
            Event::Text(t) if t.as_ref().bytes().all(|b| matches!(b, b' ' | b'\t' | b'\r' | b'\n')) => {}
            Event::Start(_) | Event::Empty(_) | Event::DocType(_) => return s.get(start..),
            _ => return None,
        }
    }
}

fn root_name(s: &str) -> Option<&str> {
    let tag = s.strip_prefix('<')?.split(|c: char| c.is_whitespace() || matches!(c, '/' | '>')).next()?;
    tag.rsplit(':').next()
}

fn html(s: &str) -> bool {
    if root_name(s).is_some_and(|n| n.eq_ignore_ascii_case("html")) { return true; }
    if !starts_ci(s, "<!doctype") { return false; }
    let rest = &s[9..];
    rest.starts_with(char::is_whitespace) && rest.trim_start().split(|c: char| !c.is_ascii_alphanumeric() &&
        c != '_').next().is_some_and(|word| word.eq_ignore_ascii_case("html"))
}

// DOT trivia and a single optional graph identifier. Ordinary prose, substrings in a
// comment, or an unmatched quote never override a Word .dot MIME.
fn dot_declaration(s: &str) -> bool {
    let b = s.as_bytes();
    let mut at = trivia(b, 0);
    let word = |i: usize| b[i..].iter().take_while(|&&c| id_byte(c)).count();
    let mut end = at + word(at);
    if b[at..end].eq_ignore_ascii_case(b"strict") {
        at = trivia(b, end); end = at + word(at);
    }
    if !b[at..end].eq_ignore_ascii_case(b"graph") && !b[at..end].eq_ignore_ascii_case(b"digraph") {
        return false;
    }
    at = trivia(b, end);
    if b.get(at) == Some(&b'{') { return true; }
    if b.get(at) == Some(&b'"') {
        loop {
            at += 1;
            loop {
                match b.get(at) {
                    Some(b'\\') if at + 1 < b.len() => at += 2,
                    Some(b'"') => { at += 1; break; }
                    Some(_) => at += 1,
                    None => return false,
                }
            }
            at = trivia(b, at);
            if b.get(at) != Some(&b'+') { break; }
            at = trivia(b, at + 1);
            if b.get(at) != Some(&b'"') { return false; }
        }
    } else if b.get(at).is_some_and(|c| c.is_ascii_alphabetic() || *c == b'_' || *c >= 128) {
        at = trivia(b, at + word(at));
    } else {
        if b.get(at) == Some(&b'-') { at += 1; }
        let start = at;
        while b.get(at).is_some_and(u8::is_ascii_digit) { at += 1; }
        let whole = at > start;
        if b.get(at) == Some(&b'.') {
            at += 1;
            let fraction = at;
            while b.get(at).is_some_and(u8::is_ascii_digit) { at += 1; }
            if !whole && fraction == at { return false; }
        } else if !whole { return false; }
        at = trivia(b, at);
    }
    b.get(at) == Some(&b'{')
}

fn id_byte(c: u8) -> bool { c.is_ascii_alphanumeric() || c == b'_' || c >= 128 }

fn trivia(b: &[u8], mut at: usize) -> usize {
    let mut line_start = at == 0;
    while let Some(&c) = b.get(at) {
        if c == b'\n' || c == b'\r' { line_start = true; at += 1; }
        else if c.is_ascii_whitespace() { at += 1; }
        else if b[at..].starts_with(b"/*") {
            let Some(n) = b[at+2..].windows(2).position(|s| s == b"*/") else { return b.len(); };
            at += n + 4; line_start = false;
        } else if b[at..].starts_with(b"//") || (c == b'#' && line_start) {
            at += b[at..].iter().take_while(|&&c| c != b'\n' && c != b'\r').count();
        } else { break; }
    }
    at
}

#[cfg(test)]
mod tests {
    use super::*;

    fn open(name: &str, mime: Option<&str>, bytes: &[u8]) -> Admission {
        admit(name, mime, probe_prefix(bytes, false), Use::ExplicitOpen)
    }

    fn directory(entries: &[(&str, &[u8])]) -> Content {
        probe_zip(|name, dst| {
            Ok::<_, ()>(entries.iter().find(|(path, _)| *path == name).map(|(_, data)| {
                let n = data.len().min(dst.len());
                dst[..n].copy_from_slice(&data[..n]);
                n
            }))
        }).unwrap()
    }

    #[test]
    fn registry_matches_catalog_with_named_aliases_and_distinct_mime_defaults() {
        let catalog = "pdf docx docm dotx dotm doc xlsx xlsm xltx xltm xls pptx pptm ppsx ppsm potx potm ppt pps pot odt ott odm oth ods ots odp otp odg otg fodt fods fodp fodg rtf epub fb2 md markdown tex mmd mermaid dot gv pages numbers key";
        assert_eq!(Format::ALL.len(), 47);
        let groups: std::collections::BTreeSet<_> = Format::ALL.iter().map(|f| f.group()).collect();
        assert_eq!(groups.len(), 13);
        for ext in catalog.split_whitespace() {
            let f = Format::for_extension(ext).unwrap();
            assert_eq!(f.extension(), ext);
            assert_eq!(Format::for_mime(f.mime()).unwrap().reader(), f.reader());
        }
        assert_eq!(Format::for_mime(PPT), Some(Format::Ppt));
        assert_eq!(Format::for_mime(DOT), Some(Format::Gv));
        assert_eq!(metadata_hint("deck.PPS", Some(PPT)), Some(Format::Pps));
        assert_eq!(metadata_hint("deck.POT", None), Some(Format::Pot));
        assert_eq!(metadata_hint("README.MARKDOWN", None), Some(Format::Markdown));
        assert_eq!(metadata_hint("flow.MERMAID", None), Some(Format::Mermaid));
        assert_eq!(metadata_hint("blob", Some(" Application/Vnd.Ms-Excel.Sheet.MacroEnabled.12 ; q=1")),
                   Some(Format::Xlsm));
        assert_eq!(metadata_hint("blob", Some(" TeXt/X-RtF; charset=windows-1252")), Some(Format::Rtf));
        for ext in ["mobi", "azw3", "xps", "oxps", "csv", "txt", "log", "svg", "zip", "cfb", "png", "json"] {
            assert_eq!(Format::for_extension(ext), None, "{ext}");
        }
    }

    #[test]
    fn graph_declaration_and_word_compound_disambiguate_same_dot_name() {
        const GRAPH: &[u8] = b"digraph ReadingFlow { open -> read; read -> resume; }";
        let ole = b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1";
        assert_eq!(metadata_hint("template.dot", Some(WORD)), Some(Format::Doc));
        assert_eq!(open("template.dot", Some(WORD), GRAPH), Admission::Read(Format::Gv));
        assert_eq!(open("template.dot", Some(DOT), ole), Admission::Validate {
            container: Container::Compound, hint: Some(Format::Doc),
        });
        assert_eq!(open("template.dot", Some(WORD), b"ordinary prose"), Admission::Reject);
        assert_eq!(open("template.dot", None, b"ordinary prose"), Admission::Read(Format::Dot));
        for s in ["strict/**/DiGraph /*optional id*/ \"release\"+\" 2\" { a -> b }",
                  "//comment\n# 1\ngraph -0.5 /*x*/ { a -- b }"] {
            assert_eq!(open("graph.dot", Some(WORD), s.as_bytes()), Admission::Read(Format::Gv));
        }
        for s in ["digraphical {x}", "digraph \"unfinished {", "strict {", "digraph G /* {"] {
            assert_eq!(open("graph.dot", Some(WORD), s.as_bytes()), Admission::Reject);
        }
    }

    #[test]
    fn catalog_metadata_scope_and_strong_content_have_distinct_precedence() {
        assert_eq!(open("wrong.obj", Some("text/html"), b"%PDF-1.7"), Admission::Read(Format::Pdf));
        assert_eq!(open("calendar.ICS\u{a0}", Some("application/pdf"), b"%PDF-1.7"), Admission::Reject);
        for separator in ['\u{1c}', '\u{1d}', '\u{1e}', '\u{1f}'] {
            assert_eq!(open(&format!("event.ics{separator}"), None, b"%PDF-1.7"), Admission::Reject);
        }
        assert_eq!(open("false.pdf", Some("application/pdf"), b"prose"), Admission::Reject);
        assert_eq!(open("paper", Some("text/x-TeX"), b"abc"), Admission::Read(Format::Tex));
        assert_eq!(open("paper.tex", None, b"<?xml version='1.0'?><root/>"), Admission::Reject);
        assert_eq!(open("paper.fodg", None, b"<?xml version='1.0'?><root/>"), Admission::Read(Format::Fodg));
        assert_eq!(open("paper.odg", None, b"<?xml version='1.0'?><root/>"), Admission::Reject);
        for content in [&b"<!--x-->\n<!DOCTYPE HTML><html/>"[..], b"BEGIN:VCALENDAR", b"<svg/>",
                        b"-----BEGIN CERTIFICATE-----", b"bad\0text", b"GIF89a"] {
            assert_eq!(open("renamed.md", None, content), Admission::Reject);
        }
        for mime in ["text/plain", "application/octet-stream", "chemical/x-macromodel-input",
                     "application/vnd.chipnuts.karaoke-mmd"] {
            assert_eq!(open("opaque", Some(mime), b"flowchart TD"), Admission::Reject);
        }
        assert!(supported_record("x.md", Some("text/plain")));
        assert!(!supported_history("x.md", Some("text/plain")));
        assert!(!supported_record("x.pdf", Some("text/xml")));
        assert!(supported_history("x.pdf", Some("text/xml")));
        assert!(!supported_history("x.pdf", Some("image/png")));
    }

    #[test]
    fn bounded_decoding_keeps_only_complete_scalars_at_a_known_cut() {
        let partial = b"A\xf0\x9f";
        assert_eq!(probe_prefix(partial, true), Content::PlainText);
        assert_eq!(probe_prefix(partial, false), Content::Unsupported);
        assert_eq!(probe_prefix(b"A\xff", true), Content::Unsupported);
        assert_eq!(probe_prefix(b"\xff\xfeA\x00\x00\xd8", true), Content::PlainText);
        assert_eq!(probe_prefix(b"\xff\xfeA\x00\x00\xd8", false), Content::Unsupported);
        assert_eq!(probe_prefix(b"\0\0\xfe\xff\0\0\0A", false), Content::PlainText);
        assert_eq!(open("book", None, b"<?xml version='1.0'?><FictionBook/>"), Admission::Read(Format::Fb2));
        assert_eq!(open("x.md", None, b"BMW sales"), Admission::Read(Format::Md));
    }

    #[test]
    fn fb2_prefix_resolves_bounded_pi_trivia_without_promoting_other_xml() {
        const BOOK: &str = "<FictionBook xmlns='http://www.gribuser.ru/xml/fictionbook/2.0'><body><p>Tide</p></body></FictionBook>";
        for prolog in ["<?reader mode='book'?>", "<?probe?><!--ok-->\n",
                       "<?xml version='1.0'?><?reader?>"] {
            assert_eq!(open("", None, format!("{prolog}{BOOK}").as_bytes()), Admission::Read(Format::Fb2));
        }
        for prolog in ["<?1bad?>", "<??>", "<?probe=book?>", "<?probe?><?xml version='1.0'?>",
                       "<?probe?><!--bad -- comment-->", "<?probe?><!--outer<!--nested-->",
                       "<?probe?><!--unterminated", "<?probe?><!DOCTYPE FictionBook>"] {
            assert_eq!(open("", None, format!("{prolog}{BOOK}").as_bytes()), Admission::Reject, "{prolog}");
        }
        for other in ["<?probe?><html/>", "<?probe?><!DOCTYPE HTML><HTML/>", "<?probe?><svg/>"] {
            assert_eq!(probe_prefix(other.as_bytes(), false), Content::Unsupported, "{other}");
        }
        assert_eq!(open("", None, b"<?probe?><root/>"), Admission::Reject);

        let prolog = "<?probe?><!--";
        let cut = "--><FictionBook";
        let ambiguous = format!("{prolog}{}{cut}NotActually/>", "x".repeat(PREFIX_BYTES - prolog.len() - cut.len()));
        assert_eq!(open("", None, ambiguous.as_bytes()), Admission::Reject);
        let late = format!("<!--{}-->{BOOK}", "x".repeat(PREFIX_BYTES));
        assert_eq!(open("", None, late.as_bytes()), Admission::Reject);
    }

    #[test]
    fn archive_and_compound_must_validate_before_opaque_open_counts_as_a_document() {
        let sig = b"PK\x03\x04";
        assert_eq!(open("shared", None, sig), Admission::Reject);
        assert_eq!(admit("looks.docx", None, probe_prefix(sig, true), Use::Catalog), Admission::InspectZip);
        assert_eq!(admit("shared", None, Content::UnresolvedZip, Use::ExplicitOpen),
                   Admission::Validate { container: Container::Zip, hint: None });
        assert_eq!(admit("shared", None, Content::UnresolvedZip, Use::Catalog), Admission::Reject);
        let docx = Format::Docx.mime();
        assert_eq!(admit("report.pdf", Some(docx), Content::UnresolvedZip, Use::Catalog),
                   Admission::Validate { container: Container::Zip, hint: Some(Format::Docx) });
        assert_eq!(admit("report.docx", Some("text/calendar"), Content::UnresolvedZip, Use::ExplicitOpen),
                   Admission::Reject);
        assert_eq!(admit("shared", None, Content::Compound, Use::Catalog), Admission::Reject);
        assert_eq!(Container::Compound.decoded("PPT"), Some(Format::Ppt));
        assert_eq!(Container::Compound.decoded("DOCX"), None);
        assert_eq!(Container::Zip.decoded("PAGES"), None);
        let word = directory(&[("xl/embeddings/x", b""), ("word/document.xml", b"<doc/>")]);
        assert_eq!(admit("deck.potm", None, word, Use::Catalog), Admission::Read(Format::Docx));
        let declared = directory(&[("[Content_Types].xml", br#"<Types><Override PartName="/word/document.xml"/></Types>"#)]);
        assert_eq!(admit("unknown.bin", None, declared, Use::Catalog),
                   Admission::Validate { container: Container::Zip, hint: Some(Format::Docx) });
        let embedded = directory(&[("[Content_Types].xml", br#"<Types><!-- <Override PartName='/word/document.xml'/> --><Default Extension='docx'/><Override PartName='/notes/xl/workbook.xml'/></Types>"#)]);
        assert_eq!(embedded, Content::Unsupported);
        let unrelated = directory(&[("outer/word/document.xml", b""), ("classes.dex", b"")]);
        assert_eq!(admit("looks.docx", None, unrelated, Use::ExplicitOpen), Admission::Reject);
        let ods = directory(&[("mimetype", b"application/vnd.oasis.opendocument.spreadsheet")]);
        assert_eq!(ods, Content::Recognized(Format::Ods));
        assert_eq!(probe_zip(|_, _| Err::<Option<usize>, _>("cancelled")), Err("cancelled"));
    }

    #[test]
    fn iwork_uses_actual_preview_priority_and_never_claims_authored_text() {
        let saved = directory(&[("preview.jpg", b"\xff\xd8\xff"), ("QuickLook/Preview.pdf", b"%PDF-1.7")]);
        assert_eq!(admit("guide.key", None, saved, Use::ExplicitOpen),
                   Admission::Iwork { format: Format::Key, preview: Preview::Member(SavedPreview::Pdf) });
        assert_eq!(admit("random.zip", None, saved, Use::Catalog), Admission::Reject);
        let jpeg = directory(&[("Index/Document.iwa", b"opaque"), ("preview.jpg", b"\xff\xd8\xff")]);
        assert_eq!(admit("guide.numbers", None, jpeg, Use::ExplicitOpen),
                   Admission::Iwork { format: Format::Numbers, preview: Preview::Member(SavedPreview::Jpeg) });
        let body_only = directory(&[("Index/Document.iwa", b"opaque")]);
        assert_eq!(admit("authored.pages", None, body_only, Use::ExplicitOpen),
                   Admission::Iwork { format: Format::Pages, preview: Preview::Missing });
        let bad = directory(&[("Index/Document.iwa", b"opaque"), ("QuickLook/Preview.pdf", b"bad"),
                              ("preview.jpg", b"\xff\xd8\xff")]);
        assert_eq!(admit("doc.pages", None, bad, Use::ExplicitOpen),
                   Admission::Iwork { format: Format::Pages, preview: Preview::Invalid(SavedPreview::Pdf) });
        assert_eq!(directory(&[("QuickLook/Preview.pdf", b"not a PDF")]), Content::Unsupported);
    }
}
