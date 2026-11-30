use wordcraft_fonts::Shape;
use super::dot_census::Bounds;
use super::{
    diagram_text_geometry::{LocalCluster, MAX_CLUSTERS, PaintFrame, TextGeometry},
    dot_selection_receipts::{Occurrence, Receipts},
    dot_selection_svg::{Attributes, Leaf, finite, leaves},
};
use alldoc_render::{
    diagram_font_runs::DiagramTextLayout, diagram_glyph_layout::PositionedLabel,
    diagram_label_abi::*,
};
use std::{collections::BTreeSet, ops::Range, sync::Arc};

pub(super) const SVG_BYTES: usize = 12 * 1024 * 1024; // same complete DOT worker limit
struct Outlines(*mut SelectionOutlineRuns);
impl Drop for Outlines {
    fn drop(&mut self) {
        unsafe {
            alldoc_diagram_release_selected_outlines(self.0);
        }
    }
}
struct Prepared<'a> {
    logical: &'a str,
    ink: Option<Bounds>,
    rows: Vec<LocalCluster>,
    frame: PaintFrame,
    edit: Option<(Range<usize>, String)>,
}
type Omission = &'static str;
const UNSUPPORTED: Omission = "unsupported_label_paint";
const LIMIT: Omission = "resource_limit";
fn solid(a: &Attributes) -> Result<(&str, f64), Omission> {
    let fill = a.get("fill").map_or("black", String::as_str);
    if fill != "black"
        && !(fill.len() == 7
            && fill.starts_with('#')
            && fill.as_bytes()[1..].iter().all(u8::is_ascii_hexdigit))
    {
        return Err(UNSUPPORTED);
    }
    let opacity = match a.get("fill-opacity") {
        Some(value) => finite(value).ok_or(UNSUPPORTED)?,
        None => 1.0,
    };
    if opacity <= 0.0 || opacity > 1.0 {
        return Err(UNSUPPORTED);
    }
    Ok((fill, opacity))
}
fn baseline(mut frame: PaintFrame, y: f64) -> PaintFrame {
    frame.matrix[5] += frame.matrix[3] * y;
    frame
}
fn same(a: PaintFrame, b: PaintFrame) -> bool {
    a.matrix == b.matrix && a.view_box == b.view_box
}
fn rows(
    output: &mut Vec<LocalCluster>,
    p: &PositionedLabel,
    bytes: usize,
    left: f64,
) -> Result<(), Omission> {
    if p.clusters.len() > MAX_CLUSTERS - output.len() {
        return Err(LIMIT);
    }
    output.extend(p.clusters.iter().map(|c| LocalCluster {
        bytes: (bytes + c.logical_range.start)..(bytes + c.logical_range.end),
        x: left + c.x,
        advance: c.advance,
        ascent: c.ascent,
        descent: c.descent,
        rtl: c.level % 2 == 1,
    }));
    Ok(())
}
fn mandatory<'a>(
    item: &'a Occurrence,
    seen: &[&Leaf],
    p: &'a PositionedLabel,
    paths: &[std::ffi::CString],
    svg: &str,
) -> Result<Prepared<'a>, Omission> {
    let frame = seen.first().ok_or("no_painted_label")?.frame;
    let mut actual = seen.iter();
    if p.glyphs.len() != paths.len() {
        return Err(UNSUPPORTED);
    }
    for (glyph, path) in p.glyphs.iter().zip(paths) {
        if path.as_bytes().is_empty() {
            continue;
        }
        let leaf = actual.next().ok_or(UNSUPPORTED)?;
        let a = &leaf.attributes;
        if leaf.name != "path"
            || !same(frame, leaf.frame)
            || !svg[leaf.content.clone()].is_empty()
            || a.keys().any(|key| {
                !matches!(
                    key.as_str(),
                    "fill" | "fill-opacity" | "stroke" | "transform" | "d"
                )
            })
            || a.get("stroke").map(String::as_str) != Some("none")
            || a.get("d").map(String::as_bytes) != Some(path.as_bytes())
        {
            return Err(UNSUPPORTED);
        }
        solid(a)?;
        let at = a
            .get("transform")
            .and_then(|s| s.strip_prefix("translate("))
            .ok_or(UNSUPPORTED)?;
        let (values, scale) = at.split_once(") scale(").ok_or(UNSUPPORTED)?;
        let mut xy = values.split_ascii_whitespace();
        if xy.next().and_then(finite) != Some(item.left + glyph.x)
            || xy.next().and_then(finite) != Some(item.baseline + glyph.y)
            || xy.next().is_some()
            || scale.strip_suffix(')').and_then(finite) != Some(glyph.scale)
        {
            return Err(UNSUPPORTED);
        }
    }
    if actual.next().is_some() {
        return Err(UNSUPPORTED);
    }
    let mut local = Vec::new();
    rows(&mut local, p, 0, item.left)?;
    Ok(Prepared {
        logical: &p.logical_text,
        ink: None,
        rows: local,
        frame: baseline(frame, item.baseline),
        edit: None,
    })
}
fn text<'a>(
    item: &Occurrence,
    seen: &[&Leaf],
    text: &'a DiagramTextLayout,
    svg: &str,
    measure: bool,
    room: usize,
    work: &mut usize,
) -> Result<Prepared<'a>, Omission> {
    if seen.is_empty() || seen.len() != text.runs.len() || seen.len() != item.runs {
        return Err(UNSUPPORTED);
    }
    let range = seen[0].element.start..seen.last().unwrap().element.end;
    let cap = room.checked_add(range.len()).ok_or(LIMIT)?;
    let mut origins = Vec::with_capacity(seen.len());
    let mut frame = None;
    let mut end = range.start;
    for (leaf, run) in seen.iter().zip(&text.runs) {
        if end > leaf.element.start
            || !svg[end..leaf.element.start]
                .bytes()
                .all(|b| b.is_ascii_whitespace())
        {
            return Err(UNSUPPORTED);
        }
        end = leaf.element.end;
        let a = &leaf.attributes;
        if leaf.name != "text"
            || a.keys().any(|key| {
                !matches!(
                    key.as_str(),
                    "xml:space"
                        | "x"
                        | "y"
                        | "text-anchor"
                        | "font-family"
                        | "font-weight"
                        | "font-style"
                        | "font-size"
                        | "fill"
                        | "fill-opacity"
                )
            })
            || a.get("xml:space").map(String::as_str) != Some("preserve")
        {
            return Err(UNSUPPORTED);
        }
        let binding = run.face.binding();
        if a.get("font-family") != Some(&binding.alias)
            || a.get("font-weight").and_then(|s| s.parse::<u16>().ok()) != Some(binding.weight)
            || a.get("font-style").map(String::as_str)
                != Some(if binding.italic { "italic" } else { "normal" })
            || a.get("font-size").and_then(|v| finite(v)) != Some(item.shaped_size)
        {
            return Err(UNSUPPORTED);
        }
        let logical = &text.text[run.range.clone()];
        if quick_xml::escape::unescape(&svg[leaf.content.clone()])
            .map_err(|_| UNSUPPORTED)?
            .as_ref()
            != logical
        {
            return Err("emitted_text_mismatch");
        }
        let anchor = a.get("text-anchor").map(String::as_str);
        let x = a.get("x").and_then(|v| finite(v)).ok_or(UNSUPPORTED)?;
        let y = a.get("y").and_then(|v| finite(v)).ok_or(UNSUPPORTED)?;
        let left = match anchor {
            Some("start") => x,
            Some("middle") => x - run.metrics.advance_width / 2.0,
            Some("end") => x - run.metrics.advance_width,
            _ => return Err(UNSUPPORTED),
        };
        let next = baseline(leaf.frame, y);
        if frame.is_some_and(|old| !same(old, next)) {
            return Err(UNSUPPORTED);
        }
        frame = Some(next);
        origins.push((left, y, solid(a)?));
    }
    if *work == 0 || cap == 0 {
        return Err(LIMIT);
    }
    let mut ptr = std::ptr::null_mut();
    let status =
        unsafe { alldoc_diagram_selected_outlines(Arc::as_ptr(&item.label), work, cap, &mut ptr) };
    if status != 0 {
        return Err(if status == 15 { LIMIT } else { UNSUPPORTED });
    }
    let outlines = Outlines(ptr);
    let mut result = String::new();
    let mut local = Vec::new();
    let mut ink = false;
    let mut bounds: Option<Bounds> = None;
    let mut measure = measure;
    for (index, (run, (left, y, (fill, opacity)))) in text.runs.iter().zip(origins).enumerate() {
        let label = unsafe { alldoc_diagram_selected_outline_at(outlines.0, index).as_ref() }
            .ok_or(UNSUPPORTED)?;
        let DiagramLabel::Paths { layout, paths, .. } = label else {
            return Err(UNSUPPORTED);
        };
        if layout.logical_text != text.text[run.range.clone()]
            || layout.faces.len() != 1
            || !Arc::ptr_eq(&layout.faces[0], &run.face)
            || paths.len() != layout.glyphs.len()
        {
            return Err(UNSUPPORTED);
        }
        rows(&mut local, layout, run.range.start, left)?;
        for (glyph, path) in layout.glyphs.iter().zip(paths) {
            if path.as_bytes().is_empty() {
                continue;
            }
            let x = left + glyph.x;
            let gy = y + glyph.y;
            if ![x, gy, glyph.scale].iter().all(|v| v.is_finite()) || glyph.scale <= 0.0 {
                return Err(UNSUPPORTED);
            }
            if measure {
                let b=glyph.path.bounding_box();
                if let Some(b)=Bounds::new(x+b.x0*glyph.scale,gy+b.y0*glyph.scale,x+b.x1*glyph.scale,gy+b.y1*glyph.scale).filter(|_| opacity==1.0) {
                    bounds=Some(bounds.map_or(b,|previous|previous.union(b)));
                } else {measure=false;}
            }
            let attributes = format!(
                r#"<path fill="{fill}" fill-opacity="{opacity}" stroke="none" transform="translate({x} {gy}) scale({})" d=""#,
                glyph.scale
            );
            let d = path.to_str().map_err(|_| UNSUPPORTED)?;
            if !d
                .bytes()
                .all(|v| v.is_ascii_digit() || b"MLQCZ-+.eE ,".contains(&v))
            {
                return Err(UNSUPPORTED);
            }
            if attributes.len() + d.len() + 3 > cap - result.len() {
                return Err(LIMIT);
            }
            result.push_str(&attributes);
            result.push_str(d);
            result.push_str("\"/>");
            ink = true;
        }
    }
    if !ink {
        return Err("no_painted_label");
    }
    Ok(Prepared {
        logical: &text.text,
        ink: if measure {bounds} else {None},
        rows: local,
        frame: frame.ok_or(UNSUPPORTED)?,
        edit: Some((range, result)),
    })
}
pub(super) fn prepare(
    svg: &str,
    receipts: &Receipts,
    geometry: &mut TextGeometry,
    complete_gap: &mut Option<f64>,
) -> Option<String> {
    if svg.len() > SVG_BYTES {
        geometry.omit(LIMIT);
        return None;
    }
    for reason in &receipts.reasons {
        geometry.omit(reason);
    }
    let wanted: BTreeSet<_> = receipts
        .occurrences
        .iter()
        .flat_map(|item| item.openings.iter().copied())
        .collect();
    let Some((tags,mut census)) = leaves(svg, &wanted) else {
        geometry.omit("unsupported_svg");
        return None;
    };
    let mut edits = Vec::new();
    let mut room = SVG_BYTES - svg.len();
    let mut work = room;
    let mut previous = 0;
    for (ordinal,item) in receipts.occurrences.iter().enumerate() {
        let prepared = (|| {
            let seen: Vec<_> = item
                .openings
                .iter()
                .map(|at| tags.get(at).ok_or(UNSUPPORTED))
                .collect::<Result<_, _>>()?;
            if seen
                .first()
                .is_some_and(|leaf| leaf.element.start < previous)
            {
                return Err(UNSUPPORTED);
            }
            if let Some(last) = seen.last() {
                previous = last.element.end;
            }
            match item.label.as_ref() {
                DiagramLabel::Paths { layout, paths, .. } => {
                    mandatory(item, &seen, layout, paths, svg)
                }
                _ => {
                    let p = unsafe { alldoc_diagram_label_text(Arc::as_ptr(&item.label)).as_ref() }
                        .ok_or(UNSUPPORTED)?;
                    text(item, &seen, p, svg, census.is_some(), room, &mut work)
                }
            }
        })();
        match prepared {
            Err(reason) => geometry.omit(reason),
            Ok(label) => {
                let before = geometry.accepted_labels();
                if geometry
                    .accept_label(label.logical, &label.rows, label.frame, || false)
                    .is_err()
                {
                    geometry.omit("invalid_geometry");
                    continue;
                }
                if let Some(c)=&mut census {
                    let matches_owner=item.openings.iter().all(|i| tags.get(i).and_then(|leaf|leaf.node)==Some(ordinal));
                    let proof=label.ink.and_then(|ink| {
                        let mut occupied=ink;
                        for row in &label.rows {
                            let [_,_,_,_,_,baseline]=label.frame.matrix;
                            let origin=baseline-c.translation_y()?;
                            occupied=occupied.union(Bounds::new(row.x,origin-row.ascent,row.x+row.advance,origin+row.descent)?);
                        }
                        c.label(ordinal,occupied)
                    });
                    if !matches_owner || before+1!=geometry.accepted_labels() || proof.is_none() {census=None;}
                }
                if before != geometry.accepted_labels()
                    && let Some((range, value)) = label.edit
                {
                    room = room + range.len() - value.len();
                    edits.push((range, value));
                }
            }
        }
    }
    if receipts.reasons.is_empty() && geometry.accepted_labels()==receipts.occurrences.len() {
        *complete_gap=census.and_then(|c|c.gap(geometry.accepted_labels()));
    }
    if edits.is_empty() {
        return None;
    }
    let mut selected = String::with_capacity(SVG_BYTES - room);
    let mut at = 0;
    for (range, value) in edits {
        selected.push_str(&svg[at..range.start]);
        selected.push_str(&value);
        at = range.end;
    }
    selected.push_str(&svg[at..]);
    Some(selected)
}
