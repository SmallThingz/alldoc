//! Optional, page-local Word print metadata. Only opaque, ordinary upright runs over
//! uniform paper have a proof here. Unsupported pages retain the original raster.
use crate::word_print_geometry::{InkRect, visible_words};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use ttf_parser::{Face, GlyphId};
use wordcraft_fonts::FaceRef;
use wordcraft_layout::{
    Page,
    display::{Draw, page_layers},
};

#[derive(Clone)]
struct Glyph {
    continues_run: bool,
    face: usize,
    gid: u16,
    cmap_char: char,
    x: f32,
    y: f32,
    size: f32,
}
struct Word {
    glyphs: Vec<Glyph>,
    rects: Vec<InkRect>,
    space_before: Option<Glyph>,
    source_whole: bool,
    wraps_previous: bool,
    group: usize,
    omit: bool,
    unavailable_space: bool,
    run: usize,
}

/// Keep incomplete source words until a real space or a certified end of run.
/// The painter may change face, size, or baseline inside one logical word.
#[derive(Default)]
struct WordStream {
    current: Option<Word>,
    space: Option<Glyph>,
    space_allowed: bool,
    space_outline: bool,
    cid_only: bool,
    next_wrap: bool,
    previous_after: bool,
    line: usize,
    last_x: Option<f32>,
    line_bottom: Option<f32>,
}

impl WordStream {
    fn begin(&mut self, continues: bool, baseline: f32, words: &mut Vec<Word>) -> Option<()> {
        if !baseline.is_finite() { return None; }
        if continues {
            self.last_x?;
        } else {
            if self.line_bottom.is_some_and(|previous| baseline <= previous) { return None; }
            self.finish(words);
            self.line += 1;
            self.last_x = None;
        }
        self.line_bottom = Some(self.line_bottom.map_or(baseline, |y| y.max(baseline)));
        Some(())
    }

    fn finish(&mut self, words: &mut Vec<Word>) {
        if let Some(mut word) = self.current.take() {
            word.source_whole &= self.previous_after;
            words.push(word);
        }
        self.space = None;
    }

    fn blank(&mut self, glyph: Glyph, publish: bool, outline: bool, words: &mut Vec<Word>) -> Option<()> {
        self.next_wrap = false;
        if let Some(word) = self.current.take() { words.push(word); }
        if self.space.is_some() {
            // An omitted face may paint a sequence of blank spaces. Keep a break
            // without introducing its font or multiple synthetic space codes.
            if self.space_outline || outline {
                // The receipt represents one structural space. Preserve the old CID
                // body instead of collapsing two authored spaces in a typed run.
                self.cid_only = true;
                self.space_allowed = false;
                self.space_outline = true;
                return Some(());
            }
            return (!publish && !self.space_allowed).then_some(());
        }
        self.space = Some(glyph);
        self.space_allowed = publish;
        self.space_outline = outline;
        Some(())
    }

    fn ink(&mut self, g: Glyph, rect: InkRect, publish: bool, before: Option<bool>) {
        let word = self.current.get_or_insert_with(|| Word {
            glyphs: Vec::new(), rects: Vec::new(), run: self.line,
            wraps_previous: std::mem::take(&mut self.next_wrap), group: 0,
            source_whole: before.is_some_and(|edge| edge || self.space.is_some()),
            omit: false, unavailable_space: self.space.is_some() && !self.space_allowed, space_before: self.space.take().filter(|_| self.space_allowed),
        });
        word.omit |= !publish;
        word.glyphs.push(g);
        word.rects.push(rect);
    }
}

// Only a painted GID that also matches the font's Unicode cmap may name a PDF CID.
// Each sequence below is a standard Latin presentation form. The PDF stores the
// authored letter sequence; its single positioned glyph keeps the original outline.
const LATIN_LIGATURES: &[(&str, char)] = &[
    ("ff", '\u{fb00}'), ("fi", '\u{fb01}'), ("fl", '\u{fb02}'),
    ("ffi", '\u{fb03}'), ("ffl", '\u{fb04}'),
];

fn print_cmap_char(source: &str) -> Option<char> {
    let mut chars = source.chars();
    let first = chars.next()?;
    if chars.next().is_none() {
        return (first == ' ' || first.is_ascii_graphic() || ('\u{c0}'..='\u{ff}').contains(&first))
            .then_some(first);
    }
    LATIN_LIGATURES.iter().find(|(text, _)| *text == source).map(|&(_, ch)| ch)
}

fn write_cid_text(out: &mut Vec<u8>, cmap_char: char) {
    if let Some(&(text, _)) = LATIN_LIGATURES.iter().find(|(_, ch)| *ch == cmap_char) {
        out.push(text.len() as u8);
        for unit in text.encode_utf16() {
            out.extend(unit.to_be_bytes());
        }
    } else {
        out.push(1);
        out.extend((cmap_char as u16).to_be_bytes());
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum PrintFace { Embed, Outline, Block }

fn print_face(face: FaceRef) -> Option<PrintFace> {
    let data = face.data();
    if !data.starts_with(&[0, 1, 0, 0]) || face.index() != 0
        || face.has_color_glyphs() || face.italic { return None; }
    let Ok(parsed) = Face::parse(data, 0) else { return None; };
    let tables = parsed.raw_face();
    let tag = ttf_parser::Tag::from_bytes;
    let use_as = if tables.table(tag(b"fvar")).is_some() {
        if face.print_location_is_default()? { PrintFace::Embed } else { PrintFace::Block }
    } else {
        if !face.coords.is_empty() || [b"gvar", b"HVAR", b"MVAR", b"avar"].iter().any(|t| tables.table(tag(t)).is_some()) {
            return None;
        }
        PrintFace::Embed
    };
    let unsupported = [b"VARC", b"CFF ", b"CFF2", b"COLR", b"sbix",
        b"CBDT", b"SVG ", b"EBDT", b"bdat", b"VVAR", b"cvar"];
    (parsed.tables().os2.is_some() && parsed.tables().glyf.is_some() && !parsed.is_italic()
        && tables.table(tag(b"OS/2")).and_then(|b| b.get(8..10)) == Some(&[0, 0])
        && unsupported.iter().all(|t| tables.table(tag(t)).is_none())).then_some(use_as)
}

/// Retain the previously qualified synthesized-stroke omission only.
fn known_synthesis_blocker(face: FaceRef) -> bool {
    if wordcraft_fonts::bundled()
        .iter()
        .any(|&b| std::ptr::eq(b, face.data()))
    {
        return true;
    }
    // Exact OFL catalog identities in DocumentFontCatalog. A same-name or imported face
    // with other bytes cannot authorize embedding. Hash at most once per face, per page.
    let digest = match face.data().len() {
        628032 => "f6418f708baede9789daef5d458c0f53d2a888af9820e8062934e504fedc6595",
        682468 => "bb5d20f79b82599ec72983597437373a80f2d2085fa91fc144fd74e876a594db",
        410712 => "76d04c18ea243f426b7de1f3ad208e927008f961dc5945e5aad352d0dfde8ee8",
        414456 => "788abee4c806d660e8aee46689dd8540cd4bb98da03dcc9d171ce3efd99a9173",
        393576 => "058ea80864aef09a23f45cbec2bb5400bc3dfbdea01c3f10538a21fcb497fb74",
        370096 => "d754ba427cfe0bca54ae052384baa8f842da5bd6550ad4da024ac441e7a7d5ce",
        _ => return false,
    };
    Sha256::digest(face.data())
        .iter()
        .zip(digest.as_bytes().chunks_exact(2))
        .all(|(&byte, hex)| {
            const HEX: &[u8; 16] = b"0123456789abcdef";
            hex == [HEX[(byte >> 4) as usize], HEX[(byte & 15) as usize]]
        })
}
fn device_glyph_scale(size: f32, upem: u16, view: crate::RasterView) -> (f64, f64) {
    let (sx, sy) = (view.scale_x, view.scale_y);
    let upem = f32::from(upem);
    let nominal = size / upem;
    let absorbed = (sx - sy).abs() <= 1.0 / 4096.0;
    if absorbed {
        let factor = f64::from((size * sy as f32) / upem);
        (factor, factor)
    } else {
        (sx * f64::from(nominal), sy * f64::from(nominal))
    }
}

// Glifo 0.5 prepare_glyph_run / GlyphScaleProperties::new. For an unhinted
// full-page axis-aligned view the pen always follows the original transform.
// A nearly uniform scale is folded into size before f32 division by UPEM.
fn placed_fill_bounds(raw: Option<ttf_parser::Rect>, fill: kurbo::Rect, pen: [f32; 2], size: f32,
    upem: u16, view: crate::RasterView) -> Option<InkRect> {
    let [x, y] = pen;
    let (sx, sy) = (view.scale_x, view.scale_y);
    let nominal = size / f32::from(upem);
    let (kx, ky) = device_glyph_scale(size, upem, view);
    let px = sx * f64::from(x) + view.x;
    let py = sy * f64::from(y) + view.y;
    let page_x = |v| (kx * v + px - view.x) / sx;
    let page_y = |v| (ky * v + py - view.y) / sy;
    let lo = |v: f64| { let n = v as f32; if f64::from(n) > v { n.next_down() } else { n } };
    let hi = |v: f64| { let n = v as f32; if f64::from(n) < v { n.next_up() } else { n } };
    let mut rect = InkRect { left: lo(page_x(fill.x0)), right: hi(page_x(fill.x1)),
        top: lo(page_y(fill.y0)), bottom: hi(page_y(fill.y1)) };
    if let Some(raw) = raw {
        rect.left = rect.left.min(x + f32::from(raw.x_min) * nominal);
        rect.right = rect.right.max(x + f32::from(raw.x_max) * nominal);
        rect.top = rect.top.min(y - f32::from(raw.y_max) * nominal);
        rect.bottom = rect.bottom.max(y - f32::from(raw.y_min) * nominal);
    }
    ([rect.left, rect.top, rect.right, rect.bottom].iter().all(|n| n.is_finite())
        && rect.left < rect.right && rect.top < rect.bottom).then_some(rect)
}

pub(crate) fn receipt(
    doc: &wordcraft_doc::Document,
    page: &Page,
    index: u32,
    output: &wordcraft_render::Rendered,
    target: u32,
    mut cancel: impl FnMut() -> bool,
) -> Option<Vec<u8>> {
    if doc.settings.page_picture.is_some()
        || doc.settings.watermark.is_some()
        || target == 0
        || target > 2800
    {
        return None;
    }
    let mut words = Vec::<Word>::new();
    let mut blockers = Vec::new();
    let mut faces = Vec::<FaceRef>::new();
    let mut uses = [PrintFace::Embed; 8];
    let mut synth_checked = [false; 8];
    let mut stream = WordStream::default();
    let mut outlines = OutlineCache::new();
    let mut total = 0usize;
    let mut bounds_cache = BTreeMap::new();
    let native_view = crate::RasterView::full_page(f64::from(page.w), f64::from(page.h), output.width, output.height).ok()?;
    let mut shape_budget = 65536usize;
    let mut display = crate::word_reader_display();
    display.source_word_edges = true;
    for (opacity, draws) in page_layers(doc, page, &display) {
        if opacity != 1. {
            return None;
        }
        for draw in draws {
            if cancel() {
                return None;
            }
            match draw {
                Draw::Fill { rect, alpha, .. } if alpha.is_finite() && alpha >= 0. => {
                    if alpha > 0. {
                        if ![rect.x, rect.y, rect.right(), rect.bottom()]
                            .into_iter()
                            .all(f32::is_finite)
                            || rect.right() < rect.x
                            || rect.bottom() < rect.y
                        {
                            return None;
                        }
                        blockers.push(InkRect {
                            left: rect.x,
                            top: rect.y,
                            right: rect.right(),
                            bottom: rect.bottom(),
                        });
                    }
                }
                Draw::Image { rect, .. } => {
                    // Raster and placeholder paint fill this rectangle; vector paint is clipped to it.
                    // Reserve it even for transparent pictures or a failed zero-alpha decoder.
                    let bounds = InkRect { left: rect.x, top: rect.y, right: rect.right(), bottom: rect.bottom() };
                    if ![bounds.left, bounds.top, bounds.right, bounds.bottom].into_iter().all(f32::is_finite)
                        || bounds.right < bounds.left || bounds.bottom < bounds.top { return None; }
                    blockers.push(bounds);
                }
                Draw::Glyphs {
                    face,
                    size,
                    glyphs,
                    text,
                    ranges,
                    source_edges,
                    alpha,
                    synth_bold,
                    synth_italic,
                    x_scale,
                    ..
                } => {
                    if alpha != 1.
                        || synth_italic
                        || x_scale != 1.
                        || !(0.1..=1000.).contains(&size)
                        || glyphs.len() != ranges.len()
                        || glyphs.is_empty()
                    {
                        return None;
                    }
                    total = total.checked_add(glyphs.len())?;
                    if total > 4096 || text.len() > 32768 {
                        return None;
                    }
                    let font = if let Some(i) = faces.iter().position(|f| *f == face) {
                        i
                    } else {
                        if faces.len() >= 8 {
                            return None;
                        }
                        uses[faces.len()] = match print_face(face)? {
                            PrintFace::Block if source_outline_permitted(face, &mut cancel)? => PrintFace::Outline,
                            other => other,
                        };
                        faces.push(face);
                        faces.len() - 1
                    };
                    let block = uses[font] == PrintFace::Block;
                    let outline = uses[font] == PrintFace::Outline;
                    if (block || outline) && synth_bold { return None; }
                    if synth_bold && !synth_checked[font] {
                        if !known_synthesis_blocker(face) { return None; }
                        synth_checked[font] = true;
                    }
                    let sfnt = Face::parse(face.data(), 0).ok()?;
                    let baseline = glyphs[0].2;
                    let continues = source_edges.is_some_and(|edges| edges.continues_previous_on_line);
                    stream.begin(continues, baseline, &mut words)?;
                    stream.next_wrap = source_edges.is_some_and(|edges| edges.wraps_previous_token);
                    let mut next = 0;
                    for ((gid, x, y), r) in glyphs.into_iter().zip(ranges) {
                        if r.start != next || stream.last_x.is_some_and(|previous| x <= previous) || !x.is_finite() || y != baseline {
                            return None;
                        }
                        next = r.end;
                        stream.last_x = Some(x);
                        let cmap_char = print_cmap_char(text.get(r)?)?;
                        let gid = u16::try_from(gid).ok()?;
                        if gid == 0 || sfnt.glyph_index(cmap_char)?.0 != gid {
                            return None;
                        }
                        if cancel() { return None; }
                        // At most one record per admitted (face, gid), within the 4096-glyph page limit.
                        let (raw, fill) = match bounds_cache.entry((font, gid)) {
                            std::collections::btree_map::Entry::Occupied(e) => *e.get(),
                            std::collections::btree_map::Entry::Vacant(e) => {
                                let limit = shape_budget.min(512);
                                let (commands, fill) = if outline {
                                    use kurbo::Shape;
                                    let path = face.print_path_at_upem(u32::from(gid), limit)?;
                                    if !path.is_finite() { return None; }
                                    let count = path.elements().len();
                                    let bounds = (!path.is_empty()).then(|| path.bounding_box());
                                    let advance = face.print_advance_at_location(u32::from(gid));
                                    outlines.insert((font, gid), OutlineGlyph { path, bounds, advance });
                                    (count, bounds)
                                } else {
                                    face.print_fill_bounds_at_upem(u32::from(gid), limit)?
                                };
                                shape_budget = shape_budget.checked_sub(commands)?;
                                let raw = if uses[font] == PrintFace::Embed { sfnt.glyph_bounding_box(GlyphId(gid)) } else { None };
                                *e.insert((raw, fill))
                            }
                        };
                        let g = Glyph {
                            continues_run: false,
                            face: font,
                            gid,
                            cmap_char,
                            x,
                            y,
                            size,
                        };
                        if cmap_char == ' ' {
                            if fill.is_some() || (synth_bold && raw.is_some()) { return None; }
                            stream.blank(g, !block && !synth_bold, outline, &mut words)?;
                            continue;
                        }
                        let raw = if uses[font] == PrintFace::Embed { Some(raw?) } else { None };
                        let mut rect = placed_fill_bounds(raw, fill?, [x, y], size, sfnt.units_per_em(), native_view)?;
                        if synth_bold {
                            let outset = size * 0.03 * 4.0;
                            rect = rect.expanded(outset, outset);
                        }
                        stream.ink(g, rect, !block && !synth_bold, source_edges.map(|edges| edges.before));
                    }
                    if next != text.len() { return None; }
                    stream.previous_after = source_edges.is_some_and(|edges| edges.after);
                }
                _ => return None,
            }
            if blockers.len() + words.len() > 4096 {
                return None;
            }
        }
    }
    stream.finish(&mut words);
    // Group only certified fragments. Keep separate physical runs, coordinates and PDF objects.
    let mut refused_groups = vec![false; words.len()];
    let mut group = 0;
    for (i, word) in words.iter_mut().enumerate() {
        if !word.wraps_previous { group = i; }
        word.group = group;

    }
    let strict_words = words.iter().any(|word| word.omit);
    for word in &words { refused_groups[word.group] |= word.omit || (strict_words && !word.source_whole); }
    // Omitted glyphs still occlude accepted ink. Clear the next space so it cannot
    // bridge an omitted source word, even when both neighbours are on one line.
    let mut gap = false;
    words.retain_mut(|word| {
        if refused_groups[word.group] {
            blockers.append(&mut word.rects);
            gap = true;
            false
        } else {
            if gap { word.space_before = None; word.unavailable_space = false; }
            gap = false;
            true
        }
    });
    if words.len().checked_add(blockers.len())? > 4096 || words.is_empty() { return None; }
    let width = output.width.min(target);
    let height = (u64::from(output.height) * u64::from(width) / u64::from(output.width)) as u32;
    let paper = wordcraft_render::RenderOptions::default().paper_of(doc);
    let wordcraft_doc::Rgb(r, g, b) = paper;
    let bg = [r, g, b];
    let mut points: Vec<Vec<(u16, u16)>> =
        words.iter().map(|w| vec![(0, 0); w.glyphs.len()]).collect();
    let rects = words.iter().map(|w| w.rects.clone()).collect::<Vec<_>>();
    let mut repeat_widths = BTreeMap::new();
    let mut admitted = visible_words(
        &rects,
        &blockers,
        [page.w, page.h],
        [width as usize, height as usize],
        [output.width as usize, output.height as usize],
        bg,
        |wi, left, right| {
            let a = &words[wi].glyphs[left];
            let b = &words[wi].glyphs[right];
            if a.face != b.face || a.gid != b.gid || a.cmap_char != b.cmap_char || a.size != b.size || a.y != b.y { return false; }
            let face = faces[a.face];
            let width = repeat_widths.entry((a.face, a.gid)).or_insert_with(|| {
                let limit = shape_budget.min(512);
                if limit == 0 { return None; }
                let result = if let Some(shape) = outlines.get(&(a.face, a.gid)) {
                    let n = shape.path.elements().len();
                    (n <= limit).then(|| wordcraft_fonts::FontFace::print_cached_scanline_width(&shape.path))
                        .flatten().map(|width| (n, width))
                } else {
                    face.print_scanline_width_at_upem(u32::from(a.gid), limit)
                };
                // A failed or capped secondary draw still consumes the reserved work.
                shape_budget -= result.map_or(limit, |(commands, _)| commands);
                result.map(|(_, width)| width)
            });
            width.is_some_and(|width| separated_repeat(a, b, face, width, native_view))
        },
        |_, _, x, y| {
            let sx = ((2 * x + 1) * output.width as usize / (2 * width as usize))
                .min(output.width as usize - 1);
            let sy = ((2 * y + 1) * output.height as usize / (2 * height as usize))
                .min(output.height as usize - 1);
            let i = (sy * output.width as usize + sx) * 4;
            let p = &output.pixels[i..i + 4];
            if p[3] != 255 {
                return bg;
            }
            [p[0], p[1], p[2]]
        },
        |wi, gi, x, y| points[wi][gi] = (x as u16, y as u16),
        &mut cancel,
    )?;
    // Both choices use the same geometric result and exact raster witnesses. A
    // fallback discards whole words touching an unencodable outline; it never
    // retains a CID prefix of a mixed word or maps an omitted outline to a font.
    // Only a failed typed fragment with a known incomplete token creates this
    // additional ambiguity. A rejected complete word or a pure CID page does not.
    let lost_typed_fragment = words.iter().zip(&admitted).any(|(w, ok)| !*ok && !w.source_whole
        && w.glyphs.iter().any(|g| uses[g.face] == PrintFace::Outline));
    for (word, ok) in words.iter().zip(&admitted) { refused_groups[word.group] |= !ok; }
    for (word, ok) in words.iter().zip(&mut admitted) { *ok &= !refused_groups[word.group]; }
    let collect = |cid_only: bool, cancel: &mut dyn FnMut() -> bool| {
        // A missing structural separator can disqualify a word only when the
        // preceding word survives on this physical run. Capture that dependency
        // before writing so an omitted first fragment also withholds its siblings.
        let mut rejected = refused_groups.clone();
        let mut previous = None;
        for (i, w) in words.iter().enumerate() {
            if cancel() { return None; }
            if rejected[w.group] { previous = None; continue; }
            let fallback_ok = !cid_only || (w.source_whole && w.glyphs.iter().all(|g| uses[g.face] == PrintFace::Embed));
            let missing_gap = previous == Some(w.run) && (w.unavailable_space || (cid_only &&
                w.space_before.as_ref().is_some_and(|g| uses[g.face] != PrintFace::Embed)));
            if !admitted[i] || !fallback_ok || (lost_typed_fragment && !w.source_whole) || missing_gap {
                rejected[w.group] = true;
                previous = None;
            } else { previous = Some(w.run); }
        }
        let mut glyphs = Vec::new();
        let mut witnesses = Vec::new();
        let mut previous = None;
        for (i, w) in words.iter().enumerate() {
            if cancel() { return None; }
            if rejected[w.group] { previous = None; continue; }
            let mut joins = false;
            if previous == Some(w.run) {
                if let Some(mut space) = w.space_before.clone() {
                    space.continues_run = true;
                    glyphs.push(space);
                    joins = true;
                }
            }
            for g in &w.glyphs {
                let mut glyph = g.clone();
                glyph.continues_run = joins;
                glyphs.push(glyph);
                joins = true;
            }
            witnesses.extend_from_slice(&points[i]);
            previous = Some(w.run);
        }
        (!glyphs.is_empty()).then_some((glyphs, witnesses))
    };
    let (mut glyphs, mut witnesses) = collect(stream.cid_only, &mut cancel)?;
    let paper = [page.w, page.h];
    // A preferred CID font is reusable only for the exact same ordered source
    // (GID, Unicode) entries. Omitted words cannot leave a stale map or subset.
    let mut cid_cache = BTreeMap::new();
    if glyphs.iter().any(|g| uses[g.face] == PrintFace::Outline) {
        let mut stopped = false;
        let mut check = || { stopped |= cancel(); stopped };
        if let Some(typed) = prepare_outlines(&faces, &uses, &outlines, &glyphs, witnesses.len(), paper, &mut check) {
            if let Some(bytes) = encode(index, [width,height], paper, bg, &faces, Some(typed), &glyphs,
                &witnesses, &mut cid_cache, &mut shape_budget, &mut check) { return Some(bytes); }
        }
        if stopped { return None; }
        (glyphs, witnesses) = collect(true, &mut cancel)?;
    }
    encode(index, [width,height], paper, bg, &faces, None, &glyphs,
        &witnesses, &mut cid_cache, &mut shape_budget, &mut cancel)
}

/// For identical outlines at the same scale and baseline, the pen translation
/// must exceed the widest filled scanline plus floating-point roundoff. Separate
/// padded pixel witnesses establish each glyph's contribution after filtering.
fn separated_repeat(first: &Glyph, second: &Glyph, face: FaceRef, width: f64, view: crate::RasterView) -> bool {
    let upem = face.upem as u16;
    if upem == 0 || f64::from(upem) != face.upem { return false; }
    let actual = device_glyph_scale(first.size, upem, view).0;
    let nominal = view.scale_x * f64::from(first.size / f32::from(upem));
    let scale = actual.max(nominal);
    let distance = view.scale_x * (f64::from(second.x) - f64::from(first.x));
    let magnitude = view.scale_x * f64::from(first.x.abs().max(second.x.abs())) + view.x.abs() + scale * 65536.0;
    // This proves separation of the continuous source fills. Antialiasing may blend
    // edges in one raster cell. visible_words separately requires an observed ink
    // sample for each glyph outside every sibling's padded raster support.
    distance > width * scale + 8.0 * f64::from(f32::EPSILON) * magnitude
}

fn verified_static_metrics(source: &Face<'_>, subset: &Face<'_>, closed_map: &subsetter::GlyphRemapper,
    cancel: &mut dyn FnMut() -> bool) -> Option<()> {
    if source.units_per_em() != subset.units_per_em() { return None; }
    for original in closed_map.remapped_gids() {
        if cancel() { return None; }
        let a = GlyphId(original); let b = GlyphId(closed_map.get(original)?);
        if source.glyph_hor_advance(a)? != subset.glyph_hor_advance(b)?
            || source.glyph_hor_side_bearing(a)? != subset.glyph_hor_side_bearing(b)? { return None; }
    }
    Some(())
}

struct OutlineGlyph {
    path: kurbo::BezPath, // painter UPEM geometry in page y-down coordinates
    bounds: Option<kurbo::Rect>,
    advance: Option<f32>,
}

type OutlineCache = BTreeMap<(usize, u16), OutlineGlyph>;
type CodeMap = BTreeMap<(usize, u16, char), (u8, u16)>;

fn source_outline_permitted(face: FaceRef, cancel: &mut impl FnMut() -> bool) -> Option<bool> {
    // Roboto Classic, Copyright 2011 The Roboto Project Authors, SIL OFL 1.1.
    // Type 3 stores the outlines without the source SFNT's name/license table.
    // Other nondefault instances keep the measured blocker behavior.
    const ROBOTO: [u8; 32] = [0x9e,0x15,0x7d,0x5f,0xf7,0x0a,0xe5,0x2c,0xc8,0xc5,0x27,0xb3,0x6e,0x89,0xd9,0xb3,
        0xc6,0x9c,0x6c,0x81,0x4d,0xa7,0x9f,0xa6,0x23,0x7a,0x0b,0xf0,0x89,0x5a,0xbc,0x7c];
    let coords = face.font().normalized_coords();
    if face.data().len() != 2_411_308 || coords.len() != 3
        || [coords[0].to_bits(), coords[1].to_bits(), coords[2].to_bits()] != [11102, 0, 0] { return Some(false); }
    let mut hash = Sha256::new();
    for chunk in face.data().chunks(65536) {
        if cancel() { return None; }
        hash.update(chunk);
    }
    Some(hash.finalize()[..] == ROBOTO)
}

fn outline_units(out: &mut Vec<u8>, value: f64) -> Option<()> {
    if !(-131072.0..=131072.0).contains(&value) { return None; }
    out.extend((value as f32).to_be_bytes());
    Some(())
}

fn write_outline_font(out: &mut Vec<u8>, face: FaceRef, original: usize, resource: u8,
    glyphs: &[Glyph], shapes: &OutlineCache, page: [f32; 2], limit: usize, wire_commands: &mut usize, codes: &mut CodeMap, cancel: &mut impl FnMut() -> bool) -> Option<()> {
    use kurbo::PathEl;
    let (em, ascent, depth, cap, _) = face.declared_typography()?;
    let cap = cap?;
    if !(16.0..=16384.0).contains(&em) || em != f64::from(em as u16) || ascent <= 0.0 || depth < 0.0 || cap <= 0.0 { return None; }
    let mut entries = Vec::new();
    for g in glyphs.iter().filter(|g| g.face == original) {
        if cancel() { return None; }
        if !(0.0..=page[0]).contains(&g.x) || !(0.0..=page[1]).contains(&g.y) { return None; }
        if let Some(r) = shapes.get(&(original, g.gid))?.bounds {
            // Kotlin independently reconstructs extrema from the f32 commands,
            // then uses the outward union with the wire box, allowing one f32 ULP.
            let lo = |v: f64| f64::from((v as f32).next_down());
            let hi = |v: f64| f64::from((v as f32).next_up());
            let k = f64::from(g.size) / em;
            if f64::from(g.x) + k * lo(r.x0) < 0.0 || f64::from(g.x) + k * hi(r.x1) > f64::from(page[0])
                || f64::from(g.y) + k * lo(r.y0) < 0.0 || f64::from(g.y) + k * hi(r.y1) > f64::from(page[1]) { return None; }
        }
        let key = (original, g.gid, g.cmap_char);
        if codes.contains_key(&key) { continue; }
        let code = u8::try_from(entries.len()+1).ok()?;
        codes.insert(key, (resource, u16::from(code)));
        entries.push(g);
    }
    if out.len().checked_add(15)? > limit || !entries.iter().any(|g| g.cmap_char != ' ') { return None; }
    out.extend((em as u16).to_be_bytes());
    for value in [ascent, -depth, cap] { outline_units(out, value)?; }
    out.push(entries.len() as u8);
    for g in entries {
        let shape = shapes.get(&(original,g.gid))?;
        let path = shape.path.elements();
        *wire_commands = wire_commands.checked_sub(path.len())?;
        if out.len().checked_add(32)? > limit { return None; }
        let advance = shape.advance?;
        if (g.cmap_char == ' ') != path.is_empty() || advance < 0.0 || f64::from(advance)*1000.0/em > 32767.0 { return None; }
        out.extend(g.gid.to_be_bytes());
        outline_units(out, f64::from(advance))?;
        write_cid_text(out, g.cmap_char);
        let bounds = shape.bounds.map_or([0.0;4], |r| [r.x0,-r.y1,r.x1,-r.y0]);
        for v in bounds { outline_units(out, v)?; }
        out.extend((path.len() as u16).to_be_bytes());
        let mut open = false;
        let mut segments = 0usize;
        for el in path {
            if cancel() { return None; }
            let bytes = match el { PathEl::MoveTo(_) | PathEl::LineTo(_) => 9,
                PathEl::QuadTo(_,_) => 17, PathEl::CurveTo(_,_,_) => 25, PathEl::ClosePath => 1 };
            if out.len().checked_add(bytes)? > limit { return None; }
            let mut point = |p: kurbo::Point, opcode: Option<u8>| -> Option<()> {
                if let Some(op) = opcode { out.push(op); }
                // skrifa supplied exact f32 controls to the checked UPEM pen.
                if f64::from(p.x as f32) != p.x || f64::from(p.y as f32) != p.y { return None; }
                outline_units(out, p.x)?; outline_units(out, -p.y)
            };
            match *el {
                PathEl::MoveTo(p) if !open => { point(p,Some(0))?; open=true; segments=0; }
                PathEl::LineTo(p) if open => { point(p,Some(1))?; segments+=1; }
                PathEl::QuadTo(a,b) if open => { point(a,Some(2))?; point(b,None)?; segments+=1; }
                PathEl::CurveTo(a,b,c) if open => { point(a,Some(3))?; point(b,None)?; point(c,None)?; segments+=1; }
                PathEl::ClosePath if open && segments > 0 => { out.push(4); open=false; }
                _ => return None,
            }
        }
        if open { return None; }
    }
    Some(())
}

struct OutlineResources {
    records: BTreeMap<usize, Vec<u8>>,
    codes: CodeMap,
}

/// Prepare the optional records before invoking the CID subset verifier. This lets
/// an unencodable outline fall back to complete CID words without walking either
/// font again. The combined writer charges exact CID and outline byte lengths.
fn prepare_outlines(faces: &[FaceRef], uses: &[PrintFace; 8], shapes: &OutlineCache,
    glyphs: &[Glyph], witnesses: usize, page: [f32; 2], cancel: &mut impl FnMut() -> bool) -> Option<OutlineResources> {
    let used: Vec<_> = (0..faces.len()).filter(|&i| glyphs.iter().any(|g| g.face == i)).collect();
    let mut room = (4 * 1024 * 1024usize).checked_sub(33 + 4*witnesses + used.len() + 2 + 15*glyphs.len())?;
    let mut resources = OutlineResources { records: BTreeMap::new(), codes: BTreeMap::new() };
    let mut commands = 65536usize;
    for (resource, original) in used.into_iter().enumerate() {
        if uses[original] != PrintFace::Outline { continue; }
        let mut record = Vec::new();
        write_outline_font(&mut record, faces[original], original, resource as u8,
            glyphs, shapes, page, room, &mut commands, &mut resources.codes, cancel)?;
        room = room.checked_sub(record.len())?;
        resources.records.insert(original, record);
    }
    Some(resources)
}

fn encode(
    index: u32,
    raster: [u32; 2],
    page: [f32; 2],
    bg: [u8; 3],
    faces: &[FaceRef],
    resources: Option<OutlineResources>,
    glyphs: &[Glyph],
    witnesses: &[(u16, u16)],
    cid_cache: &mut BTreeMap<usize, (Vec<(u16,char)>, Vec<u8>, usize)>,
    shape_budget: &mut usize,
    cancel: &mut dyn FnMut() -> bool,
) -> Option<Vec<u8>> {
    let resource_limit = (4 * 1024 * 1024usize).checked_sub(2 + 15 * glyphs.len())?;
    let typed = resources.is_some();
    let mut extra = 0usize;
    let mut out = if typed { b"WPT3" } else { b"WPT2" }.to_vec();
    out.extend(index.to_be_bytes());
    for n in raster {
        out.extend(n.to_be_bytes());
    }
    for n in page {
        out.extend(n.to_be_bytes());
    }
    out.extend([0, bg[0], bg[1], bg[2]]);
    out.extend((witnesses.len() as u32).to_be_bytes());
    for &(x, y) in witnesses {
        out.extend(x.to_be_bytes());
        out.extend(y.to_be_bytes());
    }
    let used = faces
        .iter()
        .enumerate()
        .filter(|(i, _)| glyphs.iter().any(|g| g.face == *i))
        .collect::<Vec<_>>();
    out.push(used.len() as u8);
    let OutlineResources { mut records, codes: mut assignments } = resources.unwrap_or_else(||
        OutlineResources { records: BTreeMap::new(), codes: BTreeMap::new() });
    for (resource, (original, face)) in used.into_iter().enumerate() {
        if cancel() {
            return None;
        }
        if typed {
            let record = records.remove(&original);
            out.push(u8::from(record.is_some()));
            extra += 1;
            if let Some(record) = record {
                extra += record.len();
                if out.len().checked_add(record.len())? > resource_limit { return None; }
                out.extend(record);
                continue;
            }
        }
        let mut seen = std::collections::BTreeSet::new();
        let keys: Vec<_> = glyphs.iter().filter(|g| g.face == original)
            .map(|g| (g.gid,g.cmap_char)).filter(|k| seen.insert(*k)).collect();
        if let Some((old, record, font_len)) = cid_cache.remove(&original) {
            if old == keys {
                if out.len().checked_sub(extra)?.checked_add(font_len)? > 3_800_000 { return None; }
                for (i,(gid,label)) in keys.into_iter().enumerate() {
                    assignments.insert((original,gid,label), (resource as u8,(i+1) as u16));
                }
                if out.len().checked_add(record.len())? > resource_limit { return None; }
                out.extend(record);
                continue;
            }
        }
        let record_start = out.len();
        let mut mapper = subsetter::GlyphRemapper::new();
        let mut cids = Vec::new();
        let sfnt = Face::parse(face.data(), 0).ok()?;
        let scale = 1000. / f64::from(sfnt.units_per_em());
        let metric = |value: i16| i16::try_from((f64::from(value) * scale).round() as i32).ok();
        for glyph in glyphs.iter().filter(|g| g.face == original) {
            let key = (original, glyph.gid, glyph.cmap_char);
            if assignments.contains_key(&key) {
                continue;
            }
            let cid = u16::try_from(cids.len() + 1).ok()?;
            assignments.insert(key, (resource as u8, cid));
            let gid = mapper.remap(glyph.gid);
            let advance = u16::try_from(
                (f64::from(sfnt.glyph_hor_advance(GlyphId(glyph.gid))?) * scale).round() as i32,
            )
            .ok()?;
            cids.push((gid, advance, glyph.cmap_char));
        }
        let variable = sfnt.raw_face().table(ttf_parser::Tag::from_bytes(b"fvar")).is_some();
        let (subset, closed_map) = if variable {
            subsetter::subset_verified_default_document_face(face.data(), &mapper, &mut *cancel, |data, map, check| {
                let gids = map.remapped_gids().zip(0u16..);
                face.verify_default_print_subset(data, gids, shape_budget, check).is_some()
            })
        } else {
            subsetter::subset_static_document_face(face.data(), &mapper, &mut *cancel)
        }.ok()?;
        if subset.len() > 2_097_152 || out.len().checked_sub(extra)?.checked_add(subset.len())? > 3_800_000 {
            return None;
        }
        let parsed = Face::parse(&subset, 0).ok()?;
        verified_static_metrics(&sfnt, &parsed, &closed_map, cancel)?;
        if cids
            .iter()
            .any(|(gid, _, _)| *gid == 0 || *gid >= parsed.number_of_glyphs())
        {
            return None;
        }
        let name = sfnt
            .names()
            .into_iter()
            .find(|n| n.name_id == ttf_parser::name_id::POST_SCRIPT_NAME && n.is_unicode())?
            .to_string()?;
        if name.is_empty()
            || name.len() > 63
            || !name
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
        {
            return None;
        }
        let digest = Sha256::digest(&subset);
        let tag: String = digest[..6]
            .iter()
            .map(|b| char::from(b'A' + b % 26))
            .collect();
        let name = format!("{tag}+{name}");
        out.push(name.len() as u8);
        out.extend(name.bytes());
        let rect = sfnt.global_bounding_box();
        let ascent = metric(sfnt.ascender())?;
        let descent = metric(sfnt.descender())?;
        let cap = metric(sfnt.capital_height().unwrap_or(sfnt.ascender()))?;
        if ascent <= 0 || descent > 0 || cap <= 0 {
            return None;
        }
        for n in [
            metric(rect.x_min)?,
            metric(rect.y_min)?,
            metric(rect.x_max)?,
            metric(rect.y_max)?,
            ascent,
            descent,
            cap,
        ] {
            out.extend(n.to_be_bytes());
        }
        out.push(32);
        out.extend((subset.len() as u32).to_be_bytes());
        let font_len = subset.len();
        out.extend(subset);
        out.extend((cids.len() as u16).to_be_bytes());
        for (gid, advance, cmap_char) in cids {
            out.extend(gid.to_be_bytes());
            out.extend(advance.to_be_bytes());
            write_cid_text(&mut out, cmap_char);
        }
        if typed { cid_cache.insert(original,(keys,out[record_start..].to_vec(),font_len)); }
    }
    if out.len() > resource_limit { return None; }
    out.extend((glyphs.len() as u16).to_be_bytes());
    for g in glyphs {
        if cancel() { return None; }
        let &(font, cid) = assignments.get(&(g.face, g.gid, g.cmap_char))?;
        out.push(font | if g.continues_run { 0x80 } else { 0 });
        out.extend(cid.to_be_bytes());
        for n in [g.x, g.y, g.size] {
            out.extend(n.to_be_bytes());
        }
    }
    (out.len() <= 4 * 1024 * 1024).then_some(out)
}

#[cfg(test)]
mod static_embedding_tests {
    use super::*;
    use std::sync::Arc;
    use wordcraft_fonts::FontFace;

    const FONT: &[u8] = include_bytes!("../../vendor/wordcraft/assets/fonts/JetBrainsMono-Regular.ttf");
    fn handle(data: Vec<u8>) -> FaceRef {
        let f = FontFace::from_exact_bytes(Arc::new(data), 0, &[]).unwrap();
        FaceRef::of(&Arc::new(f))
    }
    fn table_offset(data: &[u8], tag: &[u8; 4]) -> usize {
        let f = Face::parse(data, 0).unwrap();
        let rec = f.raw_face().table_records.into_iter().find(|r| r.tag == ttf_parser::Tag::from_bytes(tag)).unwrap();
        rec.offset as usize
    }

    #[test]
    fn independent_static_buffer_preserves_all_names_permissions_and_metrics() {
        let f = handle(FONT.to_vec());
        assert!(!known_synthesis_blocker(f));
        assert_eq!(print_face(f), Some(PrintFace::Embed));
        let original = Face::parse(f.data(), 0).unwrap();
        let mut mapper = subsetter::GlyphRemapper::new();
        for ch in [' ', 'A', 'é'] { mapper.remap(original.glyph_index(ch).unwrap().0); }
        let (bytes, closure) = subsetter::subset_static_document_face(f.data(), &mapper, || false).unwrap();
        assert!(bytes.len() < f.data().len());
        let subset = Face::parse(&bytes, 0).unwrap();
        for t in [b"OS/2", b"name"] {
            let tag = ttf_parser::Tag::from_bytes(t);
            assert_eq!(original.raw_face().table(tag).unwrap(), subset.raw_face().table(tag).unwrap());
        }
        for gid in closure.remapped_gids() {
            let a = GlyphId(gid); let b = GlyphId(closure.get(gid).unwrap());
            assert_eq!(original.glyph_hor_advance(a), subset.glyph_hor_advance(b));
            assert_eq!(original.glyph_hor_side_bearing(a), subset.glyph_hor_side_bearing(b));
        }
        assert!(subsetter::subset_static_document_face(f.data(), &mapper, || true).is_err());
    }

    #[test]
    fn near_uniform_transform_uses_absorbed_device_size_and_original_pen_scale() {
        let upem = 1000;
        let size = 333.125f32;
        let pen = [16.25, 96.75];
        let raw = ttf_parser::Rect { x_min: 0, y_min: 0, x_max: 1, y_max: 1 };
        let ink = kurbo::Rect::new(-500., -330., 900., 800.);
        for (sx, sy) in [(1.1, 1.1), (1.0002, 1.), (1.0003, 1.), (2., 1.5)] {
            let view = crate::RasterView { scale_x: sx, scale_y: sy, x: 0., y: 0., width: 2000, height: 2000 };
            let result = placed_fill_bounds(Some(raw), ink, pen, size, upem, view).unwrap();
            let view_scale = kurbo::Affine::scale_non_uniform(sx, sy);
            let positioned = view_scale * kurbo::Point::new(f64::from(pen[0]), f64::from(pen[1]));
            let (effective, draw_size) = if (sx - sy).abs() <= 1. / 4096. {
                (kurbo::Affine::IDENTITY, size * sy as f32)
            } else { (view_scale, size) };
            let draw = (kurbo::Affine::translate(positioned.to_vec2()) * effective)
                .pre_scale(f64::from(draw_size / f32::from(upem)));
            for corner in [ink.origin(), kurbo::Point::new(ink.x1, ink.y1)] {
                let native = draw * corner;
                let (x, y) = (native.x / sx, native.y / sy);
                assert!((f64::from(result.left)..=f64::from(result.right)).contains(&x));
                assert!((f64::from(result.top)..=f64::from(result.bottom)).contains(&y));
                let edge_x = if corner.x == ink.x0 { result.left } else { result.right };
                let edge_y = if corner.y == ink.y0 { result.top } else { result.bottom };
                assert!((f64::from(edge_x) - x).abs() <= f64::from(edge_x.next_up() - edge_x));
                assert!((f64::from(edge_y) - y).abs() <= f64::from(edge_y.next_up() - edge_y));
            }
        }
    }

    #[test]
    fn malformed_and_nonzero_declarations_never_generate_an_embedded_font() {
        let fs = table_offset(FONT, b"OS/2") + 8;
        let mapper = subsetter::GlyphRemapper::new();
        for value in [1u16, 2, 4, 6, 8, 0x100, 0x200, 0x8000] {
            let mut reject = FONT.to_vec();
            reject[fs..fs + 2].copy_from_slice(&value.to_be_bytes());
            assert_eq!(print_face(handle(reject.clone())), None);
            assert!(subsetter::subset_static_document_face(&reject, &mapper, || false).is_err());
        }
        let mut bad_names = FONT.to_vec();
        let name = table_offset(FONT, b"name");
        bad_names[name + 4..name + 6].copy_from_slice(&[0, 0]);
        assert!(subsetter::subset_static_document_face(&bad_names, &mapper, || false).is_err());
    }

    fn with_extra_table(base: &[u8], tag: [u8; 4], extra: Vec<u8>) -> Vec<u8> {
        fn checksum(bytes: &[u8]) -> u32 {
            bytes.chunks(4).fold(0u32, |sum, chunk| {
                let mut word = [0; 4]; word[..chunk.len()].copy_from_slice(chunk);
                sum.wrapping_add(u32::from_be_bytes(word))
            })
        }
        let raw = ttf_parser::RawFace::parse(base, 0).unwrap();
        let mut tables = BTreeMap::new();
        for rec in raw.table_records {
            let mut bytes = raw.table(rec.tag).unwrap().to_vec();
            if rec.tag.to_bytes() == *b"head" { bytes[8..12].fill(0); }
            assert!(tables.insert(rec.tag.to_bytes(), bytes).is_none());
        }
        assert!(tables.insert(tag, extra).is_none());
        let count = u16::try_from(tables.len()).unwrap();
        let selector = count.ilog2() as u16;
        let search = (1u16 << selector) * 16;
        let mut result = vec![0u8; 12 + tables.len() * 16];
        result[..4].copy_from_slice(&[0, 1, 0, 0]);
        for (i, value) in [count, search, selector, count * 16 - search].into_iter().enumerate() {
            result[4+2*i..6+2*i].copy_from_slice(&value.to_be_bytes());
        }
        for (i, (tag, bytes)) in tables.into_iter().enumerate() {
            let entry = 12 + i*16; let offset = result.len();
            result[entry..entry+4].copy_from_slice(&tag);
            for (j, value) in [checksum(&bytes), offset as u32, bytes.len() as u32].into_iter().enumerate() {
                result[entry+4+j*4..entry+8+j*4].copy_from_slice(&value.to_be_bytes());
            }
            result.extend(bytes); result.resize(result.len().next_multiple_of(4),0);
        }
        let at = table_offset(&result,b"head") + 8;
        let adjustment = 0xb1b0_afbau32.wrapping_sub(checksum(&result));
        result[at..at+4].copy_from_slice(&adjustment.to_be_bytes());
        assert_eq!(checksum(&result), 0xb1b0_afba);
        result
    }

    #[test]
    fn only_the_painted_default_can_use_a_verified_base_subset() {
        // One wght axis on the existing upright OFL face. Actual interpolation
        // and backend parity use the separately retained genuine Inter variable font.
        const SERIF: &[u8] = include_bytes!("../../vendor/wordcraft/assets/fonts/SourceSerif4-Regular.ttf");
        let mut axis = vec![0, 1, 0, 0, 0, 16, 0, 2, 0, 1, 0, 20, 0, 0, 0, 8];
        axis.extend(b"wght");
        for value in [100i32, 400, 900] { axis.extend((value << 16).to_be_bytes()); }
        axis.extend([0, 0, 1, 0]);
        let data = Arc::new(with_extra_table(SERIF, *b"fvar", axis));
        let face = |weight| FaceRef::of(&Arc::new(FontFace::from_exact_bytes(
            data.clone(), 0, &[(*b"wght", weight)]).unwrap()));
        let normal = face(400.0);
        let bold = face(700.0);
        assert_ne!(normal, bold);
        assert_eq!(print_face(normal), Some(PrintFace::Embed));
        assert_eq!(print_face(bold), Some(PrintFace::Block));
        let src = Face::parse(&data, 0).unwrap();
        let mut mapper = subsetter::GlyphRemapper::new();
        for ch in ['A', 'é', ' '] { mapper.remap(src.glyph_index(ch).unwrap().0); }
        assert!(subsetter::subset_static_document_face(&data, &mapper, || false).is_err());
        let (bytes, map) = subsetter::subset_verified_default_document_face(&data, &mapper, || false,
            |bytes, map, cancel| normal.verify_default_print_subset(bytes, map.remapped_gids().zip(0u16..),
                &mut 65536, cancel).is_some()).unwrap();
        let dst = Face::parse(&bytes, 0).unwrap();
        assert!(dst.raw_face().table(ttf_parser::Tag::from_bytes(b"fvar")).is_none());
        for tag in [b"name", b"OS/2"] {
            let tag = ttf_parser::Tag::from_bytes(tag);
            assert_eq!(src.raw_face().table(tag).unwrap(), dst.raw_face().table(tag).unwrap());
        }
        let verify = |face: FaceRef, bytes: &[u8], mut room: usize, stopped| {
            face.verify_default_print_subset(bytes, map.remapped_gids().zip(0u16..), &mut room, &mut || stopped)
        };
        assert!(verify(bold, &bytes, 65536, false).is_none());
        assert!(verify(normal, &bytes, 0, false).is_none());
        assert!(verify(normal, &bytes, 65536, true).is_none());
        let mut changed = bytes.clone();
        let advance = table_offset(&changed, b"hmtx");
        changed[advance + 1] ^= 1;
        assert!(verify(normal, &changed, 65536, false).is_none());
        let mut restricted = data.as_ref().clone();
        let fs = table_offset(&restricted, b"OS/2") + 8;
        restricted[fs + 1] = 4;
        assert_eq!(print_face(handle(restricted.clone())), None);
        assert!(subsetter::subset_verified_default_document_face(&restricted, &mapper, || false, |_,_,_| true).is_err());
    }

    #[test]
    fn a_large_unreferenced_sfont_table_does_not_change_the_embedded_subset() {
        let data = with_extra_table(FONT, *b"TST0", vec![0; 2_097_152]);
        assert!(data.len() > 2_097_152 && print_face(handle(data.clone())) == Some(PrintFace::Embed));
        let font = Face::parse(FONT,0).unwrap();
        let mut map = subsetter::GlyphRemapper::new();
        for c in ['A','é',' '] { map.remap(font.glyph_index(c).unwrap().0); }
        let expected = subsetter::subset_static_document_face(FONT,&map,|| false).unwrap();
        let actual = subsetter::subset_static_document_face(&data,&map,|| false).unwrap();
        assert_eq!(actual, expected);
    }

    #[test]
    fn serialized_advance_or_side_bearing_change_fails_real_metric_validation() {
        let source = Face::parse(FONT,0).unwrap();
        let mut mapper=subsetter::GlyphRemapper::new(); mapper.remap(source.glyph_index('é').unwrap().0);
        let (bytes,map)=subsetter::subset_static_document_face(FONT,&mapper,|| false).unwrap();
        assert!(verified_static_metrics(&source,&Face::parse(&bytes,0).unwrap(),&map,&mut ||false).is_some());
        let hmtx=table_offset(&bytes,b"hmtx");
        // GID zero has a full hMetric, including when every advance in this face is equal.
        for pos in [hmtx+1,hmtx+3] {
            let mut corrupt=bytes.clone(); corrupt[pos]^=1;
            let changed=Face::parse(&corrupt,0).unwrap();
            assert!(verified_static_metrics(&source,&changed,&map,&mut ||false).is_none());
        }
    }
    #[test]
    fn contiguous_shifted_faces_form_one_source_word_and_unknown_paint_withholds_it() {
        for publish_second in [true, false] {
            let mut stream = WordStream::default(); let mut words = Vec::new();
            let rect = InkRect { left: 1., right: 2., top: 1., bottom: 2. };
            let glyph = |face, ch, x, y| Glyph { face, gid: 1, cmap_char: ch,
                x, y, size: 12., continues_run: false };
            stream.begin(false, 10., &mut words).unwrap();
            stream.last_x = Some(7.);
            stream.ink(glyph(0,'H',7.,10.), rect, true, Some(true));
            stream.previous_after = false;
            stream.begin(true, 12., &mut words).unwrap();
            stream.last_x = Some(14.);
            stream.ink(glyph(1,'2',14.,12.), rect, publish_second, Some(false));
            stream.previous_after = true;
            stream.finish(&mut words);
            assert_eq!(words.len(), 1);
            assert_eq!(words[0].glyphs.iter().map(|g|g.cmap_char).collect::<String>(), "H2");
            assert_eq!(words[0].glyphs[1].y, 12.);
            assert!(words[0].source_whole);
            assert_eq!(words[0].omit, !publish_second);
            assert!(stream.begin(false, 12., &mut words).is_none());
        }
    }

    #[test]
    fn repeated_glyph_separation_requires_positive_native_clearance() {
        let face = handle(FONT.to_vec());
        let index = Face::parse(face.data(), 0).unwrap().glyph_index('f').unwrap().0;
        let (commands, width) = face.print_scanline_width_at_upem(u32::from(index), 512).unwrap();
        assert!(commands > 0 && width > 0.0);
        assert!(face.print_scanline_width_at_upem(u32::from(index), commands - 1).is_none());
        let view = crate::RasterView { scale_x: 2., scale_y: 2., x: 0., y: 0., width: 200, height: 200 };
        let glyph = |x| Glyph { continues_run: false, face: 0, gid: index, cmap_char: 'f', x, y: 50., size: 18. };
        let span = (18.0 * width / face.upem) as f32;
        assert!(!separated_repeat(&glyph(10.), &glyph(10.), face, width, view));
        assert!(!separated_repeat(&glyph(10.), &glyph(10. + span), face, width, view));
        assert!(!separated_repeat(&glyph(10.), &glyph(9.), face, width, view));
        assert!(separated_repeat(&glyph(10.), &glyph(10.125 + span), face, width, view));
        assert!(separated_repeat(&glyph(10.), &glyph(12. + span), face, width, view));
    }

}
