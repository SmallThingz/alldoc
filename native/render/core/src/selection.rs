//! Bounded selection geometry from the same layouts used to rasterize Office pages.
//! Text offsets are UTF-16; geometry is the original, unrotated normalized page.
use deckcraft_geom::{Affine, KurboShape, Rect};
use deckcraft_model::{Presentation, Shape, ShapeKind};
use wordcraft_layout::para::ClKind;

pub const WIRE_LIMIT: usize = 128 * 1024;
pub const TEXT_LIMIT: usize = 32 * 1024;
pub const BOX_LIMIT: usize = 4096;
const HEADER_BYTES: usize = 36;
const BOX_BYTES: usize = 28;

// Authored bidi controls affect visual order but have no ink rectangle of their own.
fn bidi_control(ch: char) -> bool {
    matches!(ch, '\u{061c}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
}

#[derive(Debug, Clone)]
pub struct TextBox {
    pub start: u32,
    pub end: u32,
    pub bounds: [f32; 4],
    pub resolved_rtl: Option<bool>,
}
#[derive(Debug, Clone)]
pub struct PageText {
    pub text: String,
    /// Word enclosures preserve long-press targets and the full-text completeness contract.
    pub boxes: Vec<TextBox>,
    /// Optional measured shaping-cluster/scalar ranges, including spaces with a real advance.
    /// Consumers join these at Unicode grapheme boundaries; ligature bounds may coincide.
    pub glyphs: Vec<TextBox>,
    pub complete: bool,
}
impl Default for PageText {
    fn default() -> Self {
        Self { text: String::new(), boxes: Vec::new(), glyphs: Vec::new(), complete: true }
    }
}
impl PageText {
    pub fn unavailable() -> Self { Self { complete: false, ..Self::default() } }
}

struct Collector {
    page: PageText,
    width: f64,
    height: f64,
    utf16: u32,
    pending_paragraphs: usize,
    word: String,
    bounds: Option<Rect>,
    word_rtl: Option<bool>,
    mixed_direction: bool,
    word_utf16: u32,
    word_glyphs: Vec<TextBox>,
    glyph_groups: Vec<usize>,
    glyphs_full: bool,
    full: bool,
}
impl Collector {
    fn new(width: f64, height: f64) -> Result<Self, String> {
        super::fit(width, height, 128)?;
        Ok(Self { page: PageText::default(), width, height, utf16: 0, pending_paragraphs: 0,
            word: String::new(), bounds: None, word_rtl: None, mixed_direction: false,
            word_utf16: 0, word_glyphs: Vec::new(), glyph_groups: Vec::new(),
            glyphs_full: false, full: false })
    }
    fn partial(&mut self) { self.page.complete = false; }
    fn append(&mut self, text: &str, boxes: usize) -> Option<u32> {
        if self.full { return None; }
        let separator = self.pending_paragraphs;
        let bytes = self.page.text.len() + separator + text.len();
        let words = self.page.boxes.len() + boxes;
        if bytes > TEXT_LIMIT || words > BOX_LIMIT
            || HEADER_BYTES + bytes + words * BOX_BYTES > WIRE_LIMIT {
            self.full = true; self.partial(); return None;
        }
        // Fine geometry is optional: later canonical text and word bounds retain priority.
        // Retire only the optional tail, never text/word data or the completeness flag.
        while words + self.page.glyphs.len() > BOX_LIMIT
            || HEADER_BYTES + bytes + (words + self.page.glyphs.len()) * BOX_BYTES > WIRE_LIMIT {
            let start = self.glyph_groups.pop().unwrap_or(0);
            self.page.glyphs.truncate(start);
            self.glyphs_full = true;
        }
        for _ in 0..separator { self.page.text.push('\n'); }
        self.utf16 += separator as u32;
        self.pending_paragraphs = 0;
        let start = self.utf16;
        self.utf16 += text.encode_utf16().count() as u32;
        self.page.text.push_str(text);
        Some(start)
    }
    fn normalized_bounds(&self, r: Rect) -> Option<[f32; 4]> {
        if ![r.x0, r.y0, r.x1, r.y1].iter().all(|n| n.is_finite()) { return None; }
        let clipped = Rect::new(r.x0.max(0.0), r.y0.max(0.0), r.x1.min(self.width), r.y1.min(self.height));
        if clipped.width() <= 0.0 || clipped.height() <= 0.0 { return None; }
        let bounds = [
            (clipped.x0 / self.width) as f32, (clipped.y0 / self.height) as f32,
            (clipped.x1 / self.width) as f32, (clipped.y1 / self.height) as f32,
        ];
        (bounds[2] > bounds[0] && bounds[3] > bounds[1]).then_some(bounds)
    }
    fn glyph_room(&self, additional: usize) -> bool {
        let count = self.page.boxes.len() + self.page.glyphs.len() + additional;
        count <= BOX_LIMIT && HEADER_BYTES + self.page.text.len() + count * BOX_BYTES <= WIRE_LIMIT
    }
    fn push_glyph(&mut self, glyph: TextBox) {
        if self.glyphs_full { return; }
        if !self.glyph_room(1) { self.glyphs_full = true; return; }
        self.glyph_groups.push(self.page.glyphs.len());
        self.page.glyphs.push(glyph);
    }
    fn flush(&mut self) {
        let resolved_rtl = if self.mixed_direction { None } else { self.word_rtl };
        self.word_rtl = None; self.mixed_direction = false; self.word_utf16 = 0;
        if self.word.is_empty() { self.bounds = None; return; }
        let mut glyphs = std::mem::take(&mut self.word_glyphs);
        let mut word = std::mem::take(&mut self.word);
        let Some(r) = self.bounds.take() else { self.partial(); return; };
        let Some(bounds) = self.normalized_bounds(r) else { self.partial(); return; };
        if r.x0 < 0.0 || r.y0 < 0.0 || r.x1 > self.width || r.y1 > self.height { self.partial(); }
        let start = self.append(&word, 1);
        word.clear();
        self.word = word;
        let Some(start) = start else { return; };
        self.page.boxes.push(TextBox { start, end: self.utf16, bounds, resolved_rtl });
        // Admit a word's optional records together. A capacity cut cannot leave a
        // misleading half-word at the end of the fine metadata prefix.
        if !glyphs.is_empty() && !self.glyphs_full {
            if self.glyph_room(glyphs.len()) {
                self.glyph_groups.push(self.page.glyphs.len());
                for mut glyph in glyphs.drain(..) {
                    glyph.start += start; glyph.end += start;
                    self.page.glyphs.push(glyph);
                }
            } else { self.glyphs_full = true; }
        }
        glyphs.clear();
        self.word_glyphs = glyphs;
    }
    fn part(&mut self, text: &str, rect: Rect) { self.part_with_direction(text, rect, None); }
    fn part_with_direction(&mut self, text: &str, rect: Rect, rtl: Option<bool>) {
        self.part_with_glyph(text, rect, rtl, Some(rect));
    }
    fn part_with_glyph(&mut self, text: &str, rect: Rect, rtl: Option<bool>, glyph_rect: Option<Rect>) {
        if self.full { return; }
        if text.chars().all(|ch| ch.is_whitespace() || bidi_control(ch)) {
            self.flush();
            // Keep source-only controls/breaks, while actual space/tab advances can be selected.
            let Some(start) = self.append(text, 0) else { return; };
            if !self.glyphs_full && !text.is_empty() && text.chars().any(char::is_whitespace)
                && let Some(bounds) = glyph_rect.and_then(|r| self.normalized_bounds(r)) {
                self.push_glyph(TextBox { start, end: self.utf16, bounds, resolved_rtl: rtl });
            }
            return;
        }
        if self.page.text.len() + self.word.len() + text.len() + 1 > TEXT_LIMIT {
            self.flush(); self.full = true; self.partial(); return;
        }
        if !text.is_empty() {
            if rtl.is_none() || self.word_rtl.is_some_and(|previous| Some(previous) != rtl) {
                self.mixed_direction = true;
            }
            if self.word_rtl.is_none() { self.word_rtl = rtl; }
            let end = self.word_utf16 + text.encode_utf16().count() as u32;
            if !self.glyphs_full && let Some(bounds) = glyph_rect.and_then(|r| self.normalized_bounds(r)) {
                // Bound pending clusters too; one long word must not grow an unbounded side list.
                let count = self.page.boxes.len() + 1 + self.page.glyphs.len() + self.word_glyphs.len() + 1;
                let bytes = self.page.text.len() + self.word.len() + text.len() + self.pending_paragraphs;
                if count <= BOX_LIMIT && HEADER_BYTES + bytes + count * BOX_BYTES <= WIRE_LIMIT {
                    self.word_glyphs.push(TextBox { start: self.word_utf16, end, bounds, resolved_rtl: rtl });
                } else { self.glyphs_full = true; }
            }
            self.word_utf16 = end;
        }
        self.word.push_str(text);
        self.bounds = Some(self.bounds.map_or(rect, |r| r.union(rect)));
    }
    fn paragraph_end(&mut self) { self.flush(); self.pending_paragraphs += 1; }
    fn finish(mut self) -> PageText {
        self.flush();
        // Paragraphs are joined with newlines. Only the final terminator is synthetic;
        // earlier pending terminators belong to authored empty trailing paragraphs.
        if self.pending_paragraphs > 1 {
            self.pending_paragraphs -= 1;
            let _ = self.append("", 0);
        }
        self.page
    }
}

trait Sink {
    fn needs_clusters(&self) -> bool { false }
    fn full(&self) -> bool;
    fn partial(&mut self);
    fn append(&mut self, text: &str, boxes: usize) -> Option<u32>;
    fn flush(&mut self);
    fn paragraph_end(&mut self);
    fn omitted_text(&mut self) { self.flush(); self.partial(); }
    fn cluster_boundary(&mut self) {}
    fn part_with_glyph(&mut self, text: &str, rect: Rect, rtl: Option<bool>, glyph: Option<Rect>);
    fn part(&mut self, text: &str, rect: Rect) { self.part_with_glyph(text, rect, None, Some(rect)); }
}
impl Sink for Collector {
    fn part(&mut self, text: &str, rect: Rect) { Collector::part(self, text, rect); }
    fn full(&self) -> bool { self.full }
    fn partial(&mut self) { Collector::partial(self); }
    fn append(&mut self, text: &str, boxes: usize) -> Option<u32> { Collector::append(self, text, boxes) }
    fn flush(&mut self) { Collector::flush(self); }
    fn paragraph_end(&mut self) { Collector::paragraph_end(self); }
    fn part_with_glyph(&mut self, text: &str, rect: Rect, rtl: Option<bool>, glyph: Option<Rect>) {
        Collector::part_with_glyph(self, text, rect, rtl, glyph);
    }
}
mod context;
pub use context::{SelectionContext, word_context, slide_context, context_wire};

// Shared with hanging initials; inputs are the display list's local glyph origin
// and baseline. The caller decides whether raw monochrome outlines describe the ink.
fn word_ink_bounds(st: &wordcraft_layout::para::StyleRun, g: &wordcraft_layout::para::Glyph,
    origin: f32, baseline: f32, ink: Rect) -> Rect {
    let skew = if st.synth_italic { Affine::new([1.0, 0.0, -0.21, 1.0, 0.0, 0.0]) }
        else { Affine::IDENTITY };
    let scale = Affine::scale_non_uniform(f64::from(st.rc.scale / 100.0), 1.0) * skew
        * Affine::scale(f64::from(st.size) / st.face.upem.max(1.0));
    let ink = if st.synth_bold { ink.inflate(st.face.upem * 0.015, st.face.upem * 0.015) } else { ink };
    let transform = Affine::translate((f64::from(origin + g.dx),
        f64::from(baseline - st.shift - g.dy))) * scale;
    transform.transform_rect_bbox(ink)
}

// Only entered for an own-glyph, zero-advance continuation of an authored
// grapheme. Positive-advance text keeps its existing allocation-free path.
fn word_mark_ink(graphemes: &mut std::iter::Peekable<unicode_segmentation::GraphemeIndices<'_>>,
    para: &wordcraft_layout::para::ParaLayout, c: &wordcraft_layout::para::Cluster,
    origin: f32, baseline: f32, check: &mut impl FnMut() -> Result<(), String>) -> Result<Option<Rect>, String> {
    // Advance monotonically: many separately styled marks in one grapheme must
    // not repeatedly scan the rest of that grapheme.
    let mut skipped = 0;
    while graphemes.peek().is_some_and(|(start, text)| *start + text.len() <= c.start) {
        if skipped % 128 == 0 { check()?; }
        skipped += 1;
        graphemes.next();
    }
    if graphemes.peek().is_none_or(|(start, text)| *start >= c.start || c.end > *start + text.len()) {
        return Ok(None);
    }
    let (Some(st), Some(glyphs)) = (para.styles.get(c.style as usize),
        para.glyphs.get(c.g0 as usize..c.g1 as usize)) else { return Ok(None) };
    let rc = &st.rc;
    // Effects, revisions, color glyphs and synthetic-bold strokes need their own
    // ink model. Missing/invalid outlines must still make this page partial.
    if glyphs.is_empty() || st.synth_bold || st.face.has_color_glyphs()
        || !st.size.is_finite() || st.size <= 0.0 || !rc.scale.is_finite() || rc.scale <= 0.0
        || rc.ins.is_some() || rc.del.is_some() || rc.text_effects.is_some()
        || rc.outline || rc.shadow || rc.emboss || rc.engrave {
        return Ok(None);
    }
    let mut bounds: Option<Rect> = None;
    for (index, g) in glyphs.iter().enumerate() {
        if index % 128 == 0 { check()?; }
        if g.gid == 0 { return Ok(None); }
        let outline = wordcraft_fonts::FontDb::global().outline(&st.face, g.gid);
        if outline.elements().is_empty() { return Ok(None); }
        let rect = word_ink_bounds(st, g, origin, baseline, outline.bounding_box());
        if ![rect.x0, rect.y0, rect.x1, rect.y1].iter().all(|n| n.is_finite())
            || rect.width() <= 0.0 || rect.height() <= 0.0 { return Ok(None); }
        bounds = Some(bounds.map_or(rect, |previous| previous.union(rect)));
    }
    Ok(bounds)
}

// PAGE and NUMPAGES are one authored object, but their final layout supplies one
// source range per painted digit. Validate the entire field before publishing it.
fn word_page_digits(para: &wordcraft_layout::para::ParaLayout, k: usize, origin: f32,
    baseline: f32, check: &mut impl FnMut() -> Result<(), String>) -> Option<Result<Vec<(char, Rect)>, String>> {
    let c = para.clusters.get(k)?;
    let i = para.shown.binary_search_by_key(&k, |entry| entry.0).ok()?;
    let (_, shown, ranges) = para.shown.get(i)?;
    let glyphs = para.glyphs.get(c.g0 as usize..c.g1 as usize)?;
    let st = para.styles.get(c.style as usize)?;
    let rc = &st.rc;
    if shown.is_empty() || shown.len() > 10 || !shown.bytes().all(|b| b.is_ascii_digit())
        || para.atomic_runs.contains_key(&c.g0) || st.synth_bold
        || ranges.len() != shown.len() || glyphs.len() != ranges.len() || rc.hidden
        || rc.ins.is_some() || rc.del.is_some() || rc.text_effects.is_some()
        || rc.outline || rc.shadow || rc.emboss || rc.engrave || st.face.has_color_glyphs()
        || !st.size.is_finite() || st.size <= 0.0 || !rc.scale.is_finite() || rc.scale <= 0.0 {
        return None;
    }
    let mut digits = Vec::with_capacity(shown.len());
    let mut prior: Option<(f32, f64)> = None;
    for (n, ((digit, range), glyph)) in shown.chars().zip(ranges).zip(glyphs).enumerate() {
        if let Err(error) = check() { return Some(Err(error)); }
        if range != &(n..n + 1) || glyph.gid == 0 || st.face.glyph_for(digit) != glyph.gid { return None; }
        let outline = st.face.glyph_outline_capped(glyph.gid, 4096)?;
        if outline.elements().is_empty() { return None; }
        let ink = word_ink_bounds(st, glyph, origin, baseline, outline.bounding_box());
        if ![ink.x0, ink.y0, ink.x1, ink.y1].iter().all(|v| v.is_finite())
            || ink.width() <= 0.0 || ink.height() <= 0.0 { return None; }
        // The outer object can sit in an RTL line. Only assign local LTR carets if
        // its logical digit ranges advance through distinct painted positions.
        if prior.is_some_and(|(pen, right)| glyph.dx <= pen || ink.x0 <= right) { return None; }
        prior = Some((glyph.dx, ink.x1));
        digits.push((digit, ink));
    }
    Some(Ok(digits))
}

// Hanging initials have zero flow advance. Keep their existing outline and
// partial-result rules while sharing the rasterizer's glyph transform.
fn word_drop_cap(para: &wordcraft_layout::para::ParaLayout, x: f32, y: f32,
    check: &mut impl FnMut() -> Result<(), String>) -> Result<Vec<Option<Rect>>, String> {
    let Some((count, _, _)) = para.drop_cap else { return Ok(Vec::new()) };
    let Some(line) = para.lines.first() else { return Ok(Vec::new()) };
    let Some(clusters) = para.clusters.get(..count) else { return Ok(Vec::new()) };
    let mut bounds = Vec::with_capacity(clusters.len());
    let mut visited = 0;
    for (k, c) in clusters.iter().enumerate() {
        let mut cluster_bounds: Option<Rect> = None;
        let (Some(st), Some(origin), Some(glyphs)) = (para.styles.get(c.style as usize),
            line.cl_left(k), para.glyphs.get(c.g0 as usize..c.g1 as usize)) else { return Ok(Vec::new()) };
        for g in glyphs {
            if visited % 128 == 0 { check()?; }
            visited += 1;
            let outline = wordcraft_fonts::FontDb::global().outline(&st.face, g.gid);
            if outline.elements().is_empty() { continue; }
            let rect = word_ink_bounds(st, g, x + origin, y + line.baseline - line.top,
                outline.bounding_box());
            if ![rect.x0, rect.y0, rect.x1, rect.y1].iter().all(|n| n.is_finite()) { return Ok(Vec::new()); }
            if rect.width() > 0.0 && rect.height() > 0.0 {
                cluster_bounds = Some(cluster_bounds.map_or(rect, |previous| previous.union(rect)));
            }
        }
        bounds.push(cluster_bounds);
    }
    // No outline means no measured ink: keep the existing truthful partial result.
    Ok(bounds)
}

/// Includes body/table paragraphs, headers, footers and laid-out note stories.
pub fn word(doc: &wordcraft_doc::Document, page: &wordcraft_layout::Page,
    check: &mut impl FnMut() -> Result<(), String>) -> Result<PageText, String> {
    let mut out = Collector::new(page.w as f64, page.h as f64)?;
    let mut checkpoint: &mut dyn FnMut() -> Result<(), String> = check;
    visit_word(doc, page, &mut out, &mut checkpoint)?;
    Ok(out.finish())
}
// The wire exposes axis-aligned rectangles. Keep transformed ink/cell clipping exact,
// but mark nonhorizontal carets partial rather than claiming oriented hit geometry.
#[derive(Clone)]
struct WordClip {
    polygon: [[f64; 2]; 4],
    bounds: Rect,
    axis_aligned: bool,
}
fn word_point(m: Affine, p: [f64; 2]) -> [f64; 2] {
    let [a, b, c, d, e, f] = m.as_coeffs();
    [a * p[0] + c * p[1] + e, b * p[0] + d * p[1] + f]
}
fn word_corners(rect: Rect, m: Affine) -> [[f64; 2]; 4] {
    [
        [rect.x0, rect.y0],
        [rect.x1, rect.y0],
        [rect.x1, rect.y1],
        [rect.x0, rect.y1],
    ]
    .map(|p| word_point(m, p))
}
fn word_rectilinear(m: Affine) -> bool {
    let [a, b, c, d, _, _] = m.as_coeffs();
    // Spin is computed in f32: quarter turns carry a small sin/cos residual.
    (b.abs() < 1e-6 && c.abs() < 1e-6) || (a.abs() < 1e-6 && d.abs() < 1e-6)
}
impl WordClip {
    fn new(rect: Rect, transform: Affine) -> Self {
        Self {
            polygon: word_corners(rect, transform),
            bounds: transform.transform_rect_bbox(rect),
            axis_aligned: word_rectilinear(transform),
        }
    }
}
fn word_cross(a: [f64; 2], b: [f64; 2], p: [f64; 2]) -> f64 {
    (b[0] - a[0]) * (p[1] - a[1]) - (b[1] - a[1]) * (p[0] - a[0])
}
fn word_mapped_rect(rect: Rect, transform: Affine, clips: &[WordClip]) -> (Option<Rect>, bool) {
    if rect.width() <= 0.0 || rect.height() <= 0.0 {
        return (None, false);
    }
    if clips.iter().any(|c| {
        c.polygon.iter().flatten().any(|n| !n.is_finite())
            || c.bounds.width() <= 0.0
            || c.bounds.height() <= 0.0
    }) {
        return (None, true);
    }
    let bounds = transform.transform_rect_bbox(rect);
    if ![bounds.x0, bounds.y0, bounds.x1, bounds.y1]
        .into_iter()
        .all(f64::is_finite)
    {
        return (None, true);
    }
    if word_rectilinear(transform) && clips.iter().all(|c| c.axis_aligned) {
        let clipped = clips.iter().fold(bounds, |r, c| r.intersect(c.bounds));
        return (
            (clipped.width() > 0.0 && clipped.height() > 0.0).then_some(clipped),
            clipped != bounds,
        );
    }
    // Rare rotated frames need polygon clipping; intersecting bounding boxes would
    // expose invisible corners. Ordinary horizontal text takes the allocation-free path.
    let mut polygon = word_corners(rect, transform).to_vec();
    let mut changed = false;
    for clip in clips {
        let winding = word_cross(clip.polygon[0], clip.polygon[1], clip.polygon[2]).signum();
        if winding == 0.0 {
            return (None, true);
        }
        for edge in 0..4 {
            if polygon.is_empty() {
                return (None, true);
            }
            let a = clip.polygon[edge];
            let b = clip.polygon[(edge + 1) % 4];
            let mut result = Vec::with_capacity(polygon.len() + 1);
            let mut previous = *polygon.last().unwrap();
            let mut previous_distance = winding * word_cross(a, b, previous);
            for current in polygon {
                let distance = winding * word_cross(a, b, current);
                if (distance >= 0.0) != (previous_distance >= 0.0) {
                    let t = previous_distance / (previous_distance - distance);
                    result.push([
                        previous[0] + t * (current[0] - previous[0]),
                        previous[1] + t * (current[1] - previous[1]),
                    ]);
                }
                if distance >= 0.0 {
                    result.push(current);
                } else {
                    changed = true;
                }
                previous = current;
                previous_distance = distance;
            }
            polygon = result;
        }
    }
    let Some(first) = polygon.first() else {
        return (None, true);
    };
    let bounds =
        polygon
            .iter()
            .skip(1)
            .fold(Rect::new(first[0], first[1], first[0], first[1]), |r, p| {
                Rect::new(
                    r.x0.min(p[0]),
                    r.y0.min(p[1]),
                    r.x1.max(p[0]),
                    r.y1.max(p[1]),
                )
            });
    (
        (bounds.width() > 0.0 && bounds.height() > 0.0).then_some(bounds),
        changed,
    )
}
struct WordSink<'a, S> {
    sink: &'a mut S,
    transform: Affine,
    clips: &'a [WordClip],
}
impl<S: Sink> Sink for WordSink<'_, S> {
    fn needs_clusters(&self) -> bool {
        self.sink.needs_clusters()
    }
    fn full(&self) -> bool {
        self.sink.full()
    }
    fn partial(&mut self) {
        self.sink.partial();
    }
    fn append(&mut self, text: &str, boxes: usize) -> Option<u32> {
        self.sink.append(text, boxes)
    }
    fn flush(&mut self) {
        self.sink.flush();
    }
    fn paragraph_end(&mut self) {
        self.sink.paragraph_end();
    }
    fn cluster_boundary(&mut self) {
        self.sink.cluster_boundary();
    }
    fn part_with_glyph(&mut self, text: &str, rect: Rect, rtl: Option<bool>, glyph: Option<Rect>) {
        let _ = self.part_text(text, rect, rtl, glyph, None);
    }
}
impl<S: Sink> WordSink<'_, S> {
    fn part_text(&mut self, text: &str, rect: Rect, rtl: Option<bool>, glyph: Option<Rect>,
        picture_gap: Option<Rect>) -> Option<Rect> {
        let (mapped, cut) = word_mapped_rect(rect, self.transform, self.clips);
        let (fine, fine_cut) = glyph.map_or((None, false), |r| {
            word_mapped_rect(r, self.transform, self.clips)
        });
        if cut || fine_cut {
            self.sink.partial();
        }
        if mapped.is_none() && !text.chars().all(char::is_whitespace) {
            self.sink.flush();
            self.sink.partial();
            return None;
        }
        if let Some(paper) = picture_gap
            && mapped.is_some_and(|bounds| bounds.intersect(paper).area() > 0.0)
        {
            // The picture separates the words in plain-text Copy and owns no text bounds.
            let _ = self.sink.append(" ", 0);
        }
        let [a, b, c, _, _, _] = self.transform.as_coeffs();
        let rtl = if b.abs() < 1e-6 && c.abs() < 1e-6 {
            rtl.map(|rtl| rtl ^ (a < 0.0))
        } else {
            None
        };
        self.sink
            .part_with_glyph(text, mapped.unwrap_or(Rect::ZERO), rtl, fine);
        mapped
    }
}
struct WordVisitState<'a> {
    paper: Rect,
    visited: usize,
    wrapped_paragraph: Option<(wordcraft_doc::StoryRef, &'a wordcraft_doc::Path)>,
}
fn word_layout_rect(r: wordcraft_geom::Rect) -> Rect {
    Rect::new(
        f64::from(r.x),
        f64::from(r.y),
        f64::from(r.x + r.w),
        f64::from(r.y + r.h),
    )
}
fn visit_word(
    doc: &wordcraft_doc::Document,
    page: &wordcraft_layout::Page,
    out: &mut impl Sink,
    check: &mut impl FnMut() -> Result<(), String>,
) -> Result<(), String> {
    let mut state = WordVisitState {
        paper: Rect::new(0.0, 0.0, f64::from(page.w), f64::from(page.h)),
        visited: 0,
        wrapped_paragraph: None,
    };
    for items in [&page.header, &page.items, &page.footer] {
        visit_word_items(doc, items, out, check, &mut state, Affine::IDENTITY, &[], 0)?;
    }
    Ok(())
}
fn visit_word_items<'a>(
    doc: &wordcraft_doc::Document,
    items: &'a [wordcraft_layout::Placed],
    out: &mut impl Sink,
    check: &mut impl FnMut() -> Result<(), String>,
    state: &mut WordVisitState<'a>,
    parent: Affine,
    clips: &[WordClip],
    depth: usize,
) -> Result<(), String> {
    use unicode_segmentation::UnicodeSegmentation;
    use wordcraft_layout::Placed;
    if depth > 32 {
        out.partial();
        return Ok(());
    }
    let mut cells: Vec<(wordcraft_doc::StoryRef, Vec<u32>, wordcraft_geom::Rect)> = Vec::new();
    // Preserve first-seen prefix precedence, matching display::clipped_cells.
    // Borrow table paths so combining a long merged row run stays linear.
    let mut cell_indices: std::collections::HashMap<(wordcraft_doc::StoryRef, &[u32], u32, u32), usize> =
        std::collections::HashMap::new();
    let mut warped = std::collections::HashSet::new();
    // stories_display applies these sibling metadata passes only at story roots.
    // Nested canvas items are rendered by item_in directly.
    if depth == 0 {
        for (i, item) in items.iter().enumerate() {
            if i % 128 == 0 {
                check()?;
            }
            match item {
                Placed::Cell {
                    rect,
                    table,
                    row,
                    cell,
                    merged_owner,
                    story,
                    clip: true,
                    ..
                } => {
                    let (row, cell) = merged_owner.unwrap_or((*row, *cell));
                    let (Ok(row), Ok(cell)) = (u32::try_from(row), u32::try_from(cell)) else {
                        out.partial();
                        continue;
                    };
                    let key = (*story, table.0.as_slice(), row, cell);
                    if let Some(&index) = cell_indices.get(&key) {
                        let (_, _, area) = &mut cells[index];
                        *area = area.union(rect);
                    } else {
                        let mut prefix = table.0.clone();
                        prefix.extend([row, cell]);
                        cell_indices.insert(key, cells.len());
                        cells.push((*story, prefix, *rect));
                    }
                }
                Placed::Object {
                    story,
                    path,
                    off,
                    text_box: Some(id),
                    ..
                } => {
                    if let Some(wordcraft_doc::InlineObject::Shape { extra, .. }) =
                        doc.para(*story, path).and_then(|p| p.object_at(*off))
                        && extra.warp.as_ref().is_some_and(|w| !w.is_plain())
                    {
                        warped.insert(*id);
                    }
                }
                _ => {}
            }
        }
    }
    let mut wrapped_tail = (None, None);
    for (i, item) in items.iter().enumerate() {
        if i % 128 == 0 {
            check()?;
        }
        if let Placed::Lines { para, .. } = item {
            crate::check_word_shaping(para.shaping_errors)?;
        }
        if out.full() {
            return Ok(());
        }
        if let Placed::Clip { rect, spin, items } = item {
            wrapped_tail = (None, None);
            let transform = parent
                * Affine::new(
                    spin.matrix(rect.x + rect.w / 2.0, rect.y + rect.h / 2.0)
                        .map(f64::from),
                );
            if !spin.deg.is_finite() || !transform.as_coeffs().iter().all(|v| v.is_finite()) {
                out.partial();
                continue;
            }
            let mut nested = clips.to_vec();
            nested.push(WordClip::new(word_layout_rect(*rect), transform));
            visit_word_items(doc, items, out, check, state, transform, &nested, depth + 1)?;
            continue;
        }
        let Placed::Lines {
            story,
            path,
            para,
            l0,
            l1,
            x,
            y,
            turn,
        } = item
        else {
            continue;
        };
        let previous_tail = std::mem::take(&mut wrapped_tail);
        let cell = cells
            .iter()
            .find(|(s, p, _)| s == story && path.0.starts_with(p))
            .map(|(_, _, r)| *r);
        // The renderer applies cell clipping before its WordArt branch. Bent
        // outlines otherwise have no faithful linear-cluster receipt yet.
        if cell.is_none()
            && matches!(story,wordcraft_doc::StoryRef::Part(id) if warped.contains(id))
        {
            out.flush();
            out.partial();
            state.wrapped_paragraph = None;
            continue;
        }
        let transform = parent
            * Affine::new(
                wordcraft_layout::display::Draw::turn_matrix(*turn, *x, *y).map(f64::from),
            );
        if !transform.as_coeffs().iter().all(|v| v.is_finite()) {
            out.partial();
            continue;
        }
        let coeff = transform.as_coeffs();
        if coeff[1].abs() >= 1e-6 || coeff[2].abs() >= 1e-6 {
            out.partial();
        }
        let mut line_clips;
        let active_clips = if let Some(cell) = cell {
            line_clips = clips.to_vec();
            line_clips.push(WordClip::new(word_layout_rect(cell), parent));
            &line_clips
        } else {
            clips
        };
        let mut mapped = WordSink {
            sink: &mut *out,
            transform,
            clips: active_clips,
        };
        let out = &mut mapped;
        let Some(source) = doc.para(*story, path) else { out.partial(); continue; };
        // Shaping may split one authored grapheme at a style/font boundary. Use
        // the complete source paragraph; ligature owners also join distinct graphemes.
        let mut graphemes = out.needs_clusters().then(|| source.text.grapheme_indices(true).peekable());
        let mut objects = source.text.match_indices(wordcraft_doc::para::OBJ).enumerate().peekable();
        let mut ink_graphemes = source.text.grapheme_indices(true).peekable();
        let Some(first) = para.lines.get(*l0) else { out.partial(); continue; };
        // Sibling fragments of the same soft-wrapped paragraph can share the inline
        // picture boundary. A different paragraph still needs its own separator.
        let (mut text_end, mut picture_end) = match state.wrapped_paragraph.take() {
            Some((previous_story, previous_path)) if previous_story == *story && previous_path == path => previous_tail,
            Some(_) => {
                out.paragraph_end();
                (None, None)
            }
            None => (None, None),
        };
        let drop_glyphs = if *l0 == 0 { word_drop_cap(para, 0.0, 0.0, check)? } else { Vec::new() };
        let drop_bounds = drop_glyphs.iter().copied().flatten().reduce(|a, b| a.union(b));
        let dropped = para.drop_cap.map_or(0, |d| d.0);
        for li in *l0..*l1 {
            check()?;
            let Some(line) = para.lines.get(li) else { out.partial(); continue; };
            let Some(count) = line.c1.checked_sub(line.c0) else { out.partial(); continue; };
            if line.xs.len() != count.saturating_add(1) || para.clusters.get(line.c0..line.c1).is_none()
                || (!line.vis.is_empty() && line.vis.len() != count) {
                out.partial(); continue;
            }
            let top = f64::from(line.top - first.top);
            let bottom = top + f64::from(line.height);
            if li == para.label_line() && let Some(label) = &para.label {
                // The list label has its own measured advance; never divide it into estimated glyphs.
                out.part(&label.text, Rect::new(f64::from(label.x), top,
                    f64::from(label.x + label.width), bottom));
                out.flush();
                let _ = out.append(" ", 0); // Generated list-label separator, not an estimated glyph box.
            }
            // Source end, style, glyph end and measured bounds of the current
            // shaping cluster. Ligature continuations own no additional glyphs.
            let mut glyph_owner: Option<(usize, u32, u32, Rect)> = None;
            for k in line.c0..line.c1 {
                state.visited += 1;
                if state.visited % 128 == 0 { check()?; }
                if out.full() { return Ok(()); }
                let Some(c) = para.clusters.get(k) else { glyph_owner = None; out.partial(); continue; };
                let after_picture = picture_end.take() == Some(c.start);
                let previous_text = text_end.take();
                if let Some(graphemes) = graphemes.as_mut() {
                    while graphemes.peek().is_some_and(|(start, _)| *start < c.start) { graphemes.next(); }
                    if graphemes.peek().is_some_and(|(start, _)| *start == c.start) { out.cluster_boundary(); }
                }
                match c.kind {
                    ClKind::Text | ClKind::Space | ClKind::Tab => {
                        let Some(text) = source.text.get(c.start..c.end) else { glyph_owner = None; out.partial(); continue; };
                        if text.contains(wordcraft_doc::para::OBJ) {
                            glyph_owner = None;
                            while objects.peek().is_some_and(|(_, (at, _))| *at < c.start) {
                                if objects.next().is_some_and(|(n, _)| n % 128 == 0) { check()?; }
                            }
                            let field = objects.peek().filter(|(_, (at, marker))| *at == c.start && *marker == text)
                                .and_then(|(index, _)| source.objects.get(*index));
                            let fully_visible = |rect| {
                                let (mapped, cut) = word_mapped_rect(rect, transform, active_clips);
                                !cut && mapped.is_some_and(|r| r.width() > 0.0 && r.height() > 0.0
                                    && r.intersect(state.paper) == r)
                            };
                            if let Some(wordcraft_doc::InlineObject::Field { instr, code: false, .. }) = field
                                && matches!(c.kind, ClKind::Text) && k >= dropped
                                && ["PAGE", "NUMPAGES"].iter().any(|name| instr.trim().eq_ignore_ascii_case(name))
                                && let Some(origin) = line.cl_left(k)
                                && let Some(digits) = word_page_digits(para, k, origin, line.baseline - first.top, check).transpose()?
                                && digits.iter().all(|(_, ink)| fully_visible(*ink)) {
                                let [xx, xy, yx, yy, _, _] = transform.as_coeffs();
                                let ordinary_line = xy == 0.0 && yx == 0.0 && xx > 0.0 && yy > 0.0
                                    && para.styles[c.style as usize].shift == 0.0
                                    && para.glyphs[c.g0 as usize..c.g1 as usize].iter().all(|g| g.dy == 0.0);
                                for (digit, ink) in digits {
                                    let band = Rect::new(ink.x0, top, ink.x1, bottom);
                                    let bounds = if ordinary_line && top <= ink.y0 && ink.y1 <= bottom
                                        && fully_visible(band) { band } else { ink };
                                    out.cluster_boundary();
                                    out.part_with_glyph(digit.encode_utf8(&mut [0; 4]), bounds, Some(false), Some(bounds));
                                }
                            } else { out.flush(); out.partial(); }
                            continue;
                        }
                        if !text.is_empty() && text.chars().all(bidi_control) {
                            glyph_owner = None; out.flush();
                            let _ = out.append(text, 0);
                            continue;
                        }
                        // Logical source order is independent of reordered physical glyph groups.
                        let (Some(left), Some(right)) = (line.cl_left(k), line.cl_right(k)) else {
                            glyph_owner = None; out.flush(); out.partial(); continue;
                        };
                        if !left.is_finite() || !right.is_finite() || right < left {
                            glyph_owner = None; out.flush(); out.partial(); continue;
                        }
                        let whitespace = text.chars().all(char::is_whitespace);
                        let initial = (k < dropped).then_some(drop_bounds).flatten();
                        let mut rect = initial.unwrap_or_else(|| Rect::new(f64::from(left), top, f64::from(right), bottom));
                        if initial.is_none() && right <= left && !whitespace {
                            // WordCraft assigns a ligature's glyphs and advance to its
                            // first grapheme. Reuse those measured bounds only for an
                            // adjacent, same-style grapheme with an empty glyph range.
                            let owner = glyph_owner.filter(|(end, style, glyph_end, _)|
                                *end == c.start && *style == c.style && *glyph_end == c.g0);
                            if right == left && c.kind == ClKind::Text && c.adv == 0.0
                                && c.g0 == c.g1 && let Some((_, _, _, bounds)) = owner {
                                rect = bounds;
                                glyph_owner = Some((c.end, c.style, c.g1, bounds));
                            } else if right == left && c.kind == ClKind::Text && c.adv == 0.0 && c.g0 < c.g1
                                && let Some(bounds) = word_mark_ink(&mut ink_graphemes, para, c, left,
                                    line.baseline - first.top, check)? {
                                rect = bounds;
                                // This mark owns ink, not the base's caret span. Do not
                                // let a later empty ligature borrow only the mark's box.
                                glyph_owner = None;
                            } else {
                                glyph_owner = None; out.flush(); out.partial(); continue;
                            }
                        } else {
                            glyph_owner = if !whitespace && c.kind == ClKind::Text
                                && c.g0 < c.g1 && para.glyphs.get(c.g0 as usize..c.g1 as usize).is_some() {
                                Some((c.end, c.style, c.g1, rect))
                            } else { None };
                        }
                        let glyph_rect = if k < dropped { drop_glyphs.get(k).copied().flatten() } else { Some(rect) };
                        let bounds = out.part_text(text, rect, Some(line.cl_rtl(k)), glyph_rect,
                            (after_picture && !whitespace).then_some(state.paper));
                        if !whitespace { text_end = bounds.map(|bounds| (c.end, bounds)); }
                    }
                    ClKind::Object(index) if c.adv > 0.0
                        && matches!(source.objects.get(index), Some(wordcraft_doc::InlineObject::Image { .. })) => {
                        glyph_owner = None;
                        out.flush();
                        if after_picture || previous_text.is_some_and(|(end, bounds)|
                            end == c.start && bounds.intersect(state.paper).area() > 0.0) {
                            picture_end = Some(c.end);
                        }
                    }
                    // Authored breaks are source characters, including leading/repeated ones.
                    // They have no ink box and must not collapse into a paragraph separator.
                    ClKind::LineBreak => { glyph_owner = None; out.part("\n", Rect::ZERO); }
                    ClKind::Marker => { glyph_owner = None; }
                    _ => { glyph_owner = None; out.flush(); },
                }
            }
            if matches!(line.end, wordcraft_layout::para::LineEnd::Wrap | wordcraft_layout::para::LineEnd::LineBreak) {
                out.flush();
            } else { out.paragraph_end(); }
            state.wrapped_paragraph = (line.end == wordcraft_layout::para::LineEnd::Wrap).then_some((*story, path));
            if li + 1 == *l1 && state.wrapped_paragraph.is_some() {
                wrapped_tail = (text_end, picture_end);
            }
        }
    }
    Ok(())
}

// Chart decorations cover only part of a chart. Ink and opaque shapes can also be unmodelled.
fn omitted(shapes: &[Shape], depth: usize) -> bool {
    if depth > 32 { return true; }
    shapes.iter().filter(|s| !s.hidden).any(|s| match &s.kind {
        ShapeKind::Group { children, .. } => omitted(children, depth + 1),
        ShapeKind::Chart(_) | ShapeKind::Ink { .. } | ShapeKind::Opaque { .. } => true,
        _ => false,
    })
}

// The layout producer emits contiguous paragraph line ranges and preserves their
// order when distributing columns. Reject malformed/overlapping ranges explicitly.
fn paragraph_lines<'a, T>(lines: &'a [T], ranges: &[(usize, usize)], para: usize,
    next: &mut usize) -> Option<&'a [T]> {
    let &(start, count) = ranges.get(para)?;
    if start != *next { return None; }
    let end = start.checked_add(count)?;
    let lines = lines.get(start..end)?;
    *next = end;
    Some(lines)
}

pub fn slide(pres: &Presentation, index: usize,
    check: &mut impl FnMut() -> Result<(), String>) -> Result<PageText, String> {
    let mut out = Collector::new(pres.slide_size.width, pres.slide_size.height)?;
    let placed = deckcraft_render::place_slide_text(pres, index, check)?;
    visit_slide(pres, index, &placed, &mut out, check)?;
    Ok(out.finish())
}
fn visit_slide(pres: &Presentation, index: usize, placed: &deckcraft_render::Placed,
    out: &mut impl Sink, check: &mut impl FnMut() -> Result<(), String>) -> Result<(), String> {
    let slide = pres.slides.get(index).ok_or("Requested slide is outside this presentation")?;
    let ctx = deckcraft_model::resolve::Ctx::for_slide(pres, slide).ok_or("Slide layout unavailable")?;
    let (layout, master) = deckcraft_model::resolve::show_master_shapes(slide, ctx.layout);
    if omitted(&slide.shapes, 0)
        || master && omitted(&ctx.master.shapes, 0)
        || layout && ctx.layout.is_some_and(|l| omitted(&l.shapes, 0)) { out.partial(); }
    check()?;
    let mut charts = placed.charts.iter().peekable();
    let paper = Rect::new(0.0, 0.0, pres.slide_size.width, pres.slide_size.height);
    let clips = |rect, transform| [WordClip::new(rect, transform), WordClip::new(paper, Affine::IDENTITY)];
    for i in 0..=placed.texts.len() {
        while let Some((_, body)) = charts.next_if(|(at, _)| *at == i) {
            if out.full() { return Ok(()); }
            let clipped = clips(body.frame, body.transform);
            match body.visit_coverage(&ctx, check, |text, check| {
                visit_slide_text(pres, index, text, Some(&clipped), out, check)?;
                Ok(!out.full())
            })? {
                deckcraft_render::ChartTextVisit::Stopped => return Ok(()),
                deckcraft_render::ChartTextVisit::Unplaced => out.omitted_text(),
                deckcraft_render::ChartTextVisit::Exhausted => {}
            }
        }
        let Some(text) = placed.texts.get(i) else { break };
        visit_slide_text(pres, index, text, None, out, check)?;
        if out.full() { break; }
    }
    Ok(())
}

fn visit_slide_text(pres: &Presentation, index: usize, placed: &deckcraft_render::PlacedText,
    clips: Option<&[WordClip; 2]>, out: &mut impl Sink, check: &mut impl FnMut() -> Result<(), String>) -> Result<(), String> {
    use unicode_segmentation::UnicodeSegmentation;
    let coefficients = placed.transform.as_coeffs();
    if !coefficients.iter().all(|v| v.is_finite()) { out.partial(); return Ok(()); }
    let axis_aligned = coefficients[1].abs() <= 1e-10 && coefficients[2].abs() <= 1e-10;
    if !axis_aligned {
        out.partial(); // Bounds enclose rotated text; they are not an oriented highlight quad.
    }
    // Native bidi direction is local; an axis-aligned reflection swaps physical caret edges.
    let reverse_x = axis_aligned && coefficients[0] < 0.0;
    if placed.layout.para_lines.len() != placed.body.paragraphs.len() { out.partial(); }
    let mut run_cursor = 0;
    let mut line_cursor = 0;
    for (pi, para) in placed.body.paragraphs.iter().enumerate() {
        check()?;
        if out.full() { return Ok(()); }
        // Match the renderer's SlideFields resolution before using scalar caret indices.
        let mut text = String::new();
        for run in &para.runs {
            match &run.kind {
                deckcraft_model::text::RunKind::Break => text.push('\n'),
                deckcraft_model::text::RunKind::Field { field } if field == "slidenum" => text.push_str(&pres.slide_number(index).to_string()),
                deckcraft_model::text::RunKind::Field { field } if field == "footer" => text.push_str(&pres.header_footer.footer_text),
                _ => text.push_str(run.content()),
            }
        }
        let chars: Vec<char> = text.chars().collect();
        let starts = out.needs_clusters().then(|| {
            let mut starts = vec![false; chars.len()];
            let mut scalar = 0;
            for grapheme in text.graphemes(true) {
                if let Some(start) = starts.get_mut(scalar) { *start = true; }
                scalar += grapheme.chars().count();
            }
            starts
        });
        // Resolve visibility once per paragraph, not once per character/run pair.
        let mut visible = vec![false; chars.len()];
        // Runs are emitted in paragraph/line order; consume each once without
        // rescanning all text runs for every (including empty) paragraph.
        while let Some(run) = placed.layout.runs.get(run_cursor) {
            if run.para > pi { break; }
            if run_cursor % 128 == 0 { check()?; }
            run_cursor += 1;
            if run.para < pi { out.partial(); continue; }
            if run.chars.0 == run.chars.1 && !run.glyphs.is_empty() {
                out.partial(); // Generated labels have no authored character range.
            }
            if run.visible_fill()
                || run.outline.is_some_and(|(color, _)| color.a > 0) {
                if let Some(range) = visible.get_mut(run.chars.0..run.chars.1) { range.fill(true); }
                else { out.partial(); }
            }
        }
        let lines = paragraph_lines(&placed.layout.lines, &placed.layout.para_lines, pi, &mut line_cursor).unwrap_or_else(|| {
            out.partial();
            &[]
        });
        let mut consumed = 0;
        for line in lines {
            check()?;
            if out.full() { return Ok(()); }
            if line.para != pi || line.start < consumed || line.start > line.end || line.end > chars.len()
                || line.caret_x.len() != line.end - line.start + 1
                || line.bounds.len() != line.end - line.start
                || line.resolved_rtl.len() != line.end - line.start {
                out.partial(); continue;
            }
            // Soft wrapping trims trailing spaces from the measured line, while
            // the next line retains their logical source indices. Keep that gap.
            for (at, ch) in chars.iter().enumerate().take(line.start).skip(consumed) {
                if at % 128 == 0 { check()?; }
                if out.full() { return Ok(()); }
                if ch.is_whitespace() || bidi_control(*ch) {
                    let mut buf = [0u8; 4];
                    out.part(ch.encode_utf8(&mut buf), Rect::ZERO);
                } else { out.flush(); out.partial(); }
            }
            for at in line.start..line.end {
                if at % 128 == 0 { check()?; }
                if out.full() { return Ok(()); }
                if starts.as_ref().is_some_and(|starts| starts[at]) { out.cluster_boundary(); }
                let ch = chars[at];
                if bidi_control(ch) {
                    out.flush();
                    let mut buf = [0u8; 4];
                    let _ = out.append(ch.encode_utf8(&mut buf), 0);
                    continue;
                }
                if !visible[at] && !ch.is_whitespace() { out.flush(); out.partial(); continue; }
                let (left, right) = line.bounds[at - line.start];
                if !left.is_finite() || !right.is_finite() || right < left {
                    out.flush(); out.partial(); continue;
                }
                let local = Rect::new(left, line.top, right, line.bottom);
                let rect = if let Some(clips) = clips {
                    let (rect, cut) = word_mapped_rect(local, placed.transform, clips);
                    if cut { out.partial(); }
                    let Some(rect) = rect else { out.omitted_text(); continue };
                    rect
                } else { placed.transform.transform_rect_bbox(local) };
                let mut buf = [0u8; 4];
                out.part_with_glyph(ch.encode_utf8(&mut buf), rect,
                    line.resolved_rtl.get(at - line.start).map(|rtl| *rtl ^ reverse_x), Some(rect));
            }
            out.flush();
            consumed = line.end;
        }
        for (at, ch) in chars.iter().enumerate().skip(consumed) {
            if at % 128 == 0 { check()?; }
            if out.full() { return Ok(()); }
            if ch.is_whitespace() || bidi_control(*ch) {
                let mut buf = [0u8; 4];
                out.part(ch.encode_utf8(&mut buf), Rect::ZERO);
            } else { out.flush(); out.partial(); }
        }
        out.paragraph_end();
    }
    if run_cursor != placed.layout.runs.len() || line_cursor != placed.layout.lines.len() {
        out.partial();
    }
    Ok(())
}

pub(super) fn successful_wire_len(data: &PageText) -> usize {
    HEADER_BYTES + (data.boxes.len() + data.glyphs.len()) * BOX_BYTES + data.text.len()
}

/// ZFT3: 36-byte header, followed by word boxes, optional fine boxes, text and note.
/// Each box keeps ZFT2's UTF-16 range, normalized rectangle and native direction.
pub fn wire(result: Result<PageText, String>, page: u32, pages: u32) -> Vec<u8> {
    let (status, data, note) = match result {
        Ok(data) => (1u32, data, String::new()),
        Err(error) => (0, PageText::unavailable(), error.chars().take(2048).collect()),
    };
    let mut out = Vec::with_capacity(successful_wire_len(&data) + note.len());
    out.extend_from_slice(b"ZFT3");
    for n in [status, page, pages, u32::from(data.complete), data.text.len() as u32,
        data.boxes.len() as u32, data.glyphs.len() as u32, note.len() as u32] { out.extend_from_slice(&n.to_le_bytes()); }
    for b in data.boxes.into_iter().chain(data.glyphs) {
        out.extend_from_slice(&b.start.to_le_bytes()); out.extend_from_slice(&b.end.to_le_bytes());
        for n in b.bounds { out.extend_from_slice(&n.to_le_bytes()); }
        out.extend_from_slice(&(match b.resolved_rtl { None => 0u32, Some(false) => 1, Some(true) => 2 }).to_le_bytes());
    }
    out.extend_from_slice(data.text.as_bytes()); out.extend_from_slice(note.as_bytes());
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn word_leading_page_break_keeps_displayed_list_label_with_its_selected_text() {
        use wordcraft_layout::display::{Draw, page_display};
        let mut doc = wordcraft_doc::Document::from_text("Before\n\u{000c}Heading");
        let list = std::sync::Arc::make_mut(&mut doc.numbering).add_list(wordcraft_doc::ListKind::Numbered);
        let at = wordcraft_doc::Pos::body(1, 0);
        doc.format_paragraphs(&at, &at, &|props| {
            props.numbering = Some(wordcraft_doc::props::NumRef { num: list, level: 0 });
        }).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        assert_eq!(layout.pages.len(), 2, "the authored page break must actually paginate");
        let mut displayed_pages = Vec::new();
        let mut copied_pages = Vec::new();
        for (index, page) in layout.pages.iter().enumerate() {
            let display = page_display(&doc, page, &crate::word_reader_display());
            let labels: Vec<_> = display.iter().filter_map(|draw| match draw {
                Draw::Glyphs { text, glyphs, alpha, .. } if text == "1." && *alpha > 0.0 => Some(glyphs),
                _ => None,
            }).collect();
            let selected = word(&doc, page, &mut || Ok(())).unwrap();
            assert!(selected.complete);
            if !labels.is_empty() {
                displayed_pages.push(index);
                assert_eq!(labels.len(), 1, "one visible list-label draw on the destination page");
                assert!(!labels[0].is_empty() && labels[0].iter().all(|(gid, _, _)| *gid != 0),
                    "the display witness must contain real supported label glyphs");
                assert_eq!(selected.text, "1. Heading");
                let label = selected.boxes.iter().find(|b| b.start == 0 && b.end == 2)
                    .expect("displayed label must have its own exact UTF16 Copy range");
                let [left, top, right, bottom] = label.bounds;
                for (_, x, y) in labels[0] {
                    assert!(*x >= left * page.w - 0.001 && *x <= right * page.w + 0.001,
                        "label selection must cover actual displayed glyph positions");
                    assert!(*y >= top * page.h - 0.001 && *y <= bottom * page.h + 0.001);
                }
                let point = [f64::from(left + right) / 2.0, f64::from(top + bottom) / 2.0];
                let context = word_context(&doc, page, [point; 2], &mut || Ok(())).unwrap();
                assert_eq!(context.page.text, selected.text, "point-based Copy agrees with page Copy");
                assert!(context.page.boxes.iter().any(|b| b.start == 0 && b.end == 2));
            } else {
                assert!(selected.text.contains("Before"));
                assert!(!selected.text.contains("1."), "no phantom label on the page before its drawn text");
            }
            if selected.text.contains("1.") { copied_pages.push(index); }
        }
        assert_eq!(displayed_pages, [1], "the renderer moves the number with the heading");
        assert_eq!(copied_pages, displayed_pages, "Copy includes the displayed number exactly once");
    }

    #[test]
    fn word_failed_shaping_cannot_produce_page_or_context_selection() {
        let doc = wordcraft_doc::Document::from_text("Visible text");
        let mut layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        let page = layout.pages.first_mut().expect("fixture text page");
        let mut failed = false;
        for item in &mut page.items {
            if let wordcraft_layout::Placed::Lines { para, .. } = item {
                std::sync::Arc::make_mut(para).shaping_errors = 1;
                failed = true;
            }
        }
        assert!(failed, "the fixture must exercise an actual laid-out paragraph");
        let items = std::mem::take(&mut page.items);
        page.items.push(wordcraft_layout::Placed::Clip {
            rect: wordcraft_geom::Rect::new(0.0, 0.0, page.w, page.h),
            spin: Default::default(), items,
        });
        assert_eq!(word(&doc, page, &mut || Ok(())).err().unwrap(), "DOCX text shaping failed for 1 text run");
        assert_eq!(word_context(&doc, page, [[0.2, 0.2], [0.5, 0.2]], &mut || Ok(())).err().unwrap(),
            "DOCX text shaping failed for 1 text run");
    }

    #[test]
    fn word_quarter_turn_receipts_follow_the_renderer_frame_and_keep_logical_text() {
        use wordcraft_doc::props::TextDirection;
        let doc = wordcraft_doc::Document::from_text("Abc def");
        let mut cache = wordcraft_layout::LayoutCache::new();
        let mut layout = wordcraft_layout::layout(&doc, &mut cache, &Default::default());
        let page = layout.pages.first_mut().expect("text page");
        for item in &mut page.items {
            if let wordcraft_layout::Placed::Lines { x, y, .. } = item {
                *x = 100.0;
                *y = 100.0;
            }
        }
        let original = word(&doc, page, &mut || Ok(())).unwrap();
        assert_eq!(original.text, "Abc def");
        assert!(!original.glyphs.is_empty());
        for direction in [TextDirection::Down, TextDirection::Up] {
            for item in &mut page.items {
                if let wordcraft_layout::Placed::Lines { turn, .. } = item {
                    *turn = direction;
                }
            }
            let rotated = word(&doc, page, &mut || Ok(())).unwrap();
            assert_eq!(rotated.text, original.text);
            assert_eq!(rotated.glyphs.len(), original.glyphs.len());
            assert!(!rotated.complete, "wire has no vertical caret orientation");
            let transform = Affine::new(
                wordcraft_layout::display::Draw::turn_matrix(direction, 100.0, 100.0)
                    .map(f64::from),
            ) * Affine::translate((-100.0, -100.0));
            for (before, after) in original.glyphs.iter().zip(&rotated.glyphs) {
                let b = before.bounds;
                let expected = transform.transform_rect_bbox(Rect::new(
                    f64::from(b[0] * page.w),
                    f64::from(b[1] * page.h),
                    f64::from(b[2] * page.w),
                    f64::from(b[3] * page.h),
                ));
                for (actual, expected) in after.bounds.into_iter().zip([
                    expected.x0 / f64::from(page.w),
                    expected.y0 / f64::from(page.h),
                    expected.x1 / f64::from(page.w),
                    expected.y1 / f64::from(page.h),
                ]) {
                    assert!((f64::from(actual) - expected).abs() < 1e-5);
                }
                assert_eq!(after.resolved_rtl, None);
            }
        }
    }

    #[test]
    fn word_nested_reflection_preserves_copy_and_reverses_physical_caret_direction() {
        let doc = wordcraft_doc::Document::from_text("Abc def");
        let mut cache = wordcraft_layout::LayoutCache::new();
        let mut layout = wordcraft_layout::layout(&doc, &mut cache, &Default::default());
        let page = layout.pages.first_mut().unwrap();
        let original = word(&doc, page, &mut || Ok(())).unwrap();
        let frame = wordcraft_geom::Rect::new(0.0, 0.0, page.w, page.h);
        let items = std::mem::take(&mut page.items);
        page.items.push(wordcraft_layout::Placed::Clip {
            rect: frame,
            spin: wordcraft_geom::Spin::new(0.0, true, false),
            items: vec![wordcraft_layout::Placed::Clip {
                rect: frame,
                spin: wordcraft_geom::Spin::new(0.0, false, false),
                items,
            }],
        });
        let reflected = word(&doc, page, &mut || Ok(())).unwrap();
        assert_eq!(reflected.text, original.text);
        assert_eq!(reflected.glyphs.len(), original.glyphs.len());
        for (before, after) in original.glyphs.iter().zip(&reflected.glyphs) {
            assert!((after.bounds[0] - (1.0 - before.bounds[2])).abs() < 1e-5);
            assert!((after.bounds[2] - (1.0 - before.bounds[0])).abs() < 1e-5);
            assert_eq!(after.resolved_rtl, before.resolved_rtl.map(|rtl| !rtl));
        }
        let context = word_context(&doc, page, [[0.8, 0.12], [0.9, 0.12]], &mut || Ok(())).unwrap();
        assert_eq!(context.page.text, reflected.text);
    }

    #[test]
    fn word_nested_cell_metadata_matches_canvas_renderer_without_story_prepass() {
        let mut doc = wordcraft_doc::Document::new();
        let mut table = wordcraft_doc::table::Table::new(1, 1, 200.0);
        table.rows[0].cells[0] = wordcraft_doc::table::Cell::with_text("nested cell");
        doc.body = vec![std::sync::Arc::new(wordcraft_doc::Block::Table(table))];
        let mut cache = wordcraft_layout::LayoutCache::new();
        let mut layout = wordcraft_layout::layout(&doc, &mut cache, &Default::default());
        let page = layout.pages.first_mut().unwrap();
        let original = word(&doc, page, &mut || Ok(())).unwrap();
        assert_eq!(original.text, "nested cell");
        let mut cells = 0;
        for item in &mut page.items {
            if let wordcraft_layout::Placed::Cell { rect, clip, .. } = item {
                *rect = wordcraft_geom::Rect::new(0.0, 0.0, 1.0, 1.0);
                *clip = true;
                cells += 1;
            }
        }
        assert!(cells > 0);
        let clipped_root = word(&doc, page, &mut || Ok(())).unwrap();
        assert!(!clipped_root.text.contains("nested"));
        assert!(!clipped_root.complete);
        let items = std::mem::take(&mut page.items);
        page.items.push(wordcraft_layout::Placed::Clip {
            rect: wordcraft_geom::Rect::new(0.0, 0.0, page.w, page.h),
            spin: wordcraft_geom::Spin::new(0.0, false, false),
            items,
        });
        let nested = word(&doc, page, &mut || Ok(())).unwrap();
        assert_eq!(nested.text, original.text);
        assert_eq!(nested.complete, original.complete);
        assert_eq!(nested.glyphs.len(), original.glyphs.len());
        for (before, after) in original.glyphs.iter().zip(&nested.glyphs) {
            assert_eq!(after.bounds, before.bounds);
        }
    }

    #[test]
    fn word_merged_physical_clips_preserve_owner_text_and_distinct_cell_geometry() {
        use wordcraft_layout::Placed;
        let mut doc = wordcraft_doc::Document::new();
        let mut table = wordcraft_doc::table::Table::new(1, 2, 300.0);
        table.rows[0].cells[0] = wordcraft_doc::table::Cell::with_text("Merged");
        table.rows[0].cells[1] = wordcraft_doc::table::Cell::with_text("Other");
        doc.body = vec![std::sync::Arc::new(wordcraft_doc::Block::Table(table))];
        let mut cache = wordcraft_layout::LayoutCache::new();
        let mut layout = wordcraft_layout::layout(&doc, &mut cache, &Default::default());
        let page = layout.pages.first_mut().unwrap();
        let original = word(&doc, page, &mut || Ok(())).unwrap();
        assert_eq!(original.text, "Merged\nOther");
        assert!(original.complete);
        let first = page.items.iter().position(|item| matches!(item,
            Placed::Cell {row:0,cell:0,..})).unwrap();
        let whole = match &page.items[first] {Placed::Cell {rect,..}=>*rect,_=>unreachable!()};
        // Split the actual laid-out first glyph's line box in half. The logical
        // cell's text crosses this physical-row boundary, so using the first
        // row's clip alone would lose half its geometry and report partial.
        let glyph = &original.glyphs[0];
        let middle = (glyph.bounds[1] + glyph.bounds[3]) * page.h / 2.0;
        assert!(middle > whole.y && middle < whole.bottom());
        let mut continuation = page.items[first].clone();
        if let Placed::Cell {rect,clip,..} = &mut page.items[first] {
            rect.h = middle - rect.y;
            *clip = true;
        }
        if let Placed::Cell {rect,row,covered,merged_owner,clip,..} = &mut continuation {
            *rect = wordcraft_geom::Rect::new(whole.x,middle,whole.w,whole.bottom()-middle);
            *row = 1; *covered = true; *merged_owner = Some((0,0)); *clip = true;
        }
        page.items.push(continuation);
        let check_receipt = |receipt: &PageText| {
            assert!(receipt.complete);
            assert_eq!(receipt.text, original.text);
            assert_eq!(receipt.glyphs.len(), original.glyphs.len());
            for (actual, expected) in receipt.glyphs.iter().zip(&original.glyphs) {
                assert_eq!((actual.start,actual.end),(expected.start,expected.end));
                for (a,b) in actual.bounds.into_iter().zip(expected.bounds) {
                    assert!((a-b).abs()<1e-6,"merged and distinct-cell coordinates remain measured");
                }
            }
        };
        check_receipt(&word(&doc,page,&mut ||Ok(())).unwrap());
        // Later pages may contain only a covered physical row: its clip must
        // still resolve the original logical restart path, never the row number.
        page.items.pop();
        if let Placed::Cell {rect,row,covered,merged_owner,clip,..} = &mut page.items[first] {
            *rect = whole; *row = 5; *covered = true; *merged_owner = Some((0,0)); *clip = true;
        }
        check_receipt(&word(&doc,page,&mut ||Ok(())).unwrap());
        let center = [f64::from(glyph.bounds[0]+glyph.bounds[2])/2.0,
            f64::from(glyph.bounds[1]+glyph.bounds[3])/2.0];
        let context = word_context(&doc,page,[center;2],&mut ||Ok(())).unwrap();
        check_receipt(&context.page);
    }

    #[test]
    fn word_rotated_clip_rejects_invisible_bounding_box_corners() {
        let rotation = Affine::rotate(std::f64::consts::FRAC_PI_4);
        let clip = WordClip::new(Rect::new(-1.0, -1.0, 1.0, 1.0), rotation);
        // This lies inside the diamond's bounding box, but outside the actual diamond.
        let (hidden, cut) = word_mapped_rect(
            Rect::new(1.0, 1.0, 1.3, 1.3),
            Affine::IDENTITY,
            &[clip.clone()],
        );
        assert!(hidden.is_none());
        assert!(cut);
        let (visible, cut) =
            word_mapped_rect(Rect::new(-0.1, -0.1, 0.1, 0.1), Affine::IDENTITY, &[clip]);
        assert_eq!(visible, Some(Rect::new(-0.1, -0.1, 0.1, 0.1)));
        assert!(!cut);
    }

    #[test]
    fn word_clipped_glyphs_report_partial_without_losing_authored_whitespace() {
        let mut out = Collector::new(100.0, 100.0).unwrap();
        let clips = [WordClip::new(
            Rect::new(0.0, 0.0, 20.0, 20.0),
            Affine::IDENTITY,
        )];
        let mut sink = WordSink {
            sink: &mut out,
            transform: Affine::IDENTITY,
            clips: &clips,
        };
        sink.part("A", Rect::new(10.0, 10.0, 30.0, 18.0));
        sink.part("\n", Rect::ZERO);
        sink.part("B", Rect::new(30.0, 10.0, 40.0, 18.0));
        let result = out.finish();
        assert!(!result.complete);
        assert_eq!(result.text, "A\n");
        assert_eq!(result.boxes[0].bounds, [0.1, 0.1, 0.2, 0.18]);
    }

    #[test]
    fn word_nested_clip_cancellation_is_observed_before_descending() {
        let doc = wordcraft_doc::Document::from_text("selection");
        let mut cache = wordcraft_layout::LayoutCache::new();
        let mut layout = wordcraft_layout::layout(&doc, &mut cache, &Default::default());
        let page = layout.pages.first_mut().unwrap();
        let items = std::mem::take(&mut page.items);
        page.items.push(wordcraft_layout::Placed::Clip {
            rect: wordcraft_geom::Rect::new(0.0, 0.0, page.w, page.h),
            spin: wordcraft_geom::Spin::new(0.0, false, false),
            items,
        });
        let mut calls = 0;
        let result = word(&doc, page, &mut || {
            calls += 1;
            if calls == 3 {
                Err("cancelled".into())
            } else {
                Ok(())
            }
        });
        assert!(matches!(result,Err(ref e) if e=="cancelled"));
        assert_eq!(calls, 3);
    }

    #[test]
    fn text_receipt_bounds_utf16_and_truncation() {
        let mut out = Collector::new(100.0, 100.0).unwrap();
        out.part("A😀", Rect::new(10.0, 20.0, 30.0, 40.0)); out.paragraph_end();
        out.part("B", Rect::new(35.0, 20.0, 45.0, 40.0));
        let data = out.finish();
        assert_eq!(data.text, "A😀\nB");
        assert_eq!((data.boxes[0].start, data.boxes[0].end, data.boxes[1].start), (0, 3, 4));
        assert_eq!(data.boxes[0].bounds, [0.1, 0.2, 0.3, 0.4]);
        let mut out = Collector::new(100.0, 100.0).unwrap();
        for _ in 0..BOX_LIMIT + 1 { out.part("word", Rect::new(0.0, 0.0, 10.0, 10.0)); out.paragraph_end(); }
        let data = out.finish(); assert!(!data.complete);
        assert!(wire(Ok(data), 0, 1).len() <= WIRE_LIMIT);
    }

    #[test]
    fn authored_whitespace_keeps_exact_offsets_without_ink_boxes() {
        let mut out = Collector::new(100.0, 100.0).unwrap();
        out.part(" ", Rect::ZERO);
        out.part("A😀", Rect::new(10.0, 20.0, 30.0, 40.0));
        out.part("  \t", Rect::ZERO);
        out.part("B", Rect::new(50.0, 20.0, 60.0, 40.0));
        out.part("  ", Rect::ZERO);
        let data = out.finish();
        assert!(data.complete);
        assert_eq!(data.text, " A😀  \tB  ");
        assert_eq!(data.boxes.len(), 2);
        assert_eq!((data.boxes[0].start, data.boxes[0].end), (1, 4));
        assert_eq!((data.boxes[1].start, data.boxes[1].end), (7, 8));
        assert_eq!(data.boxes[1].bounds, [0.5, 0.2, 0.6, 0.4]);
        let mut out = Collector::new(100.0, 100.0).unwrap();
        out.part(&" ".repeat(TEXT_LIMIT), Rect::ZERO);
        out.part("\t", Rect::ZERO);
        let data = out.finish();
        assert!(!data.complete);
        assert_eq!(data.text.len(), TEXT_LIMIT);
        assert!(wire(Ok(data), 0, 1).len() <= WIRE_LIMIT);
    }
    #[test]
    fn authored_direction_controls_keep_source_offsets_without_ink_boxes() {
        let mut out = Collector::new(100.0, 100.0).unwrap();
        out.part("\u{2067}", Rect::ZERO);
        out.part("א😀", Rect::new(40.0, 20.0, 60.0, 40.0));
        out.part("\u{2069}\u{200f} ", Rect::ZERO);
        out.part("A", Rect::new(10.0, 20.0, 20.0, 40.0));
        out.part("\u{202c}", Rect::ZERO);
        let data = out.finish();
        assert!(data.complete);
        assert_eq!(data.text, "\u{2067}א😀\u{2069}\u{200f} A\u{202c}");
        assert_eq!(data.boxes.len(), 2);
        assert_eq!((data.boxes[0].start, data.boxes[0].end), (1, 4));
        assert_eq!((data.boxes[1].start, data.boxes[1].end), (7, 8));
        assert_eq!(data.boxes[0].bounds, [0.4, 0.2, 0.6, 0.4]);
        assert_eq!(data.boxes[1].bounds, [0.1, 0.2, 0.2, 0.4]);
        assert!(!bidi_control('\u{200b}'), "ordinary zero-width text is not a direction control");
        let mut out = Collector::new(100.0, 100.0).unwrap();
        out.part(&"\u{2067}".repeat(TEXT_LIMIT / 3), Rect::ZERO);
        out.part("\u{2069}", Rect::ZERO);
        let data = out.finish();
        assert!(!data.complete);
        assert_eq!(data.text.len(), TEXT_LIMIT / 3 * 3);
        assert!(wire(Ok(data), 0, 1).len() <= WIRE_LIMIT);
    }

    #[test]
    fn paragraph_boundaries_preserve_empty_paragraphs_within_receipt_limits() {
        let mut out = Collector::new(100.0, 100.0).unwrap();
        for para in ["", "A😀", "", "", "B", ""] {
            out.part(para, Rect::new(10.0, 20.0, 30.0, 40.0));
            out.paragraph_end();
        }
        let data = out.finish();
        assert_eq!(data.text, "\nA😀\n\n\nB\n");
        assert!(data.complete);
        assert_eq!((data.boxes[0].start, data.boxes[0].end), (1, 4));
        assert_eq!((data.boxes[1].start, data.boxes[1].end), (7, 8));
        let mut out = Collector::new(100.0, 100.0).unwrap();
        for _ in 0..TEXT_LIMIT + 2 { out.paragraph_end(); }
        let data = out.finish();
        assert!(!data.complete);
        assert!(wire(Ok(data), 0, 1).len() <= WIRE_LIMIT);
    }
    #[test]
    fn paragraph_line_slices_are_contiguous_and_reject_invalid_metadata() {
        let lines = [0usize, 0, 1];
        let mut ranges = [(0, 2), (2, 1)];
        let mut next = 0;
        assert_eq!(paragraph_lines(&lines, &ranges, 0, &mut next), Some(&lines[..2]));
        assert_eq!(paragraph_lines(&lines, &ranges, 1, &mut next), Some(&lines[2..]));
        assert_eq!(next, lines.len());
        assert!(paragraph_lines(&lines, &ranges, 2, &mut next).is_none());
        for invalid in [(0, 1), (2, usize::MAX), (2, 2)] {
            ranges[1] = invalid;
            let mut next = 2;
            assert!(paragraph_lines(&lines, &ranges, 1, &mut next).is_none());
            assert_eq!(next, 2, "invalid metadata must not advance ownership");
        }
    }

    #[test]
    fn fine_ranges_preserve_measured_widths_spaces_and_utf16_copy_offsets() {
        let mut out = Collector::new(100.0, 100.0).unwrap();
        out.part_with_direction("W", Rect::new(10.0, 20.0, 25.0, 40.0), Some(false));
        out.part_with_direction("i", Rect::new(25.0, 20.0, 29.0, 40.0), Some(false));
        out.part_with_direction("a\u{301}", Rect::new(29.0, 20.0, 40.0, 40.0), Some(false));
        out.part_with_direction("😀", Rect::new(40.0, 20.0, 55.0, 40.0), Some(false));
        out.part_with_direction(" ", Rect::new(55.0, 20.0, 60.0, 40.0), Some(false));
        out.part_with_direction("B", Rect::new(60.0, 20.0, 70.0, 40.0), Some(false));
        let data = out.finish();
        assert_eq!(data.text, "Wia\u{301}😀 B");
        assert!(data.complete);
        assert_eq!(data.boxes.len(), 2, "long-press word enclosures stay unchanged");
        assert_eq!((data.boxes[0].start, data.boxes[0].end), (0, 6));
        assert_eq!(data.glyphs.iter().map(|b| (b.start, b.end)).collect::<Vec<_>>(),
            [(0, 1), (1, 2), (2, 4), (4, 6), (6, 7), (7, 8)]);
        assert_eq!(data.glyphs[0].bounds, [0.1, 0.2, 0.25, 0.4]);
        assert_eq!(data.glyphs[1].bounds, [0.25, 0.2, 0.29, 0.4]);
        let units: Vec<_> = data.text.encode_utf16().collect();
        let copied: Vec<_> = data.glyphs.iter().map(|b|
            String::from_utf16(&units[b.start as usize..b.end as usize]).unwrap()).collect();
        assert_eq!(copied, ["W", "i", "a\u{301}", "😀", " ", "B"]);
        let words = data.boxes.len(); let glyphs = data.glyphs.len(); let text = data.text.clone();
        let wire = wire(Ok(data), 2, 3);
        let u32_at = |offset| u32::from_le_bytes(wire[offset..offset + 4].try_into().unwrap()) as usize;
        assert_eq!(&wire[..4], b"ZFT3");
        assert_eq!((u32_at(4), u32_at(8), u32_at(12), u32_at(16)), (1, 2, 3, 1));
        assert_eq!((u32_at(20), u32_at(24), u32_at(28), u32_at(32)), (text.len(), words, glyphs, 0));
        assert_eq!(&wire[HEADER_BYTES + (words + glyphs) * BOX_BYTES..], text.as_bytes());
        let first_fine = HEADER_BYTES + words * BOX_BYTES;
        assert_eq!((u32_at(first_fine), u32_at(first_fine + 4)), (0, 1));
    }

    #[test]
    fn optional_fine_budget_retires_whole_words_without_truncating_canonical_text() {
        let mut out = Collector::new(100.0, 100.0).unwrap();
        let count = 2000;
        for index in 0..count {
            if index > 0 { out.part(" ", Rect::new(30.0, 20.0, 35.0, 40.0)); }
            out.part("a", Rect::new(10.0, 20.0, 20.0, 40.0));
            out.part("b", Rect::new(20.0, 20.0, 30.0, 40.0));
        }
        let data = out.finish();
        assert!(data.complete, "optional metadata must never revoke complete canonical text");
        assert_eq!(data.text, vec!["ab"; count].join(" "));
        assert_eq!(data.boxes.len(), count);
        assert!(!data.glyphs.is_empty());
        assert!(data.boxes.len() + data.glyphs.len() <= BOX_LIMIT);
        for word in &data.boxes {
            let fine: Vec<_> = data.glyphs.iter().filter(|g| g.start >= word.start && g.end <= word.end).collect();
            assert!(fine.is_empty() || fine.len() == 2, "budget eviction is atomic per word");
        }
        assert!(wire(Ok(data), 0, 1).len() <= WIRE_LIMIT);
    }

    #[test]
    fn oversized_single_fine_group_keeps_the_complete_measured_word() {
        let mut out = Collector::new(100.0, 100.0).unwrap();
        for _ in 0..BOX_LIMIT + 1 { out.part("x", Rect::new(10.0, 20.0, 20.0, 40.0)); }
        let data = out.finish();
        assert!(data.complete);
        assert_eq!(data.text, "x".repeat(BOX_LIMIT + 1));
        assert_eq!(data.boxes.len(), 1);
        assert!(data.glyphs.is_empty(), "never publish a capacity-truncated word's fine range");
        assert!(wire(Ok(data), 0, 1).len() <= WIRE_LIMIT);
    }

}
