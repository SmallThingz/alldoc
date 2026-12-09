//! AllDoc bounded visual readers. Third-party format/render code is pinned under ../vendor.
mod image_regions;
mod raster_image_common;
mod sheet_image_regions;
mod raster_png;
mod reader_limits;
pub use reader_limits::{OUTPUT_LIMIT, MAX_PAGES, OUTPUT_PIXELS, REGION_MAX_SIDE};
const _: () = assert!(MAX_PAGES == wordcraft_layout::MAX_PAGES);
pub mod diagram_fonts;
pub mod diagram_font_plan;
pub mod diagram_font_runs;
pub mod diagram_glyph_layout;
#[cfg(feature = "diagram-worker")]
pub mod captured_merman_measurer;
#[cfg(feature = "diagram-worker")]
mod word_prepared_merman_line;
pub mod diagram_label_abi;
pub mod fonts;
mod word_print;
mod word_print_geometry;
pub mod selection;
pub mod word_reader_cli;
pub mod pptx_session;
pub mod sheets;
use quick_xml::events::Event;
use std::io::{Cursor, Read, Write};
use std::sync::Mutex;
use std::time::{Duration, Instant};
static RENDER_LOCK: Mutex<()> = Mutex::new(());
pub const INPUT_LIMIT: usize = 16 * 1024 * 1024;
pub const MAX_SIDE: u32 = 2800;

/// Original, unrotated page fractions; output allocation is independent of zoom.
#[derive(Clone, Copy, Debug)]
pub struct Region {
    pub left: f64,
    pub top: f64,
    pub right: f64,
    pub bottom: f64,
    pub width: u32,
    pub height: u32,
}

#[derive(Clone, Copy)]
struct RasterView { scale_x: f64, scale_y: f64, x: f64, y: f64, width: u32, height: u32 }
impl RasterView {
    fn affine(self) -> deckcraft_geom::Affine {
        deckcraft_geom::Affine::new([self.scale_x, 0.0, 0.0, self.scale_y, self.x, self.y])
    }
    fn full_page(page_width: f64, page_height: f64, width: u32, height: u32) -> Result<Self, String> {
        // The encoded canvas is the normalized page frame. Fit its rounded dimensions
        // exactly so a source fraction names the same content in a base page and a region.
        Region { left: 0.0, top: 0.0, right: 1.0, bottom: 1.0, width, height }.view(page_width, page_height)
    }
}
impl Region {
    fn checked(self) -> Result<Self, String> {
        if ![self.left, self.top, self.right, self.bottom].iter().all(|v| v.is_finite())
            || self.left < 0.0 || self.top < 0.0 || self.right > 1.0 || self.bottom > 1.0
            || self.right <= self.left || self.bottom <= self.top
            || self.width == 0 || self.height == 0 || self.width > REGION_MAX_SIDE || self.height > REGION_MAX_SIDE
            || u64::from(self.width) * u64::from(self.height) > OUTPUT_PIXELS {
            return Err("Invalid visual page region".into());
        }
        Ok(self)
    }
    fn view(self, page_width: f64, page_height: f64) -> Result<RasterView, String> {
        self.checked()?;
        // Reuse page-dimension admission, without the whole-page raster scale cap.
        fit(page_width, page_height, 128)?;
        let scale_x = f64::from(self.width) / (page_width * (self.right - self.left));
        let scale_y = f64::from(self.height) / (page_height * (self.bottom - self.top));
        let x = -self.left * page_width * scale_x;
        let y = -self.top * page_height * scale_y;
        // Keep transforms representable by the raster backend even for subnormal bounds.
        if ![scale_x, scale_y, x, y].iter().all(|v| v.is_finite()) || scale_x <= 0.0 || scale_y <= 0.0
            || scale_x > 1e6 || scale_y > 1e6 || x.abs() > 1e9 || y.abs() > 1e9 {
            return Err("Visual region geometry exceeds the raster bounds".into());
        }
        Ok(RasterView { scale_x, scale_y, x, y, width: self.width, height: self.height })
    }
}

#[derive(Debug)]
pub struct Page {
    pub format: u32, // 1 PNG; 2 PDF containing exactly the requested print page.
    pub width: u32,
    pub height: u32,
    pub page: u32,
    pub pages: u32,
    pub note: String,
    pub data: Vec<u8>,
    pub raster_regions: image_regions::ImageRegions,
    pub page_text: Option<selection::PageText>,
    pub shadow_coverage: Option<Vec<u8>>,
}
include!("reader_error.rs");
use raster_png::encode_png;
fn checked_dimensions(w: u32, h: u32) -> Result<(), String> {
    if w == 0 || h == 0 || w > 16384 || h > 16384 || u64::from(w) * u64::from(h) > 8_000_000 {
        return Err("Image dimensions exceed the bounded visual reader".into());
    }
    Ok(())
}
fn fit(w: f64, h: f64, side: u32) -> Result<(f64, u32, u32), String> {
    if !w.is_finite() || !h.is_finite() || w <= 0.0 || h <= 0.0 || w > 20000.0 || h > 20000.0 {
        return Err("Unsupported document page dimensions".into());
    }
    let k = (side as f64 / w.max(h)).min(if side <= 1400 { 2.0 } else { 4.0 });
    let ow = ((w * k).ceil().max(1.0) as u32).min(side);
    let oh = ((h * k).ceil().max(1.0) as u32).min(side);
    if u64::from(ow) * u64::from(oh) > OUTPUT_PIXELS {
        return Err("Visual output pixel limit".into());
    }
    Ok((k, ow, oh))
}
/// Reading and printing have no editor focus state; keep revision markup policy unchanged.
fn word_reader_display() -> wordcraft_layout::display::DisplayOptions {
    wordcraft_layout::display::DisplayOptions {
        dim_header: false,
        dim_body: false,
        ..Default::default()
    }
}

const WORD_LAYOUT_NOTE: &str = "Visual layout; font substitution or unsupported features may affect appearance";
const WORD_REFERENCE_SIDE: u32 = 1400;

fn read_word_layout(bytes: &[u8], check: &mut impl FnMut() -> Result<(), String>)
    -> Result<(wordcraft_doc::Document, wordcraft_layout::DocLayout), String> {
    let doc = wordcraft_docx::read_for_rendering(bytes).map_err(fail)?;
    fonts::admit_word(&doc);
    check()?;
    let layout = wordcraft_layout::layout_for_rendering(&doc);
    check()?;
    check_word_shaping(layout.shaping_errors)?;
    if layout.pages.is_empty() || layout.pages.len() > MAX_PAGES {
        return Err("DOCX page limit or empty layout".into());
    }
    Ok((doc, layout))
}

fn word_full_page_view(page: &wordcraft_layout::Page, side: u32) -> Result<RasterView, String> {
    let (scale, _, _) = fit(page.w as f64, page.h as f64, side)?;
    // Preserve the whole-page f32 output-dimension contract.
    let scale = (scale as f32).next_down();
    let width = (page.w * scale).ceil().max(1.0) as u32;
    let height = (page.h * scale).ceil().max(1.0) as u32;
    if width > side || height > side {
        return Err("DOCX output dimensions exceed the preview size".into());
    }
    RasterView::full_page(page.w as f64, page.h as f64, width, height)
}

fn append_preflight_note(note: &mut String, preflight: &str) {
    if !preflight.is_empty() {
        note.push_str("; ");
        note.push_str(preflight);
    }
}

fn check_word_shaping(errors: usize) -> Result<(), String> {
    if errors == 0 { Ok(()) }
    else { Err(format!("DOCX text shaping failed for {errors} text run{}", if errors == 1 { "" } else { "s" })) }
}

fn check_word_rendered(output: &wordcraft_render::Rendered, width: u32, height: u32) -> Result<(), String> {
    check_word_shaping(output.shaping_errors)?;
    if output.incomplete_glyphs != 0 {
        return Err(format!("DOCX renderer could not draw {} glyphs", output.incomplete_glyphs));
    }
    if output.width != width || output.height != height
        || output.pixels.len() != width as usize * height as usize * 4 {
        return Err("DOCX renderer output size mismatch".into());
    }
    Ok(())
}

// Follow the same visible master/layout/slide ownership as Deck's renderer.
// This is independent of image-region collection, which may stop at unknown
// image coverage before reaching a later omitted chart.
fn slide_note(pres: &deckcraft_model::Presentation, index: usize, approximated: bool,
    check: &mut impl FnMut() -> Result<(), String>) -> Result<String, String> {
    use deckcraft_model::{resolve::{self, Ctx}, Shape, ShapeKind};
    fn omitted(ctx: &Ctx, shapes: &[Shape], depth: usize,
        check: &mut impl FnMut() -> Result<(), String>) -> Result<bool, String> {
        if depth > 32 { return Ok(false); } // Matches the renderer's group traversal.
        for shape in shapes {
            check()?;
            if shape.hidden || !resolve::xfrm(ctx, shape).is_finite() { continue; }
            if shape.chart_omitted { return Ok(true); }
            if let ShapeKind::Group { children, .. } = &shape.kind
                && omitted(ctx, children, depth + 1, check)? { return Ok(true); }
        }
        Ok(false)
    }
    check()?;
    let slide = pres.slides.get(index).ok_or("Requested slide is outside this presentation")?;
    let ctx = Ctx::for_slide(pres, slide).ok_or("Slide layout is unavailable")?;
    let (show_layout, show_master) = resolve::show_master_shapes(slide, ctx.layout);
    let mut incomplete = false;
    if show_master {
        let master = Ctx::for_master(pres, ctx.master);
        for shape in &ctx.master.shapes {
            if shape.ph.is_none() && omitted(&master, std::slice::from_ref(shape), 0, check)? {
                incomplete = true; break;
            }
        }
    }
    if !incomplete && show_layout && let Some(layout) = ctx.layout {
        let owner = Ctx::for_layout(pres, ctx.master, layout);
        for shape in &layout.shapes {
            if shape.ph.is_none() && omitted(&owner, std::slice::from_ref(shape), 0, check)? {
                incomplete = true; break;
            }
        }
    }
    if !incomplete { incomplete = omitted(&ctx, &slide.shapes, 0, check)?; }
    let mut note = String::from("Visual slide; font substitution; playback/animation not rendered");
    if approximated { note.push_str("; Some path gradient geometry is approximated"); }
    if incomplete { note.push_str("; Incomplete chart content: a chart exceeded supported rendering limits"); }
    Ok(note)
}

// Ceil-sized output can extend fractionally beyond the slide's background path.
// Only an actually opaque resolved solid paper is extended to that final edge.
fn clear_opaque_slide_paper(pres: &deckcraft_model::Presentation, index: usize, opts: &mut deckcraft_render::RenderOpts<'_>) {
    let Some(slide) = pres.slides.get(index) else { return; };
    let Some(ctx) = deckcraft_model::resolve::Ctx::for_slide(pres, slide) else { return; };
    let (fill, ph) = deckcraft_model::resolve::background(&ctx, Some(slide));
    if let deckcraft_model::style::Fill::Solid { color } = fill {
        let color = ctx.color(&color, ph);
        if color.a == 255 { opts.clear = Some(color); }
    }
}
fn worksheet_extent(row: u32, col: u32) -> Result<(), String> {
    if !(1..=16_384).contains(&row) || !(1..=512).contains(&col) {
        return Err("Worksheet extent exceeds visual reader budget".into());
    }
    Ok(())
}
fn image_size(data: &[u8]) -> Result<(u32, u32), String> {
    deckcraft_render::raster_dimensions(data).map_err(fail)
}
// Container identification only: DeckCraft displays a clip's poster/glyph, never plays it.
fn is_clip(data: &[u8]) -> bool {
    (data.starts_with(b"RIFF") && matches!(data.get(8..12), Some(b"WAVE" | b"AVI ")))
        || data.starts_with(b"OggS")
        || data.starts_with(b"fLaC")
        || (data.len() >= 10 && data.starts_with(b"ID3") && (2..=4).contains(&data[3]))
        || (data.len() >= 4
            && data[0] == 0xff
            && data[1] & 0xe0 == 0xe0
            && data[1] & 0x18 != 0x08
            && data[1] & 0x06 != 0
            && data[2] & 0xf0 != 0xf0
            && data[2] & 0x0c != 0x0c)
        || data.starts_with(b"\x30\x26\xb2\x75\x8e\x66\xcf\x11\xa6\xd9\x00\xaa\x00\x62\xce\x6c")
        || (data.starts_with(b"\x1a\x45\xdf\xa3")
            && data[..data.len().min(4096)]
                .windows(7)
                .any(|w| w == b"\x42\x82\x84webm"))
        || (data.len() >= 16
            && data.get(4..8) == Some(b"ftyp")
            && matches!(
                data.get(8..12),
                Some(
                    b"isom"
                        | b"iso2"
                        | b"iso3"
                        | b"iso4"
                        | b"iso5"
                        | b"iso6"
                        | b"mp41"
                        | b"mp42"
                        | b"M4V "
                        | b"M4A "
                        | b"qt  "
                        | b"MSNV"
                        | b"3gp4"
                        | b"3gp5"
                        | b"3gp6"
                        | b"3g2a"
                )
            ))
}
fn package(
    bytes: &[u8],
    kind: u32,
    check: &mut dyn FnMut() -> Result<(), String>,
) -> Result<String, String> {
    let mut zip = zip::ZipArchive::new(Cursor::new(bytes)).map_err(fail)?;
    if zip.len() > 2048 {
        return Err("Too many package parts".into());
    }
    let mut expanded = 0u64;
    let mut elements = 0usize;
    let mut text = 0usize;
    let mut external = 0usize;
    let (mut worksheet_cells, mut worksheet_elements, mut worksheet_text) = (0usize, 0usize, 0usize);
    for i in 0..zip.len() {
        check()?;
        let mut f = zip.by_index(i).map_err(fail)?;
        let name = f.name().map_err(fail)?.into_owned();
        let size = f.size();
        if name.len() > 512
            || name
                .split('/')
                .any(|p| p == ".." || p.is_empty() && name.starts_with('/'))
        {
            return Err("Unsupported package part name".into());
        }
        expanded = expanded
            .checked_add(size)
            .ok_or("Package length overflow")?;
        if size > 8 * 1024 * 1024 || expanded > 32 * 1024 * 1024 {
            return Err("Expanded package exceeds visual reader budget".into());
        }
        let is_xml = name.ends_with(".xml") || name.ends_with(".rels");
        let is_image = name.starts_with("word/media/")
            || name.starts_with("ppt/media/")
            || name.starts_with("xl/media/");
        if !is_xml && !is_image {
            let mut actual = 0u64;
            let mut buffer = [0u8; 8192];
            loop {
                check()?;
                let n = f.read(&mut buffer).map_err(fail)?;
                if n == 0 {
                    break;
                }
                actual += n as u64;
                if actual > size {
                    return Err("Package part size mismatch".into());
                }
            }
            if actual != size {
                return Err("Truncated package part".into());
            }
            continue;
        }
        if is_xml && kind != 3 && size > 2 * 1024 * 1024 {
            return Err("XML part exceeds visual reader budget".into());
        }
        let mut data = Vec::with_capacity(size as usize);
        let mut buf = [0u8; 8192];
        loop {
            check()?;
            let n = f.read(&mut buf).map_err(fail)?;
            if n == 0 {
                break;
            }
            data.extend_from_slice(&buf[..n]);
            if data.len() > size as usize {
                return Err("Package part size mismatch".into());
            }
        }
        if data.len() != size as usize {
            return Err("Truncated package part".into());
        }
        if is_image {
            if image::guess_format(&data).is_ok() {
                let (w, h) = image_size(&data)?;
                checked_dimensions(w, h)?;
            } else if !(kind == 2 && is_clip(&data))
                && !name.ends_with(".svg")
                && !name.ends_with(".emf")
                && !name.ends_with(".wmf")
            {
                return Err("Unsupported embedded image encoding".into());
            }
            continue;
        }
        let mut parser = quick_xml::Reader::from_reader(data.as_slice());
        let mut depth = 0usize;
        let (mut sheet_row, mut sheet_col) = (0u32, 0u32);
        let mut worksheet = false;
        loop {
            check()?;
            let event = parser.read_event().map_err(fail)?;
            let starting = matches!(&event, Event::Start(_));
            match event {
                Event::Start(e) | Event::Empty(e) => {
                    if depth == 0 {
                        worksheet = kind == 3 && e.local_name().into_inner() == "worksheet";
                        if !worksheet && size > 2 * 1024 * 1024 {
                            return Err("XML part exceeds visual reader budget".into());
                        }
                    }
                    // GridCraft streams rows independently of the enclosing root name.
                    let row_element = kind == 3 && e.local_name().into_inner() == "row";
                    let cell = kind == 3 && e.local_name().into_inner() == "c";
                    if row_element {
                        sheet_row = sheet_row.saturating_add(1);
                        sheet_col = 0;
                    }
                    if cell {
                        sheet_col = sheet_col.saturating_add(1);
                        worksheet_cells += 1;
                        if worksheet_cells > 131_072 {
                            return Err("Workbook cell count exceeds visual reader budget".into());
                        }
                    }
                    let mut cell_row = sheet_row;
                    let (count, limit) = if worksheet {
                        (&mut worksheet_elements, 524_288)
                    } else {
                        // A layered 96-slide deck uses about 138k elements across slides, notes
                        // and layouts. Keep a finite package-wide budget for the eager importer.
                        (&mut elements, if kind == 2 { 262_144 } else { 64_000 })
                    };
                    *count += 1;
                    if *count > limit {
                        return Err("Document structure exceeds visual reader budget".into());
                    }
                    for a in e.attributes().with_checks(true) {
                        let a = a.map_err(fail)?;
                        if a.value.len() > 8192 {
                            return Err("Document attribute exceeds visual reader budget".into());
                        }
                        if a.key.into_inner() == "TargetMode" && a.value.as_ref() == "External" {
                            external += 1;
                        }
                        if row_element && a.key.into_inner() == "r" {
                            sheet_row = a.value.parse::<u32>()
                                .map_err(fail)?;
                        }
                        if cell && a.key.into_inner() == "r" {
                            let v = a.value.as_ref();
                            sheet_col = v.bytes().take_while(|c| c.is_ascii_alphabetic()).fold(
                                0u32,
                                |n, c| {
                                    n.saturating_mul(26)
                                        .saturating_add((c.to_ascii_uppercase() - b'A' + 1) as u32)
                                },
                            );
                            cell_row = v
                                .trim_start_matches(|c: char| c.is_ascii_alphabetic())
                                .parse::<u32>()
                                .map_err(fail)?;
                        }
                    }
                    // Formatting-only rows may span Excel's full grid. Actual cells retain
                    // the smaller visual-reader extent, checked independently below.
                    if row_element && !(1..=gridcraft_core::MAX_ROWS).contains(&sheet_row) {
                        return Err("Invalid worksheet row metadata".into());
                    }
                    if cell {
                        worksheet_extent(cell_row, sheet_col)?;
                    }
                    if starting {
                        depth += 1;
                        if depth > 64 {
                            return Err("Document XML depth exceeds visual reader budget".into());
                        }
                    }
                }
                Event::Text(e) => {
                    let (count, limit) = if worksheet {
                        (&mut worksheet_text, 2 * 1024 * 1024)
                    } else {
                        (&mut text, 512 * 1024)
                    };
                    *count = count.checked_add(e.len()).ok_or("Text length overflow")?;
                    if *count > limit {
                        return Err("Document text exceeds visual reader budget".into());
                    }
                }
                Event::CData(e) => {
                    let (count, limit) = if worksheet {
                        (&mut worksheet_text, 2 * 1024 * 1024)
                    } else {
                        (&mut text, 512 * 1024)
                    };
                    *count = count.checked_add(e.len()).ok_or("Text length overflow")?;
                    if *count > limit {
                        return Err("Document text exceeds visual reader budget".into());
                    }
                }
                Event::End(_) => depth = depth.saturating_sub(1),
                Event::DocType(_) => {
                    return Err("XML declarations with document types are unsupported".into());
                }
                Event::Eof => {
                    if !worksheet && size > 2 * 1024 * 1024 {
                        return Err("XML part exceeds visual reader budget".into());
                    }
                    break;
                }
                _ => {}
            }
        }
    }
    Ok(if external > 0 {
        format!(
            "{} external resources/links omitted; offline reader",
            external
        )
    } else {
        String::new()
    })
}
pub fn render(
    bytes: &[u8],
    kind: u32,
    page: u32,
    side: u32,
    cancel: impl FnMut() -> bool,
) -> Result<Page, String> {
    render_target(bytes, kind, page, side, None, None, None, cancel)
}

pub fn render_region(bytes: &[u8], kind: u32, page: u32, region: Region,
    cancel: impl FnMut() -> bool) -> Result<Page, String> {
    render_target(bytes, kind, page, 0, Some(region), None, None, cancel)
}

/// Colors for the bounded ordinary-text DOCX display path.
pub use wordcraft_render::ReaderPalette as WordReaderPalette;

mod reader_wire;
pub use reader_wire::write_word_display_file;

pub struct WordDisplayPage {
    pub page: Page,
    pub palette: WordReaderPalette,
    pub semantic_applied: bool,
}

/// Display-only entry point. Authored render and print entry points keep their existing policy.
pub fn render_word_display(bytes: &[u8], page: u32, side: u32, palette: WordReaderPalette,
    cancel: impl FnMut() -> bool) -> Result<WordDisplayPage, String> {
    let mut applied = false;
    let page = render_target(bytes, 1, page, side, None, None, Some((palette, &mut applied)), cancel)?;
    Ok(WordDisplayPage { page, palette, semantic_applied: applied })
}

/// Uses full-page eligibility even when the requested region excludes unsupported content.
pub fn render_word_region_display(bytes: &[u8], page: u32, region: Region, palette: WordReaderPalette,
    cancel: impl FnMut() -> bool) -> Result<WordDisplayPage, String> {
    let mut applied = false;
    let page = render_target(bytes, 1, page, 0, Some(region), None, Some((palette, &mut applied)), cancel)?;
    Ok(WordDisplayPage { page, palette, semantic_applied: applied })
}

/// Print-only companion to the visual render. The receipt shares the exact layout and raster.
pub fn render_word_print(bytes: &[u8], page: u32, side: u32, target_width: u32,
    cancel: impl FnMut() -> bool) -> Result<(Page, Option<Vec<u8>>), String> {
    if !(1..=MAX_SIDE).contains(&target_width) { return Err("Invalid printed page width".into()); }
    let mut text = None;
    let page = render_target(bytes, 1, page, side, None, Some((target_width, &mut text)), None, cancel)?;
    Ok((page, text))
}

fn render_target(bytes: &[u8], kind: u32, page: u32, side: u32, region: Option<Region>,
    print: Option<(u32, &mut Option<Vec<u8>>)>, reader: Option<(WordReaderPalette, &mut bool)>,
    cancel: impl FnMut() -> bool) -> Result<Page, String> {
    render_target_with_geometry(bytes, kind, page, side, region, print, reader, false, cancel)
}

/// Authored paint for a retained Adaptive decline, with its own geometry admission.
pub fn pptx_fallback_region(bytes: &[u8], page: u32, region: Region, cancel: impl FnMut() -> bool)
    -> Result<Page, String> {
    render_target_with_geometry(bytes, 2, page, 0, Some(region), None, None, true, cancel)
}

fn render_target_with_geometry(bytes: &[u8], kind: u32, page: u32, side: u32, region: Option<Region>,
    print: Option<(u32, &mut Option<Vec<u8>>)>, reader: Option<(WordReaderPalette, &mut bool)>,
    adaptive_fallback: bool, mut cancel: impl FnMut() -> bool) -> Result<Page, String> {
    let start = Instant::now();
    let mut check = || {
        if cancel() {
            Err("CANCELLED".into())
        } else if start.elapsed() > Duration::from_secs(15) {
            Err("Visual reader time limit".into())
        } else {
            Ok(())
        }
    };
    check()?;
    if bytes.is_empty() || bytes.len() > INPUT_LIMIT {
        return Err("Visual reader input limit is 16 MiB".into());
    }
    if let Some(region) = region { region.checked()?; }
    else if !(128..=MAX_SIDE).contains(&side) {
        return Err("Output side must be 128 through 2800".into());
    }
    let _guard = loop {
        check()?;
        match RENDER_LOCK.try_lock() {
            Ok(g) => break g,
            Err(std::sync::TryLockError::WouldBlock) => {
                std::thread::sleep(Duration::from_millis(5))
            }
            Err(std::sync::TryLockError::Poisoned(e)) => {
                RENDER_LOCK.clear_poison();
                break e.into_inner();
            }
        }
    };
    check()?;
    if !(1..=3).contains(&kind) {
        return Err("No visual renderer for this document format".into());
    }
    let preflight = package(bytes, kind, &mut check)?;
    check()?;
    let pptx_reader = kind == 2 && reader.is_some();
    let mut result = match kind {
        1 => {
            let (doc, layout) = read_word_layout(bytes, &mut check)?;
            if page as usize >= layout.pages.len() {
                return Err("Requested page is outside this document".into());
            }
            let index = page as usize;
            let p = &layout.pages[index];
            let view = if let Some(region) = region { region.view(p.w as f64, p.h as f64)? }
                else { word_full_page_view(p, side)? };
            let (w, h) = (view.width, view.height);
            let mut unconfirmed_images = Vec::new();
            let mut raster_regions = image_regions::word_view(&doc, p, view.affine(), w, h, &mut unconfirmed_images, &mut check)?;
            let page_text = if region.is_none() && side >= WORD_REFERENCE_SIDE { Some(selection::word(&doc, p, &mut check)?) } else { None };
            let options = wordcraft_render::RenderOptions { display: word_reader_display(), ..Default::default() };
            let output = if let Some((palette, applied)) = reader {
                let rendered = wordcraft_render::render_region_reader(&doc, p, w, h, view.affine(),
                    &mut unconfirmed_images, palette, &mut check)?;
                *applied = rendered.semantic_applied;
                rendered.image
            } else {
                wordcraft_render::render_region_confirming_opaque_images(&doc, p, w, h, view.affine(),
                    &options, &mut unconfirmed_images)
            };
            if !unconfirmed_images.is_empty() { raster_regions = None; }
            check()?;
            check_word_rendered(&output, w, h)?;
            if let Some((target, receipt)) = print {
                *receipt = word_print::receipt(&doc, p, page, &output, target, || check().is_err());
                check()?;
            }
            Page {
                format: 1,
                width: w,
                height: h,
                page: index as u32,
                pages: layout.pages.len() as u32,
                note: WORD_LAYOUT_NOTE.into(),
                data: encode_png(output.width, output.height, output.pixels),
                raster_regions,
                page_text,
                shadow_coverage: None,
            }
        }
        2 => {
            let pres = deckcraft_pptx::import(bytes).map_err(fail)?;
            fonts::admit_deck(&pres);
            check()?;
            if pres.slides.is_empty() || pres.slides.len() > MAX_PAGES {
                return Err("PPTX slide limit or empty presentation".into());
            }
            if page as usize >= pres.slides.len() {
                return Err("Requested slide is outside this presentation".into());
            }
            let index = page as usize;
            let view = if let Some(region) = region { region.view(pres.slide_size.width, pres.slide_size.height)? }
            else {
                let (_, width, height) = fit(pres.slide_size.width, pres.slide_size.height, side)?;
                RasterView::full_page(pres.slide_size.width, pres.slide_size.height, width, height)?
            };
            let (w, h) = (view.width, view.height);
            let roster = (reader.is_some() || adaptive_fallback)
                .then(|| fonts::discover_slide_faces(&pres, index, &mut check)).transpose()?;
            if adaptive_fallback {
                if let Some(history) = &roster { history.verify(false)?; }
            }
            // Stage the decision locally until the painted view passes the font check.
            let publish_reader = reader;
            let mut applied_geometry = false;
            let reader = match &publish_reader {
                Some((palette, _)) => Some((*palette, &mut applied_geometry)),
                None => None,
            };
            let mut opts = deckcraft_render::RenderOpts {
                scale: view.scale_x,
                offset: (view.x, view.y),
                view: Some(view.affine()),
                size: Some((w, h)),
                threads: 2,
                preserve_background_alpha: true,
                ..Default::default()
            };
            clear_opaque_slide_paper(&pres, index, &mut opts);
            let page_text = if region.is_none() && side >= 1400 { Some(selection::slide(&pres, index, &mut check)?) } else { None };
            let (output, shadow_coverage, approximated_path_gradients) = if let Some((palette, applied)) = reader {
                let rgb = |wordcraft_doc::Rgb(r, g, b)| [r, g, b];
                let (image, coverage, gradients, decision) = deckcraft_render::render_slide_reader_with_shadow_coverage(
                    &pres, index, &opts, rgb(palette.paper), rgb(palette.body), OUTPUT_LIMIT, &mut check,
                ).map_err(fail)?;
                *applied = decision;
                (image, coverage, gradients)
            } else {
                deckcraft_render::render_slide_with_shadow_coverage(
                    &pres, index, &opts, OUTPUT_LIMIT, &mut check).map_err(fail)?
            };
            check()?;
            if output.width != w
                || output.height != h
                || output.pixels.len() != w as usize * h as usize * 4
            {
                return Err("PPTX renderer could not complete the image within supported bounds".into());
            }
            // Reuse source-alpha evidence from pictures decoded during this render.
            // Unknown/evicted data remains conservative; this does not decode again.
            let raster_regions = image_regions::slide_view(&pres, index, view.affine(), w, h, &mut check)?;
            if let Some(history) = roster { history.verify(applied_geometry)?; }
            if let Some((_, applied)) = publish_reader { *applied = applied_geometry; }
            Page {
                format: 1,
                width: w,
                height: h,
                page: index as u32,
                pages: pres.slides.len() as u32,
                note: slide_note(&pres, index, approximated_path_gradients, &mut check)?,
                data: encode_png(output.width, output.height, output.pixels),
                raster_regions,
                page_text,
                shadow_coverage,
            }
        }
        3 => {
            let (mut wb, report) = gridcraft_xlsx::read_xlsx_for_viewing(bytes).map_err(fail)?;
            fonts::admit_sheet();
            check()?;
            if report.unsupported_print_areas {
                return Err("Disjoint worksheet print areas are unsupported; use Normal grid view or a single print area".into());
            }
            let mut layouts = gridcraft_engine::cmd::print::layouts(
                &wb,
                &gridcraft_engine::cmd::print::PrintOptions {
                    all_sheets: true,
                    ..Default::default()
                },
            );
            check()?;
            let total: usize = layouts.iter().map(|l| l.pages.len()).sum();
            if total == 0 || total > MAX_PAGES {
                return Err("XLSX print page limit or empty workbook".into());
            }
            if page as usize >= total {
                return Err("Requested page is outside this workbook".into());
            }
            let index = page as usize;
            let mut offset = 0usize;
            let mut chosen = None;
            for mut l in layouts.drain(..) {
                if index < offset + l.pages.len() {
                    let p = l.pages[index - offset];
                    l.pages = vec![p];
                    chosen = Some(l);
                    break;
                }
                offset += l.pages.len();
            }
            let chosen = chosen.ok_or("Worksheet print page unavailable")?;
            let view = if let Some(region) = region { region.view(chosen.page_w as f64, chosen.page_h as f64)? }
            else {
                let (_, width, height) = fit(chosen.page_w as f64, chosen.page_h as f64, side)?;
                RasterView::full_page(chosen.page_w as f64, chosen.page_h as f64, width, height)?
            };
            let (w, h) = (view.width, view.height);
            let mut equation_bytes_remaining = gridcraft_model::MAX_EQUATION_LAYOUT_BYTES;
            sheets::prepare_sheet_equations(wb.sheet_mut(chosen.sheet).ok_or("Worksheet unavailable")?,
                &mut equation_bytes_remaining, &mut check)?;
            let raster_regions = image_regions::sheet_view(&wb, &chosen, view.affine(), w, h, &mut check)?;
            let output = gridcraft_engine::cmd::print::render_raster_region(
                &wb, &[chosen], "Document", "", w, h, view.scale_x, view.scale_y, view.x, view.y, index + 1, total,
            )?;
            check()?;
            if output.width != w || output.height != h {
                return Err("Worksheet raster output dimensions changed".into());
            }
            let data = encode_png(w, h, output.pixels);
            let icons = if sheets::has_icon_sets(&wb) { "; conditional-format icons omitted; saved values retained" } else { "" };
            let mut note = format!("GridCraft worksheet print geometry; cached values; Unicode font fallback; system-font coverage varies{icons}");
            if let Some(warning) = sheets::import_warning(&report) { note.push_str("; "); note.push_str(&warning); }
            Page{format:1,width:w,height:h,page:index as u32,pages:total as u32,note,data,raster_regions,page_text:None,shadow_coverage:None}
        }
        _ => {
            return Err("No visual renderer for this document format".into());
        }
    };
    check()?;
    append_preflight_note(&mut result.note, &preflight);
    admit_encoded_page(&result)?;
    if pptx_reader {
        finish_pptx_reader_page(&mut result, region)?;
    }
    Ok(result)
}
/// Text-only fallback for a page whose bounded base receipt is no longer retained.
pub fn page_text(bytes: &[u8], kind: u32, page: u32, cancel: impl FnMut() -> bool)
    -> Result<(selection::PageText, u32), String> {
    match office_text(bytes, kind, page, OfficeTextRequest::Page, cancel)? {
        (OfficeText::Page(text), pages) => Ok((text, pages)),
        _ => Err("Invalid page text response".into()),
    }
}
pub fn page_selection(bytes: &[u8], kind: u32, page: u32, points: [[f64; 2]; 2],
    cancel: impl FnMut() -> bool) -> Result<(selection::SelectionContext, u32), String> {
    match office_text(bytes, kind, page, OfficeTextRequest::Selection(points), cancel)? {
        (OfficeText::Selection(text), pages) => Ok((text, pages)),
        _ => Err("Invalid point selection response".into()),
    }
}
pub(crate) struct WordBootstrap {
    width: u32,
    height: u32,
    pages: u32,
    note: String,
    text: selection::PageText,
}

pub(crate) fn word_bootstrap(bytes: &[u8], cancel: impl FnMut() -> bool) -> Result<WordBootstrap, String> {
    match office_text(bytes, 1, 0, OfficeTextRequest::WordBootstrap, cancel)? {
        (OfficeText::WordBootstrap(info), _) => Ok(info),
        _ => Err("Invalid Word bootstrap response".into()),
    }
}

#[derive(Clone, Copy)]
enum OfficeTextRequest { Page, Selection([[f64; 2]; 2]), WordBootstrap }
enum OfficeText { Page(selection::PageText), Selection(selection::SelectionContext), WordBootstrap(WordBootstrap) }

fn office_text(bytes: &[u8], kind: u32, page: u32, request: OfficeTextRequest,
    cancel: impl FnMut() -> bool) -> Result<(OfficeText, u32), String> {
    office_text_with_geometry(bytes, kind, page, request, false, cancel)
}

pub fn pptx_reader_text(bytes: &[u8], page: u32, cancel: impl FnMut() -> bool)
    -> Result<(selection::PageText, u32), String> {
    match office_text_with_geometry(bytes, 2, page, OfficeTextRequest::Page, true, cancel)? {
        (OfficeText::Page(text), pages) => Ok((text, pages)),
        _ => Err("Invalid PPTX reader text response".into()),
    }
}

pub fn pptx_reader_selection(bytes: &[u8], page: u32, points: [[f64; 2]; 2], cancel: impl FnMut() -> bool)
    -> Result<(selection::SelectionContext, u32), String> {
    match office_text_with_geometry(bytes, 2, page, OfficeTextRequest::Selection(points), true, cancel)? {
        (OfficeText::Selection(text), pages) => Ok((text, pages)),
        _ => Err("Invalid PPTX reader selection response".into()),
    }
}

fn office_text_with_geometry(bytes: &[u8], kind: u32, page: u32, request: OfficeTextRequest,
    adaptive_geometry: bool, mut cancel: impl FnMut() -> bool) -> Result<(OfficeText, u32), String> {
    let start = Instant::now();
    let mut check = || {
        if cancel() { Err("CANCELLED".to_string()) }
        else if start.elapsed() > Duration::from_secs(15) { Err("Visual reader time limit".to_string()) }
        else { Ok(()) }
    };
    check()?;
    if bytes.is_empty() || bytes.len() > INPUT_LIMIT { return Err("Visual reader input limit is 16 MiB".into()); }
    if !(1..=2).contains(&kind) { return Err("Page text geometry unavailable for this format".into()); }
    let _guard = loop {
        check()?;
        match RENDER_LOCK.try_lock() {
            Ok(guard) => break guard,
            Err(std::sync::TryLockError::WouldBlock) => std::thread::sleep(Duration::from_millis(5)),
            Err(std::sync::TryLockError::Poisoned(error)) => { RENDER_LOCK.clear_poison(); break error.into_inner(); }
        }
    };
    let preflight = package(bytes, kind, &mut check)?;
    let result = if kind == 1 {
        let (doc, layout) = read_word_layout(bytes, &mut check)?;
        let chosen = layout.pages.get(page as usize).ok_or("Requested page is outside this document")?;
        let pages = layout.pages.len() as u32;
        let text = match request {
            OfficeTextRequest::Selection(points) =>
                OfficeText::Selection(selection::word_context(&doc, chosen, points, &mut check)?),
            OfficeTextRequest::Page => OfficeText::Page(selection::word(&doc, chosen, &mut check)?),
            OfficeTextRequest::WordBootstrap => {
                let view = word_full_page_view(chosen, WORD_REFERENCE_SIDE)?;
                let mut note = WORD_LAYOUT_NOTE.to_owned();
                append_preflight_note(&mut note, &preflight);
                OfficeText::WordBootstrap(WordBootstrap { width: view.width, height: view.height, pages, note,
                    text: selection::word(&doc, chosen, &mut check)? })
            }
        };
        (text, pages)
    } else {
        let pres = deckcraft_pptx::import(bytes).map_err(fail)?;
        fonts::admit_deck(&pres);
        check()?;
        if pres.slides.is_empty() || pres.slides.len() > MAX_PAGES { return Err("PPTX slide limit or empty presentation".into()); }
        let roster = adaptive_geometry.then(|| fonts::discover_slide_faces(&pres, page as usize, &mut check)).transpose()?;
        let text = match request {
            OfficeTextRequest::Selection(points) =>
                OfficeText::Selection(selection::slide_context(&pres, page as usize, points, &mut check)?),
            OfficeTextRequest::Page => OfficeText::Page(selection::slide(&pres, page as usize, &mut check)?),
            OfficeTextRequest::WordBootstrap => return Err("Word bootstrap requires DOCX".into()),
        };
        // The caller must bind this route to a published Adaptive base. A
        // declined base already proved cold/ready equality at publication.
        if let Some(history) = roster { history.verify(true)?; }
        (text, pres.slides.len() as u32)
    };
    check()?;
    Ok(result)
}

pub fn wire(result: Result<Page, String>) -> Vec<u8> {
    wire_parts(result, None).concat()
}
pub fn wire_region(result: Result<Page, String>, region: Region) -> Vec<u8> {
    wire_parts(result, Some(region)).concat()
}
/// Write the ordinary worker receipt without duplicating its encoded page payloads.
pub fn write_wire_file(path: &std::path::Path, result: Result<Page, String>, region: Option<Region>) -> std::io::Result<()> {
    let parts = wire_parts(result, region);
    let mut file = std::fs::File::create(path)?;
    for part in parts {
        file.write_all(&part)?;
    }
    Ok(())
}

fn admit_encoded_page(page: &Page) -> Result<(), String> {
    if page.data.is_empty() || page.data.len().checked_add(
        page.shadow_coverage.as_ref().map_or(0, Vec::len)).is_none_or(|size| size > OUTPUT_LIMIT) {
        return Err("Visual output exceeds budget or is empty".into());
    }
    Ok(())
}

fn finish_pptx_reader_page(page: &mut Page, region: Option<Region>) -> Result<(), String> {
    admit_shadow_receipt(page, region, OUTPUT_LIMIT)?;
    page.shadow_coverage = None;
    Ok(())
}

// Both display and authored paths must fit the complete authored receipt before
// the display envelope can omit its auxiliary coverage channel.
fn admit_shadow_receipt(page: &Page, region: Option<Region>, limit: usize) -> Result<(), String> {
    let Some(coverage) = &page.shadow_coverage else { return Ok(()) };
    let text = if region.is_none() {
        page.page_text.as_ref().map_or(0, selection::successful_wire_len)
    } else { 0 };
    let parts = [
        if region.is_some() { 60 } else { 44 },
        page.raster_regions.as_ref().map_or(0, |r| r.len().saturating_mul(16)),
        page.note.len(), page.data.len(), text, coverage.len(),
    ];
    if parts.into_iter().try_fold(0usize, usize::checked_add).is_none_or(|size| size > limit) {
        return Err("Visual output exceeds shared shadow receipt budget".into());
    }
    Ok(())
}

// Header (including note), main document bytes, page text, shadow coverage, in wire order.
fn wire_parts(result: Result<Page, String>, region: Option<Region>) -> [Vec<u8>; 4] {
    let has_text = region.is_none() && result.as_ref().is_ok_and(|p| p.page_text.is_some());
    let has_shadow = result.as_ref().is_ok_and(|p| p.shadow_coverage.is_some());
    let mut out = if has_shadow {
        if region.is_some() { b"ZFR6" } else { b"ZFR5" }
    } else if region.is_some() { b"ZFR3" } else if has_text { b"ZFR4" } else { b"ZFR2" }.to_vec();
    match result {
        Ok(p) => {
            if let Err(error) = admit_shadow_receipt(&p, region, OUTPUT_LIMIT) {
                return wire_parts(Err(error), region);
            }
            let text = p.page_text.map(|text| selection::wire(Ok(text), p.page, p.pages));
            for n in [
                p.format,
                p.width,
                p.height,
                p.page,
                p.pages,
                p.note.len() as u32,
                p.data.len() as u32,
            ] {
                out.extend_from_slice(&n.to_le_bytes())
            }
            out.extend_from_slice(&p.raster_regions.as_ref().map_or(u32::MAX, |r| r.len() as u32).to_le_bytes());
            if has_text || has_shadow {
                let len = if has_text { text.as_ref().map_or(0, Vec::len) } else { 0 };
                out.extend_from_slice(&(len as u32).to_le_bytes());
            }
            if has_shadow {
                out.extend_from_slice(&(p.shadow_coverage.as_ref().map_or(0, Vec::len) as u32).to_le_bytes());
            }
            if let Some(region) = region {
                for value in [region.left, region.top, region.right, region.bottom] {
                    out.extend_from_slice(&(value as f32).to_le_bytes());
                }
            }
            if let Some(regions) = p.raster_regions {
                for region in regions { for value in region { out.extend_from_slice(&value.to_le_bytes()); } }
            }
            out.extend_from_slice(p.note.as_bytes());
            let text = if has_text { text.unwrap_or_default() } else { Vec::new() };
            [out, p.data, text, p.shadow_coverage.unwrap_or_default()]
        }
        Err(e) => {
            let e = e.chars().take(2048).collect::<String>();
            for n in [0, 0, 0, 0, 0, e.len() as u32, 0] {
                out.extend_from_slice(&n.to_le_bytes())
            }
            out.extend_from_slice(&u32::MAX.to_le_bytes());
            if let Some(region) = region {
                for value in [region.left, region.top, region.right, region.bottom] {
                    out.extend_from_slice(&(value as f32).to_le_bytes());
                }
            }
            out.extend_from_slice(e.as_bytes());
            [out, Vec::new(), Vec::new(), Vec::new()]
        }
    }
}

#[cfg(test)]
mod tests;
