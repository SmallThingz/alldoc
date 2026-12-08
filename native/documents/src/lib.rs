//! Bounded read-only semantic previews; no file, network, font or macro execution.
#[cfg(feature = "catalog-jni")]
pub mod fuzzy;
#[cfg(feature = "descriptor-flags")]
pub mod descriptor_flags;
mod binary_ppt;
mod binary_word;
mod epub;
mod epub_direction;
mod fb2;
pub use fb2::picker_text as preview_fb2_for_picker;
mod legacy;
mod odf;
mod odf_visibility;
mod odp_frames;
mod odt_styles;
mod office;
mod package;
mod rtf;
mod reflow_jpeg;
mod xml;
pub use epub_direction::{DirectionRun, ParagraphDirection};

#[cfg(feature = "legacy-jni")]
use std::{
    ffi::c_void,
    panic::{catch_unwind, AssertUnwindSafe},
};

pub const INPUT: usize = 16 * 1024 * 1024;
pub const TEXT: usize = 512 * 1024;
pub type Result<T> = std::result::Result<T, Error>;
#[derive(Debug)]
pub struct Error {
    pub code: &'static str,
    pub message: &'static str,
}
impl std::fmt::Display for Error {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.message)
    }
}
impl std::error::Error for Error {}

pub fn bad(message: &'static str) -> Error {
    Error {
        code: "MALFORMED",
        message,
    }
}
pub fn limit(message: &'static str) -> Error {
    Error {
        code: "LIMIT",
        message,
    }
}
pub fn unsupported(message: &'static str) -> Error {
    Error {
        code: "UNSUPPORTED",
        message,
    }
}
pub fn encrypted() -> Error {
    Error {
        code: "ENCRYPTED",
        message: "Encrypted Office preview is unsupported",
    }
}
pub fn cancelled() -> Error {
    Error {
        code: "CANCELLED",
        message: "Document preview cancelled",
    }
}

const MAX_PACKAGE_EXPANSION: usize = 32 * 1024 * 1024;

pub struct Context<'a> {
    cancel: &'a mut dyn FnMut() -> bool,
    events: usize,
    inflated: usize,
    #[cfg(test)]
    deflate_starts: usize,
}
impl<'a> Context<'a> {
    pub fn new(cancel: &'a mut dyn FnMut() -> bool) -> Self {
        Self {
            cancel,
            events: 0,
            inflated: 0,
            #[cfg(test)]
            deflate_starts: 0,
        }
    }
    pub fn check(&mut self) -> Result<()> {
        if (self.cancel)() {
            return Err(cancelled());
        }
        Ok(())
    }
    pub fn tick(&mut self) -> Result<()> {
        self.events += 1;
        if self.events > 200_000 {
            return Err(limit("Document parse work limit exceeded"));
        }
        if self.events % 64 == 0 {
            self.check()?;
        }
        Ok(())
    }
    pub fn inflate(&mut self, size: usize) -> Result<()> {
        self.inflated += size;
        if self.inflated > MAX_PACKAGE_EXPANSION {
            return Err(limit("Document expanded data limit exceeded"));
        }
        self.check()
    }

    // Preserve the logical charge for each occurrence. At the cap, let the
    // caller use the normal read so chunk charges and error/cancel order agree.
    fn charge_verified_package_bytes(&mut self, size: usize) -> Result<bool> {
        if self.inflated.checked_add(size).is_none_or(|total| total > MAX_PACKAGE_EXPANSION) {
            return Ok(false);
        }
        self.check()?;
        self.inflate(size)?;
        self.check()?;
        Ok(true)
    }
}

#[derive(Debug)]
pub struct Document {
    pub format: String,
    pub truncated: bool,
    pub warnings: Vec<String>,
    pub sections: Vec<Section>,
    bytes: usize,
    blocks: usize,
    epub_direction_runs: usize,
    odp_placement: Option<Vec<u8>>,
    reflow_pictures: Vec<ReflowPicturePlacement>,
    reflow_images: Vec<ReflowPictureResource>,
}
const STRUCTURE_WARNING: &str = "Text and structure preview; page layout, drawings and embedded objects are omitted.";
const REFLOW_WARNING: &str = "Reflow preview supports bounded standalone PNG pictures. Original layout, other drawings and embedded objects may be omitted.";
#[cfg(any(feature = "legacy-jni", test))]
const REFLOW_WIRE_OMISSION: &str = "Embedded PNG pictures were omitted because the preview reached its 2 MiB transport limit.";
const MIXED_REFLOW_WARNING: &str = "Reflow preview supports bounded standalone PNG and 8-bit grayscale or three-component JPEG pictures. Original layout, other drawings and embedded objects may be omitted.";
const JPEG_BUDGET_WARNING: &str = "Some JPEG pictures were omitted to keep standalone PNG pictures within preview limits.";
const JPEG_PROFILE_WARNING: &str = "Some JPEG pictures were omitted because their encoding or metadata is unsupported.";
#[cfg(any(feature = "legacy-jni", test))]
const MIXED_WIRE_OMISSION: &str = "Embedded pictures were omitted because the preview reached its 2 MiB transport limit.";
pub(crate) const MAX_REFLOW_PICTURES: usize = 8;
pub(crate) const MAX_REFLOW_IMAGE_BYTES: usize = 128 * 1024;
pub(crate) const MAX_REFLOW_ALT_BYTES: usize = 512;
const REFLOW_ENCODED_BUDGET: usize = 512 * 1024;
const REFLOW_PIXEL_BUDGET: usize = 1024 * 1024;

/// One authored occurrence, before the named decoded block (or at section end).
#[derive(Debug)]
pub struct ReflowPicturePlacement {
    pub section: usize,
    pub before_block: usize,
    pub display_width: u32,
    /// Index into the resource table. Multiple placements can share this ID.
    pub resource: usize,
    pub alt: Option<Box<str>>,
}

/// An admitted immutable source image, before any platform decoding.
#[derive(Debug)]
pub struct ReflowPictureResource {
    pub kind: ReflowImageKind,
    pub width: u32,
    pub height: u32,
    pub encoded: Vec<u8>,
}

#[derive(Debug)]
pub struct ReflowPictures {
    pub placements: Vec<ReflowPicturePlacement>,
    pub resources: Vec<ReflowPictureResource>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum ReflowImageKind { Png = 1, Jpeg = 2 }

/// A retained picture placement and its shared, encoded image resource.
#[derive(Debug, Clone, Copy)]
pub struct ReflowPictureRef<'a> {
    pub section: usize,
    /// Can equal the number of blocks, placing the picture after all section text.
    pub before_block: usize,
    /// The requested display width in CSS pixels; zero means intrinsic width.
    pub display_width: u32,
    /// Resource index within this document; repeated placements can share it.
    pub resource: usize,
    pub kind: ReflowImageKind,
    pub width: u32,
    pub height: u32,
    pub encoded: &'a [u8],
    /// Authored alternative text on this picker placement, not on the shared
    /// image. None means absent or over budget; Some("") is explicitly empty.
    pub alt: Option<&'a str>,
}

fn png_dimensions(png: &[u8]) -> Option<(u32, u32)> {
    if png.len() < 45 || !png.starts_with(b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR")
        || !png.ends_with(b"\0\0\0\0IEND\xaeB\x60\x82") { return None; }
    Some((u32::from_be_bytes(png[16..20].try_into().ok()?),
        u32::from_be_bytes(png[20..24].try_into().ok()?)))
}

#[derive(Debug)]
pub struct Section {
    pub title: String,
    pub kind: &'static str,
    pub blocks: Vec<Block>,
    source_ordinal: u16,
}
impl Section {
    /// One-based position in the original sheet/slide list, when retained
    /// by the picker preview. This is not an authored label or a dense index.
    pub fn source_ordinal(&self) -> Option<usize> {
        (self.source_ordinal != 0).then_some(usize::from(self.source_ordinal))
    }
}
#[derive(Debug)]
pub struct Block {
    pub kind: &'static str,
    pub text: String,
    pub row: i32,
    pub column: i32,
    pub level: i32,
    odt: odt_styles::Paragraph,
    pub styles: Vec<InlineStyle>,
    pub direction: Option<ParagraphDirection>,
}
#[derive(Debug, PartialEq)]
pub struct InlineStyle {
    /// Inclusive start in UTF-16 code units (not a Rust string byte index).
    pub start: usize,
    /// Exclusive end in UTF-16 code units.
    pub end: usize,
    pub flags: u8,
}
impl Block {
    pub fn breaks_before_page(&self) -> bool {
        self.odt.break_before
    }

    /// Whole-paragraph ODT text color, as packed 0xRRGGBB.
    pub fn text_rgb(&self) -> Option<u32> {
        self.odt.color.map(|rgb| rgb as u32)
    }
}
fn prefix(s: &str, max: usize) -> &str {
    let mut n = s.len().min(max);
    while !s.is_char_boundary(n) {
        n -= 1;
    }
    &s[..n]
}
impl Document {
    /// Move only the admitted picture sidecar out of a semantic preview.
    /// Preserves placement order and resource IDs. The reader must use the
    /// returned placements for its ordering fences; the remaining document
    /// has no picture table. Text, warnings and other semantic data stay put.
    pub fn take_reflow_pictures(&mut self) -> ReflowPictures {
        ReflowPictures {
            placements: std::mem::take(&mut self.reflow_pictures),
            resources: std::mem::take(&mut self.reflow_images),
        }
    }

    /// Pictures in document order, without copying their encoded bytes.
    pub fn reflow_pictures(&self) -> impl ExactSizeIterator<Item = ReflowPictureRef<'_>> + '_ {
        self.reflow_pictures.iter().map(|picture| {
            let image = &self.reflow_images[picture.resource];
            ReflowPictureRef {
                section: picture.section,
                before_block: picture.before_block,
                display_width: picture.display_width,
                resource: picture.resource,
                kind: image.kind,
                width: image.width,
                height: image.height,
                encoded: &image.encoded,
                alt: picture.alt.as_deref(),
            }
        })
    }

    pub fn full(&self) -> bool {
        self.blocks >= 4096 || self.bytes >= TEXT
    }
    pub fn new(format: &str) -> Self {
        Self { format: format.into(), truncated: false,
        warnings: vec![STRUCTURE_WARNING.into()],
        sections: vec![], bytes: 0, blocks: 0, epub_direction_runs: 0, odp_placement: None, reflow_pictures: Vec::new(), reflow_images: Vec::new() }
    }
    pub(crate) fn can_add_reflow_image(&self) -> bool {
        self.reflow_pictures.len() < MAX_REFLOW_PICTURES || self.has_reflow_jpeg()
    }

    pub(crate) fn has_reflow_jpeg(&self) -> bool {
        self.reflow_images.iter().any(|image| image.kind == ReflowImageKind::Jpeg)
    }

    fn reflow_fits(&self, extra_bytes: usize, extra_pixels: usize, png_only: bool) -> bool {
        let placements = self.reflow_pictures.iter().filter(|p|
            !png_only || self.reflow_images[p.resource].kind == ReflowImageKind::Png).count();
        let (bytes, pixels) = self.reflow_images.iter()
            .filter(|image| !png_only || image.kind == ReflowImageKind::Png)
            .fold((extra_bytes, extra_pixels), |(bytes, pixels), image|
                (bytes + image.encoded.len(), pixels + (image.width * image.height) as usize));
        placements < MAX_REFLOW_PICTURES && bytes <= REFLOW_ENCODED_BUDGET && pixels <= REFLOW_PIXEL_BUDGET
    }

    fn make_reflow_room(&mut self, kind: ReflowImageKind, bytes: usize, pixels: usize) -> bool {
        if self.reflow_fits(bytes, pixels, false) { return true; }
        // Check the PNG-only projection before changing any accepted placement.
        if kind != ReflowImageKind::Png || !self.reflow_fits(bytes, pixels, true) { return false; }
        while !self.reflow_fits(bytes, pixels, false) {
            let last = self.reflow_pictures.iter().rposition(|p|
                self.reflow_images[p.resource].kind == ReflowImageKind::Jpeg)
                .expect("PNG-only admission fits");
            let resource = self.reflow_pictures.remove(last).resource;
            if !self.reflow_pictures.iter().any(|p| p.resource == resource) {
                self.reflow_images.remove(resource);
                for p in &mut self.reflow_pictures {
                    if p.resource > resource { p.resource -= 1; }
                }
            }
        }
        self.warn(JPEG_BUDGET_WARNING);
        true
    }

    pub(crate) fn add_reflow_image(&mut self, section: usize, before_block: usize,
        display_width: u32, kind: ReflowImageKind, encoded: Vec<u8>) -> bool {
        self.add_reflow_image_with_alt(section, before_block, display_width, kind, encoded, None)
    }

    fn can_place_reflow_picture(&self, section: usize, before_block: usize, display_width: u32) -> bool {
        display_width <= 4096 && self.can_add_reflow_image()
            && self.sections.get(section).is_some_and(|s| before_block <= s.blocks.len())
            && self.reflow_pictures.last().is_none_or(|p| (section, before_block) >= (p.section, p.before_block))
    }

    pub(crate) fn add_reflow_image_with_alt(&mut self, section: usize, before_block: usize,
        display_width: u32, kind: ReflowImageKind, encoded: Vec<u8>, alt: Option<Box<str>>) -> bool {
        if !matches!(self.format.as_str(), "EPUB" | "RTF") || encoded.len() > MAX_REFLOW_IMAGE_BYTES
            || !self.can_place_reflow_picture(section, before_block, display_width) { return false; }
        let existing = self.reflow_images.iter().find(|image| image.kind == kind && image.encoded == encoded);
        let (width, height, new_bytes, new_pixels) = if let Some(image) = existing {
            (image.width, image.height, 0, 0)
        } else {
            let dimensions = match kind {
                ReflowImageKind::Png => png_dimensions(&encoded),
                ReflowImageKind::Jpeg => reflow_jpeg::dimensions(&encoded),
            };
            let Some((width, height)) = dimensions else {
                if kind == ReflowImageKind::Jpeg { self.warn(JPEG_PROFILE_WARNING); }
                return false;
            };
            if !(1..=1024).contains(&width) || !(1..=1024).contains(&height) { return false; }
            (width, height, encoded.len(), (width * height) as usize)
        };
        if !self.make_reflow_room(kind, new_bytes, new_pixels) { return false; }
        let resource = if new_bytes == 0 {
            // Removing the final placement of an earlier JPEG can renumber a retained PNG.
            self.reflow_images.iter().position(|image| image.kind == kind && image.encoded == encoded)
                .expect("existing resource retained")
        } else {
            let index = self.reflow_images.len();
            self.reflow_images.push(ReflowPictureResource { kind, width, height, encoded });
            index
        };
        if self.reflow_pictures.is_empty() || kind == ReflowImageKind::Jpeg {
            if let Some(warning) = self.warnings.iter_mut().find(|w| matches!(w.as_str(), STRUCTURE_WARNING | REFLOW_WARNING)) {
                *warning = (if kind == ReflowImageKind::Jpeg { MIXED_REFLOW_WARNING } else { REFLOW_WARNING }).into();
            }
        }
        self.push_reflow_placement(section, before_block, display_width, resource, alt);
        true
    }

    fn push_reflow_placement(&mut self, section: usize, before_block: usize,
        display_width: u32, resource: usize, alt: Option<Box<str>>) {
        let alt = alt.filter(|value| value.len() <= MAX_REFLOW_ALT_BYTES);
        self.reflow_pictures.push(ReflowPicturePlacement { section, before_block, display_width, resource, alt });
    }

    pub fn warn(&mut self, text: &str) {
        if self.warnings.len() < 32 && !self.warnings.iter().any(|w| w == text) {
            self.warnings.push(text.into());
        }
    }
    pub fn section(&mut self, title: &str, kind: &'static str) -> Option<usize> {
        if self.sections.len() == 64 {
            self.truncated = true;
            return None;
        }
        if title.len() > 1024 {
            self.truncated = true;
        }
        self.sections.push(Section {
            title: prefix(title, 1024).into(),
            kind,
            blocks: vec![],
            source_ordinal: 0,
        });
        Some(self.sections.len() - 1)
    }
    pub fn push(
        &mut self,
        section: Option<usize>,
        kind: &'static str,
        text: &str,
        row: i32,
        column: i32,
        level: i32,
    ) {
        let Some(section) = section else {
            self.truncated = true;
            return;
        };
        if self.blocks == 4096 || self.bytes == TEXT {
            self.truncated = true;
            return;
        }
        let part = prefix(text, TEXT - self.bytes);
        if part.len() != text.len() {
            self.truncated = true;
        }
        self.bytes += part.len();
        self.blocks += 1;
        self.sections[section].blocks.push(Block {
            kind,
            text: part.into(),
            row,
            column,
            level,
            odt: Default::default(),
            styles: vec![],
            direction: None,
        });
    }
    pub fn paragraph(&mut self, section: Option<usize>, text: &str) {
        self.push(section, "paragraph", text, -1, -1, 0);
    }
}
// Each contiguous string keeps a prefix after its first omitted scalar.
#[derive(Default)]
pub(crate) struct TextBuffer {
    text: String,
    exhausted: bool,
}
impl TextBuffer {
    pub(crate) fn as_str(&self) -> &str {
        &self.text
    }
    pub(crate) fn clear(&mut self) {
        self.text.clear();
        self.exhausted = false;
    }
    pub(crate) fn checkpoint(&self) -> (usize, bool) { (self.text.len(), self.exhausted) }
    pub(crate) fn restore(&mut self, checkpoint: (usize, bool)) {
        self.text.truncate(checkpoint.0);
        self.exhausted = checkpoint.1;
    }
    fn append_limit(&mut self, text: &str, limit: usize, truncated: &mut bool) {
        if self.exhausted {
            *truncated |= !text.is_empty();
            return;
        }
        let part = prefix(text, limit.saturating_sub(self.text.len()));
        self.exhausted = part.len() != text.len();
        *truncated |= self.exhausted;
        self.text.push_str(part);
    }
    pub(crate) fn append_buffer(&mut self, source: &Self, truncated: &mut bool) {
        append(self, source.as_str(), truncated);
        self.exhausted |= source.exhausted;
        *truncated |= self.exhausted;
    }
}
impl std::ops::Deref for TextBuffer {
    type Target = str;
    fn deref(&self) -> &str {
        self.as_str()
    }
}
pub(crate) fn append(to: &mut TextBuffer, s: &str, truncated: &mut bool) {
    to.append_limit(s, TEXT, truncated);
}
pub fn utf16(bytes: &[u8]) -> Result<String> {
    if bytes.len() % 2 != 0 {
        return Err(bad("Truncated UTF-16 text"));
    }
    String::from_utf16(
        &bytes
            .chunks_exact(2)
            .map(|b| u16::from_le_bytes([b[0], b[1]]))
            .collect::<Vec<_>>(),
    )
    .map_err(|_| bad("Malformed UTF-16 text"))
}
/// Parse bounded Office, EPUB, or RTF content into a semantic preview.
/// Format detection uses content, not the caller's filename hint.
pub fn preview(input: &[u8], _name: &str, cancel: &mut dyn FnMut() -> bool) -> Result<Document> {
    preview_impl(input, cancel, VisibilityScope::Standard)
}

/// Semantic preview omitting hidden XLSX worksheets and PPTX slides. This does
/// not establish visibility for ODF or other formats. Existing preview/export
/// callers should keep using [`preview`].
pub fn preview_omitting_hidden_ooxml(
    input: &[u8],
    cancel: &mut dyn FnMut() -> bool,
) -> Result<Document> {
    preview_impl(input, cancel, VisibilityScope::Ooxml)
}

/// Picker-only semantic text preview. Omits saved hidden OOXML and ODF
/// sheets/slides; this does not change standard parsing or export behavior.
pub fn preview_for_picker(input: &[u8], cancel: &mut dyn FnMut() -> bool) -> Result<Document> {
    preview_impl(input, cancel, VisibilityScope::Picker)
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum VisibilityScope { Standard, Ooxml, Picker }

fn preview_impl(
    input: &[u8],
    cancel: &mut dyn FnMut() -> bool,
    visibility: VisibilityScope,
) -> Result<Document> {
    if input.len() > INPUT {
        return Err(limit("Document input exceeds 16 MiB"));
    }
    let mut cx = Context::new(cancel);
    cx.check()?;
    let omit_hidden_ooxml = visibility != VisibilityScope::Standard;
    let result = if input.starts_with(b"PK\x03\x04") || input.starts_with(b"PK\x05\x06") {
        let mut package = package::Package::open(input, &mut cx)?;
        if package.has("META-INF/container.xml") {
            epub::parse(&mut package, &mut cx, visibility == VisibilityScope::Picker)
        } else if package.has("word/document.xml") {
            office::word(&mut package, visibility == VisibilityScope::Picker, &mut cx)
        } else if package.has("xl/workbook.xml") {
            office::workbook(&mut package, visibility, &mut cx)
        } else if package.has("ppt/presentation.xml") {
            office::presentation(&mut package, omit_hidden_ooxml, &mut cx)
        } else if package.has("content.xml") {
            let bytes = package.read("content.xml", &mut cx)?;
            if visibility == VisibilityScope::Picker {
                odf::parse_for_picker(&bytes, &mut cx, Some(&mut package))
            } else {
                odf::parse_with_package(&bytes, &mut cx, Some(&mut package))
            }
        } else {
            Err(unsupported(
                "ZIP package is not a supported Office document",
            ))
        }
    } else if input.starts_with(b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1") {
        legacy::parse(input, visibility == VisibilityScope::Picker, &mut cx)
    } else if input.starts_with(b"{\\rtf") {
        rtf::parse(input, &mut cx)
    } else if input.starts_with(b"\xef\xbb\xbf")
        || input.trim_ascii_start().starts_with(b"<")
        || input.starts_with(b"\xff\xfe")
        || input.starts_with(b"\xfe\xff")
    {
        if visibility == VisibilityScope::Picker {
            odf::parse_flat_for_picker(input, &mut cx)
        } else {
            odf::parse(input, &mut cx)
        }
    } else {
        Err(unsupported("Unsupported document content"))
    }?;
    cx.check()?;
    Ok(result)
}

fn put_int(out: &mut Vec<u8>, n: i32) {
    out.extend_from_slice(&n.to_be_bytes());
}
#[cfg(any(feature = "legacy-jni", test))]
fn put_string(out: &mut Vec<u8>, s: &str) {
    put_int(out, s.len() as i32);
    out.extend_from_slice(s.as_bytes());
}
#[cfg(any(feature = "legacy-jni", test))]
pub fn encode(result: Result<Document>) -> Vec<u8> {
    let styled = result.as_ref().is_ok_and(|doc| doc.sections.iter()
        .flat_map(|section| &section.blocks).any(|block| !block.styles.is_empty()));
    let directional = result.as_ref().is_ok_and(|doc| doc.sections.iter()
        .flat_map(|section| &section.blocks).any(|block| block.direction.is_some()));
    let odt = !styled && !directional && result.as_ref().is_ok_and(|doc| doc.format == "ODT"
        && doc.sections.iter().flat_map(|s| &s.blocks).any(|b| b.odt != Default::default()));
    let magic = match (odt, directional, styled) {
        (true, _, _) => b"ZFD5",
        (_, true, _) => b"ZFD3",
        (_, _, true) => b"ZFD2",
        _ => b"ZFD1",
    };
    let mut out = magic.to_vec();
    match result {
        Err(e) => {
            out.push(1);
            put_string(&mut out, e.code);
            put_string(&mut out, e.message);
        }
        Ok(d) => {
            out.push(0);
            put_string(&mut out, &d.format);
            out.push(d.truncated as u8);
            put_int(&mut out, d.warnings.len() as i32);
            let typed_images = d.has_reflow_jpeg();
            let mut reflow_warning = None;
            for w in d.warnings {
                let start = out.len();
                put_string(&mut out, &w);
                if w == REFLOW_WARNING || w == MIXED_REFLOW_WARNING { reflow_warning = Some(start..out.len()); }
            }
            put_int(&mut out, d.sections.len() as i32);
            for s in d.sections {
                put_string(&mut out, &s.title);
                put_string(&mut out, s.kind);
                put_int(&mut out, s.blocks.len() as i32);
                for b in s.blocks {
                    put_string(&mut out, b.kind);
                    put_string(&mut out, &b.text);
                    put_int(&mut out, b.row);
                    put_int(&mut out, b.column);
                    put_int(&mut out, b.level);
                    if odt {
                        out.push(u8::from(b.odt.break_before));
                        put_int(&mut out, b.odt.color.unwrap_or(-1));
                    }
                    if styled || directional {
                        put_int(&mut out, b.styles.len() as i32);
                        for style in b.styles {
                            put_int(&mut out, style.start as i32);
                            put_int(&mut out, style.end as i32);
                            out.push(style.flags);
                        }
                    }
                    if directional {
                        let direction = b.direction.unwrap_or_default();
                        out.push(direction.base);
                        put_int(&mut out, direction.runs.len() as i32);
                        for run in direction.runs {
                            put_int(&mut out, run.start as i32);
                            put_int(&mut out, run.end as i32);
                            out.push(run.kind);
                        }
                    }
                }
            }
            // The complete ordinary wire is still intact if the optional table cannot fit.
            if !odt && !styled && !directional {
                if let Some(table) = d.odp_placement {
                    if out.len().checked_add(table.len()).is_some_and(|size| size <= 2 * 1024 * 1024) {
                        out.extend_from_slice(&table);
                        out[..4].copy_from_slice(b"ZFD4");
                    }
                }
            }
            if !d.reflow_pictures.is_empty() {
                // An oversized optional table leaves the complete legacy text payload intact.
                let resource_header = if typed_images { 13 } else { 4 };
                let extra = 9 + 16 * d.reflow_pictures.len()
                    + d.reflow_images.iter().map(|image| resource_header + image.encoded.len()).sum::<usize>();
                if out.len() + extra <= 2 * 1024 * 1024 {
                    out.insert(4, magic[3] - b'0');
                    out[..4].copy_from_slice(if typed_images { b"ZFD7" } else { b"ZFD6" });
                    put_int(&mut out, d.reflow_images.len() as i32);
                    for image in d.reflow_images {
                        if typed_images {
                            out.push(image.kind as u8);
                            put_int(&mut out, image.width as i32);
                            put_int(&mut out, image.height as i32);
                        }
                        put_int(&mut out, image.encoded.len() as i32);
                        out.extend_from_slice(&image.encoded);
                    }
                    put_int(&mut out, d.reflow_pictures.len() as i32);
                    for p in d.reflow_pictures {
                        put_int(&mut out, p.section as i32);
                        put_int(&mut out, p.before_block as i32);
                        put_int(&mut out, p.display_width as i32);
                        put_int(&mut out, p.resource as i32);
                    }
                } else if let Some(range) = reflow_warning {
                    // Both parsers retain the generic warning installed by add_reflow_image.
                    // Its shorter replacement fits even when the text wire is already full.
                    let mut warning = Vec::new();
                    put_string(&mut warning, if typed_images { MIXED_WIRE_OMISSION } else { REFLOW_WIRE_OMISSION });
                    out.splice(range, warning);
                }
            }
        }
    }
    assert!(out.len() <= 2 * 1024 * 1024);
    out
}

#[cfg(feature = "catalog-jni")]
#[repr(C)]
pub struct Buffer {
    ptr: *mut u8,
    len: usize,
    capacity: usize,
}
#[cfg(feature = "legacy-jni")]
#[no_mangle]
pub unsafe extern "C" fn alldoc_doc_parse(
    input: *const u8,
    len: usize,
    name: *const u16,
    nlen: usize,
    opaque: *mut c_void,
    poll: extern "C" fn(*mut c_void) -> i32,
) -> Buffer {
    let result = catch_unwind(AssertUnwindSafe(|| {
        if len > INPUT || nlen > 512 {
            return Err(limit("Document input exceeds bounds"));
        }
        let hint = String::from_utf16(std::slice::from_raw_parts(name, nlen))
            .map_err(|_| bad("Invalid name Unicode"))?;
        preview(std::slice::from_raw_parts(input, len), &hint, &mut || {
            poll(opaque) != 0
        })
    }))
    .unwrap_or_else(|_| Err(bad("Native document parser failed")));
    let mut out = encode(result);
    let answer = Buffer {
        ptr: out.as_mut_ptr(),
        len: out.len(),
        capacity: out.capacity(),
    };
    std::mem::forget(out);
    answer
}
#[cfg(feature = "catalog-jni")]
#[cfg_attr(feature = "legacy-jni", no_mangle)]
pub unsafe extern "C" fn alldoc_doc_free(buffer: Buffer) {
    drop(Vec::from_raw_parts(buffer.ptr, buffer.len, buffer.capacity));
}
#[cfg(feature = "legacy-jni")]
extern "C" {
    fn alldoc_doc_jni(
        env: *mut c_void,
        cls: *mut c_void,
        input: *mut c_void,
        name: *mut c_void,
        cancel: *mut c_void,
    ) -> *mut c_void;
}
#[cfg(feature = "legacy-jni")]
#[no_mangle]
pub unsafe extern "C" fn Java_app_smallthingz_alldoc_core_NativeDocuments_previewNative(
    env: *mut c_void,
    cls: *mut c_void,
    input: *mut c_void,
    name: *mut c_void,
    cancel: *mut c_void,
) -> *mut c_void {
    alldoc_doc_jni(env, cls, input, name, cancel)
}

#[cfg(feature = "legacy-jni")]
#[no_mangle]
pub unsafe extern "C" fn Java_app_smallthingz_alldoc_core_DescriptorFlags_fcntlNative(
    _env: *mut c_void,
    _cls: *mut c_void,
    fd: i32,
    command: i32,
    argument: i32,
) -> i32 {
    descriptor_flags::fcntl(fd, command, argument)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jpeg_wire_has_one_original_resource_and_two_ordered_placements() {
        let jpeg = include_bytes!("../fixtures/reflow-checker.jpg");
        let mut doc = Document::new("RTF");
        let section = doc.section("Guide", "document").unwrap();
        for width in [0, 96] {
            assert!(doc.add_reflow_image(section, 0, width, ReflowImageKind::Jpeg, jpeg.to_vec()));
        }
        // Construct a complete expected wire independently, including the whole inner text body.
        fn field(out: &mut Vec<u8>, data: &[u8]) {
            out.extend_from_slice(&(data.len() as i32).to_be_bytes());
            out.extend_from_slice(data);
        }
        let mut expected = b"ZFD7\x01\x00".to_vec();
        field(&mut expected, b"RTF");
        expected.push(0);
        expected.extend_from_slice(&1i32.to_be_bytes());
        field(&mut expected, b"Reflow preview supports bounded standalone PNG and 8-bit grayscale or three-component JPEG pictures. Original layout, other drawings and embedded objects may be omitted.");
        expected.extend_from_slice(&1i32.to_be_bytes());
        field(&mut expected, b"Guide");
        field(&mut expected, b"document");
        expected.extend_from_slice(&0i32.to_be_bytes()); // blocks
        expected.extend_from_slice(&1i32.to_be_bytes()); // resources
        expected.push(2);
        for v in [16i32, 16] { expected.extend_from_slice(&v.to_be_bytes()); }
        field(&mut expected, jpeg);
        for v in [2i32, 0, 0, 0, 0, 0, 0, 96, 0] { expected.extend_from_slice(&v.to_be_bytes()); }
        assert_eq!(encode(Ok(doc)), expected);
    }

    // The same 16x16 authored checker used by the RTF parser regressions.
    const CHECKER_PNG: &[u8] = b"\x89\x50\x4e\x47\x0d\x0a\x1a\x0a\x00\x00\x00\x0d\x49\x48\x44\x52\x00\x00\x00\x10\x00\x00\x00\x10\x08\x02\x00\x00\x00\x90\x91\x68\x36\x00\x00\x00\x21\x49\x44\x41\x54\x78\x9c\x63\x78\xa1\xc9\x8d\x15\x71\x24\x9d\xc3\x8a\x18\x46\x35\xd0\x44\x03\x2e\x09\x5c\x06\x8d\x6a\xa0\x89\x06\x00\x79\x48\x2a\x10\x51\xa7\x82\x4e\x00\x00\x00\x00\x49\x45\x4e\x44\xae\x42\x60\x82";

    #[test]
    fn later_png_keeps_its_bytes_and_anchor_when_jpegs_fill_the_occurrence_limit() {
        let jpeg = include_bytes!("../fixtures/reflow-checker.jpg");
        let mut doc = Document::new("EPUB");
        let first = doc.section("First", "document").unwrap();
        let last = doc.section("Last", "document").unwrap();
        for width in 0..MAX_REFLOW_PICTURES {
            assert!(doc.add_reflow_image(first, 0, width as u32, ReflowImageKind::Jpeg, jpeg.to_vec()));
        }
        assert!(doc.can_add_reflow_image());
        assert!(doc.add_reflow_image(last, 0, 93, ReflowImageKind::Png, CHECKER_PNG.to_vec()));
        let pictures = &doc.reflow_pictures;
        assert_eq!(pictures.len(), 8);
        for (i, p) in pictures[..7].iter().enumerate() {
            assert_eq!((p.section, p.before_block, p.display_width, p.resource), (first, 0, i as u32, 0));
        }
        let p = &pictures[7];
        assert_eq!((p.section, p.before_block, p.display_width, p.resource), (last, 0, 93, 1));
        assert_eq!(doc.reflow_images[0].encoded.as_slice(), jpeg);
        assert_eq!(doc.reflow_images[1].encoded.as_slice(), CHECKER_PNG);
        assert!(doc.warnings.iter().any(|w| w == JPEG_BUDGET_WARNING));
    }

    #[test]
    fn pixel_budget_removes_unreferenced_jpeg_and_remaps_png_without_partial_loss() {
        let mut jpeg = include_bytes!("../fixtures/reflow-checker.jpg").to_vec();
        let frame = jpeg.windows(2).position(|w| w == [0xff, 0xc0]).unwrap();
        jpeg[frame+7..frame+9].copy_from_slice(&64u16.to_be_bytes());
        let mut doc = Document::new("RTF");
        let section = doc.section("Guide", "document").unwrap();
        for (width, kind, bytes) in [(20, ReflowImageKind::Jpeg, jpeg.as_slice()),
            (30, ReflowImageKind::Png, CHECKER_PNG), (40, ReflowImageKind::Jpeg, jpeg.as_slice())] {
            assert!(doc.add_reflow_image(section, 0, width, kind, bytes.to_vec()));
        }
        // These mutations exercise native header admission only. A 1024x1024 PNG
        // cannot coexist with the existing PNG, even after dropping all JPEGs.
        let mut large = CHECKER_PNG.to_vec();
        large[16..20].copy_from_slice(&1024u32.to_be_bytes());
        large[20..24].copy_from_slice(&1024u32.to_be_bytes());
        assert!(!doc.add_reflow_image(section, 0, 50, ReflowImageKind::Png, large.clone()));
        assert_eq!(doc.reflow_pictures.len(), 3);
        assert_eq!(doc.reflow_images.len(), 2);
        assert!(!doc.warnings.iter().any(|w| w == JPEG_BUDGET_WARNING));

        // The authored 16x16 PNG fits in the remaining 1024 pixels. The
        // 64x16 header-admitted JPEG would put the document over its budget.
        large[20..24].copy_from_slice(&1023u32.to_be_bytes());
        assert!(doc.add_reflow_image(section, 0, 50, ReflowImageKind::Png, large.clone()));
        assert_eq!(doc.reflow_pictures.iter().map(|p| (p.display_width, p.resource)).collect::<Vec<_>>(),
            vec![(30, 0), (50, 1)]);
        assert_eq!(doc.reflow_images[0].encoded.as_slice(), CHECKER_PNG);
        assert_eq!(doc.reflow_images[1].encoded, large);
        assert!(doc.warnings.iter().any(|w| w == JPEG_BUDGET_WARNING));
    }

    #[test]
    fn contiguous_text_stops_after_the_first_omitted_scalar() {
        for (limit, expected) in ["", "a", "a", "a", "a", "a😀", "a😀Z"].iter().enumerate() {
            for pieces in [["a", "😀", "Z"], ["a😀", "Z", ""], ["a", "😀Z", ""]] {
                let mut text = TextBuffer::default();
                let mut truncated = false;
                for piece in pieces {
                    text.append_limit(piece, limit, &mut truncated);
                }
                assert_eq!(text.as_str(), *expected);
                assert_eq!(truncated, limit < 6);
            }
        }
    }

    #[test]
    fn contiguous_exhaustion_follows_cell_transfers_and_resets_on_clear() {
        let mut paragraph = TextBuffer::default();
        let mut truncated = false;
        paragraph.append_limit("a", 2, &mut truncated);
        paragraph.append_limit("😀", 2, &mut truncated);
        let mut cell = TextBuffer::default();
        cell.append_buffer(&paragraph, &mut truncated);
        append(&mut cell, "Z", &mut truncated);
        assert_eq!(cell.as_str(), "a");
        assert!(truncated);
        paragraph.clear();
        append(&mut paragraph, "B", &mut truncated);
        cell.append_buffer(&paragraph, &mut truncated);
        assert_eq!(cell.as_str(), "a");
        cell.clear();
        cell.append_buffer(&paragraph, &mut truncated);
        append(&mut cell, "C", &mut truncated);
        assert_eq!(cell.as_str(), "BC");
        assert!(truncated); // Other omissions do not suppress an independent string.
    }

    #[test]
    fn omitted_blocks_report_truncation_at_both_limits() {
        for byte_limit in [false, true] {
            for extra in ["", "more"] {
                let mut doc = Document::new("test");
                let section = doc.section("", "document");
                if byte_limit {
                    doc.paragraph(section, &"x".repeat(TEXT));
                } else {
                    for _ in 0..4096 {
                        doc.paragraph(section, "x");
                    }
                }
                assert!(!doc.truncated);
                let blocks = doc.sections[0].blocks.len();
                doc.paragraph(section, extra);
                assert!(doc.truncated);
                assert_eq!(doc.sections[0].blocks.len(), blocks);
            }
        }
    }
}
