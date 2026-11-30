//! Reader-only projection. None means render the whole original page.
//! Takes a parsed document by shared reference; no paths, writes or bitmap operations.
mod page_tree;
mod images;
mod fonts;
use std::borrow::Cow;
use flate2::{Decompress, FlushDecompress, Status};
use lopdf::{content::{Content, Operation}, dictionary, Dictionary, Document, Object, Stream};

const STREAM_LIMIT: usize = 256 * 1024;
const IMAGE_LIMIT: usize = 4 * 1024 * 1024;

fn only(dict: &Dictionary, keys: &[&[u8]]) -> bool {
    dict.iter().all(|(key, _)| keys.contains(&key.as_slice()))
}
fn named(dict: &Dictionary, key: &[u8], expected: &[u8]) -> bool {
    dict.get(key).and_then(Object::as_name).ok() == Some(expected)
}
fn num(v: &Object) -> Option<f32> {
    let n = match v {
        Object::Integer(i) if i.unsigned_abs() <= 32768 => *i as f32,
        Object::Real(x) => *x,
        _ => return None,
    };
    (n.is_finite() && n.abs() <= 32768.0).then_some(n)
}
fn nums<const N: usize>(v: &[Object]) -> Option<[f32; N]> {
    if v.len() != N { return None }
    let mut out = [0.0; N];
    for (slot, value) in out.iter_mut().zip(v) { *slot = num(value)?; }
    Some(out)
}
fn rgb(op: &str, color: [u8; 3]) -> Operation {
    Operation::new(op, color.iter().map(|c| Object::Real(f32::from(*c) / 255.0)).collect())
}

const PAPER_TILE_EDGE: i32 = 64;
const PAPER_PATTERN_NAME: &str = "AllDocPaper";

pub(super) fn valid_paper_roughness(roughness: u8) -> bool {
    // With a divisor of 1280 and a signed magnitude <= 128, 1..9 changes no sample.
    roughness == 0 || (10..=100).contains(&roughness)
}

fn install_paper_pattern(out: &mut Document, resources: &mut Dictionary, paper: [u8; 3],
    roughness: u8) {
    let edge = PAPER_TILE_EDGE;
    let mut pixels = Vec::with_capacity((edge * edge * 3) as usize);
    for y in 0..edge {
        for x in 0..edge {
            let hash = (x as u32).wrapping_mul(73856093) ^ (y as u32).wrapping_mul(19349663);
            let hash = (hash ^ (hash >> 13)).wrapping_mul(1274126177);
            let offset = ((hash >> 24) as i32 - 128) * i32::from(roughness) / 1280;
            pixels.extend(paper.map(|channel| (i32::from(channel) + offset).clamp(0, 255) as u8));
        }
    }
    let image = Stream::new(dictionary! {
        "Type" => Object::Name(b"XObject".to_vec()),
        "Subtype" => Object::Name(b"Image".to_vec()),
        "Width" => edge, "Height" => edge, "BitsPerComponent" => 8,
        "ColorSpace" => Object::Name(b"DeviceRGB".to_vec()),
        "Interpolate" => Object::Boolean(false),
    }, pixels);
    let tile_id = out.add_object(image);
    let content = format!("q {edge} 0 0 {edge} 0 0 cm /Tile Do Q\n").into_bytes();
    let pattern = Stream::new(dictionary! {
        "Type" => Object::Name(b"Pattern".to_vec()),
        "PatternType" => 1, "PaintType" => 1, "TilingType" => 1,
        "BBox" => Object::Array(vec![0.into(), 0.into(), edge.into(), edge.into()]),
        "XStep" => edge, "YStep" => edge,
        "Resources" => dictionary! { "XObject" => dictionary! { "Tile" => tile_id } },
    }, content);
    // This dictionary is reconstructed from allowed source resources and contains no Pattern.
    let pattern_id = out.add_object(pattern);
    let mut patterns = Dictionary::new();
    patterns.set(PAPER_PATTERN_NAME, pattern_id);
    resources.set("Pattern", patterns);
}

fn set_paper(ops: &mut Vec<Operation>, paper: [u8; 3], textured: bool) {
    if textured {
        ops.push(Operation::new("cs", vec![Object::Name(b"Pattern".to_vec())]));
        ops.push(Operation::new("scn", vec![Object::Name(PAPER_PATTERN_NAME.as_bytes().to_vec())]));
    } else {
        ops.push(rgb("rg", paper));
    }
}

// Accept exactly one complete zlib stream, with bounded input and output. A read
// returning zero is not proof that the checksum and end marker were consumed.
fn page_instructions(stream: &Stream, limit: usize) -> Option<Cow<'_, [u8]>> {
    let data = &stream.content;
    if !only(&stream.dict, &[b"Length", b"Filter"]) || data.len() > STREAM_LIMIT {
        return None;
    }
    if let Ok(length) = stream.dict.get(b"Length") {
        if length.as_i64().ok()? != data.len() as i64 { return None }
    }
    if stream.dict.get(b"Filter").is_err() { return (data.len() <= limit).then_some(Cow::Borrowed(data)) }
    if !named(&stream.dict, b"Filter", b"FlateDecode") { return None }
    let mut decoder = Decompress::new(true);
    let mut out = Vec::new();
    let mut block = [0u8; 8192];
    loop {
        let at = decoder.total_in() as usize;
        let before = decoder.total_out() as usize;
        let capacity = block.len().min(limit - before + 1);
        let status = decoder.decompress(&data[at..], &mut block[..capacity], FlushDecompress::None).ok()?;
        let after = decoder.total_out() as usize;
        if after > limit { return None }
        out.extend_from_slice(&block[..after - before]);
        if status == Status::StreamEnd {
            return (decoder.total_in() as usize == data.len()).then_some(Cow::Owned(out));
        }
        if decoder.total_in() as usize == at && after == before { return None }
    }
}

// Retain graphics/text state between streams. Require unambiguous lexical
// boundaries; never manufacture a separator inside a token, string or comment.
fn page_operations(src: &Document, contents: &Object) -> Option<Vec<Operation>> {
    let root = src.dereference(contents).ok()?.1;
    let parts = match root {
        Object::Array(parts) if !parts.is_empty() && parts.len() <= 32 => parts.as_slice(),
        Object::Stream(_) => std::slice::from_ref(root),
        _ => return None,
    };
    let mut encoded_left = STREAM_LIMIT;
    let mut decoded_left = STREAM_LIMIT;
    let mut operations = Vec::new();
    for (index, part) in parts.iter().enumerate() {
        let stream = src.dereference(part).ok()?.1.as_stream().ok()?;
        encoded_left = encoded_left.checked_sub(stream.content.len())?;
        let bytes = page_instructions(stream, decoded_left)?;
        decoded_left -= bytes.len();
        if index + 1 < parts.len() && !matches!(bytes.last(), Some(b'\n' | b'\r')) {
            return None
        }
        if bytes.windows(2).any(|p| p == b"BI") { return None }
        let parsed = Content::decode_strict(bytes.as_ref()).ok()?.operations;
        if parsed.len() > 16384 - operations.len() { return None }
        operations.extend(parsed);
    }
    Some(operations)
}

// Rebuild the supported fonts and opaque image resources in a fresh object namespace.
fn resources(src: &Document, dst: &mut Document, res: &Dictionary) -> Option<Dictionary> {
    if !only(res, &[b"Font", b"XObject", b"ProcSet"]) { return None }
    let mut result = Dictionary::new();
    let mut remaining = IMAGE_LIMIT;
    let mut font_budget = 8 * 1024 * 1024;
    for (kind, entries) in res.iter() {
        if kind.as_slice() == b"ProcSet" {
            let list=src.dereference(entries).ok()?.1.as_array().ok()?;
            if list.len()>5 || !list.iter().all(|v| matches!(v.as_name(),Ok(b"PDF"|b"Text"|b"ImageB"|b"ImageC"|b"ImageI"))) {return None}
            continue
        }
        let entries = src.dereference(entries).ok()?.1.as_dict().ok()?;
        if entries.len() > 32 { return None }
        let mut local = Dictionary::new();
        for (key, value) in entries.iter() {
            if key.len() > 127 { return None }
            let obj = src.dereference(value).ok()?.1;
            if kind.as_slice() == b"Font" {
                let d = obj.as_dict().ok()?;
                if !named(d,b"Subtype",b"Type1") {
                    let font=fonts::copy_font(src,dst,obj,&mut font_budget)?;
                    local.set(key.clone(),dst.add_object(font));
                    continue
                }
                if !only(d, &[b"Type", b"Subtype", b"BaseFont"]) || !named(d,b"Type",b"Font")
                    || !named(d,b"Subtype",b"Type1") || !named(d,b"BaseFont",b"Helvetica") { return None }
            } else {
                images::admit(obj.as_stream().ok()?, &mut remaining)?;
            }
            local.set(key.clone(), dst.add_object(obj.clone()));
        }
        result.set(kind.clone(), local);
    }
    Some(result)
}

// A closed interval in page space. Touching edges do not prove separation.
#[derive(Clone, Copy)]
struct Band { low: f32, high: f32 }

impl Band {
    const UNIT: Self = Self { low: 0.0, high: 1.0 };
    const UNKNOWN: Self = Self { low: f32::NEG_INFINITY, high: f32::INFINITY };

    fn union(self, other: Self) -> Self {
        Self { low: self.low.min(other.low), high: self.high.max(other.high) }
    }

    fn extent(origin: f32, scale: f32) -> Self {
        // Integral endpoints in the admitted operand range add exactly in f32.
        if origin.fract() != 0.0 || scale.fract() != 0.0 { return Self::UNKNOWN }
        Self { low: origin.min(origin + scale), high: origin.max(origin + scale) }
    }

    fn disjoint(self, other: Self) -> bool {
        self.high < other.low || other.high < self.low
    }

    fn clears_text(self, origin: f32, size: f32, right_ems: f64) -> bool {
        let origin = f64::from(origin);
        let size = f64::from(size);
        origin + right_ems * size < f64::from(self.low) || origin - size > f64::from(self.high)
    }
}

// One bounding box encloses every earlier Do, including restored graphics states.
// Gaps inside that box are intentionally unavailable for a separation proof.
#[derive(Clone, Copy)]
struct ImageBounds { x: Band, y: Band }

impl ImageBounds {
    const UNIT: Self = Self { x: Band::UNIT, y: Band::UNIT };
    const UNKNOWN: Self = Self { x: Band::UNKNOWN, y: Band::UNKNOWN };

    fn union(self, other: Self) -> Self {
        Self { x: self.x.union(other.x), y: self.y.union(other.y) }
    }

    fn clears_rect(self, [x, y, width, height]: [f32; 4]) -> bool {
        self.x.disjoint(Band::extent(x, width)) || self.y.disjoint(Band::extent(y, height))
    }

    fn from_matrix(matrix: [f32; 6]) -> Self {
        let [sx, b, c, sy, x, y] = matrix;
        if b != 0.0 || c != 0.0 || sx == 0.0 || sy == 0.0 { return Self::UNKNOWN }
        Self { x: Band::extent(x, sx), y: Band::extent(y, sy) }
    }
}

#[derive(Clone, Copy)]
enum Font { Helvetica(f32), Embedded }

#[derive(Clone, Copy)]
struct State {
    white_fill: bool,
    transformed: bool,
    image_bounds: ImageBounds,
    font: Option<Font>,
}

fn integral_position(value: f32) -> Option<f32> {
    (value.fract() == 0.0 && value.abs() <= 32768.0).then_some(value)
}

fn translate_position(origin: Option<f32>, delta: f32) -> Option<f32> {
    integral_position(origin? + integral_position(delta)?)
}

// Standard 14 Helvetica's FontBBox is [-166 -225 1000 931] in 1000-unit ems.
// The Adobe Helvetica AFM gives advances 222..1015 for StandardEncoding bytes
// 32..126. Round the maximum up to 65/64 em. A full em encloses the bearings
// at the first and last origins. Only a first Tj with a known X uses this bound.
// Horizontal shows and TJ adjustments preserve Y. Embedded metrics are unproved.
fn check_text_over_images(images: Option<ImageBounds>, state: State, baseline: Option<f32>,
    first_x: Option<f32>, bytes: &[u8]) -> Option<()> {
    let Some(images) = images else { return Some(()) };
    if bytes.is_empty() { return Some(()) }
    let Font::Helvetica(size) = state.font? else { return None };
    if state.transformed || !bytes.iter().all(|b| (b' '..=b'~').contains(b)) { return None }
    let clear_y = baseline.is_some_and(|y| images.y.clears_text(y, size, 1.0));
    let right_ems = 1.0 + (bytes.len() - 1) as f64 * (65.0 / 64.0);
    let clear_x = first_x.is_some_and(|x| images.x.clears_text(x, size, right_ems));
    (clear_y || clear_x).then_some(())
}
#[derive(Clone, Copy)]
enum Path { Rect([f32;4]), Line(bool) }

/// Narrow proof obtained only from valid authored source operands.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum ImmutableSourceReject { SourceColor }

pub(crate) enum Preparation {
    Applied(Document),
    ProvenImmutableSourceReject(ImmutableSourceReject),
    UnclassifiedFallback,
}

// Keep the original Option API for existing projection tests.
#[cfg(test)]
pub(crate) fn prepare_page(src: &Document, index: usize, paper: [u8;3], ink: [u8;3]) -> Option<Document> {
    match prepare_page_classified(src, index, paper, ink) {
        Preparation::Applied(doc) => Some(doc),
        _ => None,
    }
}

#[cfg(test)]
pub(crate) fn prepare_page_classified(src: &Document, index: usize, paper: [u8;3], ink: [u8;3]) -> Preparation {
    prepare_page_with_roughness(src, index, paper, ink, 0)
}

/// Project a supported page; all unclassified rejection retains authored colors.
pub(crate) fn prepare_page_with_roughness(src: &Document, index: usize, paper: [u8;3], ink: [u8;3],
    roughness: u8) -> Preparation {
    let mut proof = None;
    match prepare_page_inner(src, index, paper, ink, roughness, &mut proof) {
        Some(doc) => Preparation::Applied(doc),
        None => match proof {
            Some(reason) => Preparation::ProvenImmutableSourceReject(reason),
            None => Preparation::UnclassifiedFallback,
        },
    }
}

fn prepare_page_inner(src: &Document, index: usize, paper: [u8;3], ink: [u8;3],
    roughness: u8, proof: &mut Option<ImmutableSourceReject>) -> Option<Document> {
    if !valid_paper_roughness(roughness) { return None }
    if src.encryption_state.is_some() || src.trailer.get(b"Encrypt").is_ok() { return None }
    let selected = page_tree::select(src, index)?;
    let media = selected.media;
    let bounds = nums::<4>(media)?;
    if bounds[0] != 0.0 || bounds[1] != 0.0 || bounds[2] <= 0.0 || bounds[3] <= 0.0 { return None }
    let ops = page_operations(src, selected.contents)?;
    let mut out = Document::with_version("1.4");
    let mut res = resources(src,&mut out,selected.resources)?;
    let textured = roughness != 0;
    let resource = |kind: &[u8], name: &Object| {
        res.get(kind).ok()?.as_dict().ok()?.get(name.as_name().ok()?).ok()
    };
    let mut output = Vec::new();
    set_paper(&mut output, paper, textured);
    output.extend([Operation::new("re",media.clone()), Operation::new("f",vec![]),
                   rgb("rg",ink), rgb("RG",ink)]);
    let mut state = State { white_fill: false, transformed: false, image_bounds: ImageBounds::UNIT, font: None };
    let mut prior_images: Option<ImageBounds> = None;
    let mut baseline = None;
    let mut first_x = None;
    let mut stack = Vec::new();
    let mut path = None;
    let mut text = false;
    let mut painted = false;
    let mut seen_ink = false;
    for op in ops {
        let a = op.operands.as_slice();
        match op.operator.as_str() {
            "q" if !text && path.is_none() && a.is_empty() && stack.len()<16 => stack.push(state),
            "Q" if !text && path.is_none() && a.is_empty() => state = stack.pop()?,
            "cm" if !text && path.is_none() => {
                let matrix = nums::<6>(a)?;
                state.image_bounds = if state.transformed { ImageBounds::UNKNOWN } else { ImageBounds::from_matrix(matrix) };
                state.transformed = true;
            }
            "g" | "rg" | "G" | "RG" => {
                let gray = if op.operator.len()==1 { nums::<1>(a)?[0] }
                    else {
                        let [r,g,b]=nums::<3>(a)?;
                        if r!=g || g!=b {
                            // Only valid authored RGB operands certify a palette-independent
                            // rejection. Every resource/load/budget/other rejection stays unclassified.
                            if [r,g,b].iter().all(|v| (0.0..=1.0).contains(v)) {
                                *proof = Some(ImmutableSourceReject::SourceColor);
                            }
                            return None
                        }
                        r
                    };
                let fill = matches!(op.operator.as_str(),"g"|"rg");
                if gray != 0.0 && !(fill && gray==1.0) { return None }
                if fill {state.white_fill=gray==1.0;}
                if fill && state.white_fill { set_paper(&mut output, paper, textured); }
                else { output.push(rgb(if fill {"rg"} else {"RG"}, ink)); }
                continue;
            }
            "re" if !text && path.is_none() => path=Some(Path::Rect(nums(a)?)),
            "m" if !text && path.is_none() => { nums::<2>(a)?; path=Some(Path::Line(false)); }
            "l" if !text && matches!(path,Some(Path::Line(_))) => { nums::<2>(a)?; path=Some(Path::Line(true)); }
            "w" if !text && path.is_none() => { if nums::<1>(a)?[0] < 0.0 {return None} }
            "S" if !text && a.is_empty() && matches!(path,Some(Path::Rect(_)|Path::Line(true))) => {
                // Stroke width, joins and CTM can extend beyond the path coordinates.
                if prior_images.is_some() { return None }
                path=None; painted=true; seen_ink=true;
            }
            "f" if !text && a.is_empty() => {
                let Path::Rect(r) = path.take()? else {return None};
                if let Some(images) = prior_images {
                    if state.transformed || !images.clears_rect(r) { return None }
                }
                if state.white_fill && (painted || state.transformed || r!=bounds) {return None}
                painted=true; seen_ink |= !state.white_fill;
            }
            "BT" if !text && path.is_none() && a.is_empty() => {
                text = true;
                baseline = Some(0.0);
                first_x = Some(0.0);
            }
            "ET" if text && a.is_empty() => text=false,
            "Tf" if text && a.len()==2 => {
                let font = out.dereference(resource(b"Font", &a[0])?).ok()?.1.as_dict().ok()?;
                let size = num(&a[1])?;
                if size <= 0.0 { return None }
                // resources() only admits descriptor-free Helvetica in the Type1 branch.
                state.font = Some(if named(font, b"Subtype", b"Type1") { Font::Helvetica(size) } else { Font::Embedded });
            }
            "Tm" if text => {
                let [sx, b, c, sy, x, y] = nums::<6>(a)?;
                if [sx, b, c, sy] == [1.0, 0.0, 0.0, 1.0] {
                    baseline = integral_position(y);
                    first_x = first_x.and(integral_position(x));
                } else {
                    baseline = None;
                    first_x = None;
                }
            }
            "TJ" if text && state.font.is_some() && !state.white_fill && a.len()==1 => {
                first_x = None; // Even a numeric-only array can advance the next glyph.
                let items=a[0].as_array().ok()?;
                if items.len()>16384 {return None}
                for item in items {
                    if let Ok(s) = item.as_str() {
                        check_text_over_images(prior_images, state, baseline, None, s)?;
                        seen_ink |= !s.is_empty();
                    } else { num(item)?; }
                }
                painted=true;
            }
            "Td" if text => {
                let [dx, dy] = nums::<2>(a)?;
                baseline = translate_position(baseline, dy);
                first_x = translate_position(first_x, dx);
            }
            "Tj" if text && state.font.is_some() && !state.white_fill && a.len()==1 => {
                let s = a[0].as_str().ok()?;
                check_text_over_images(prior_images, state, baseline, first_x.take(), s)?;
                seen_ink |= !s.is_empty();
                painted = true;
            }
            "Do" if !text && path.is_none() && a.len()==1 => {
                resource(b"XObject", &a[0])?;
                prior_images = Some(prior_images.map_or(state.image_bounds, |bounds| bounds.union(state.image_bounds)));
                painted = true;
            }
            _ => return None,
        }
        output.push(op);
    }
    if text || path.is_some() || !stack.is_empty() || !seen_ink {return None}
    if textured { install_paper_pattern(&mut out, &mut res, paper, roughness); }
    let stream = out.add_object(Stream::new(Dictionary::new(),Content {operations:output}.encode().ok()?));
    let pages = out.new_object_id();
    let page_id = out.add_object(dictionary!{"Type"=>"Page","Parent"=>pages,"Resources"=>res,
        "MediaBox"=>Object::Array(media.clone()),"Contents"=>stream});
    out.objects.insert(pages,Object::Dictionary(dictionary!{"Type"=>"Pages","Kids"=>vec![Object::Reference(page_id)],"Count"=>1}));
    let root = out.add_object(dictionary!{"Type"=>"Catalog","Pages"=>pages});
    out.trailer.set("Root",root);
    Some(out)
}

#[cfg(test)]
mod tests;
