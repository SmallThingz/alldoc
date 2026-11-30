// SPDX-License-Identifier: MIT
//! Offline display expressions in Markdown. The caller owns cancellation and the private scratch.
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::ops::Range;
use std::path::Path;

use alldoc_merman_consumer::{Failure, FailureKind, SVG_UTF16_UNITS};
use kurbo::{BezPath, ParamCurveNearest, Point, Rect, Shape};
use ratex_layout::{LayoutBox, layout_box::BoxContent};
use ratex_parser::{Mode, ParseNode, parse_node::StyleStr};
use ratex_types::{
    color::Color,
    display_item::{DisplayItem, DisplayList},
};
use serde_json::{Value, json};

fn source(message: impl Into<String>) -> Failure {
    Failure {
        kind: FailureKind::Source,
        message: message.into(),
    }
}

fn renderer(message: &str) -> Failure {
    Failure {
        kind: FailureKind::Renderer,
        message: message.into(),
    }
}

struct Equation {
    svg: String,
    width: f64,
    height: f64,
    selection: Option<Value>,
}

fn expression(latex: &str, select: bool) -> Result<Equation, Failure> {
    if latex.trim().is_empty() {
        return Err(source("The equation is empty."));
    }
    let ast = gridcraft_math::parse_checked(latex).map_err(|error| source(error.message))?;
    let options =
        ratex_layout::LayoutOptions::default().with_style(ratex_types::MathStyle::Display);
    let layout = ratex_layout::layout(&ast, &options);
    ratex_layout::validate_layout(&layout).map_err(source)?;
    let display = ratex_layout::to_display_list(&layout);
    if display.items.is_empty() {
        return Err(source("This equation has no visible marks."));
    }
    if display.items.len() > gridcraft_math::MAX_ITEMS
        || [display.width, display.height, display.depth]
            .iter()
            .any(|n| !n.is_finite() || n.abs() > f64::from(gridcraft_math::MAX_EM))
    {
        return Err(source("The equation is too large to draw."));
    }
    let options = ratex_svg::SvgOptions {
        font_size: 20.0,
        padding: 1.0,
        stroke_width: 0.8,
        embed_glyphs: true,
        font_dir: String::new(),
    };
    let svg = ratex_svg::render_to_svg_with_color_syntax(
        &display,
        &options,
        ratex_svg::SvgColorSyntax::Rgb,
    );
    let selection = select
        .then(|| MathSelection::prepare(&ast, &layout, &display, Color::BLACK))
        .flatten();
    outline_svg(&svg, selection)
}

// RaTeX can fall back to <text> when an outline is unavailable. Accept only its
// resolved vector vocabulary; return the original source to the reader for everything else.
fn outline_svg(svg: &str, mut selection: Option<MathSelection>) -> Result<Equation, Failure> {
    if svg.len() > SVG_UTF16_UNITS {
        return Err(source("The equation image exceeds the reading limit."));
    }
    let doc = roxmltree::Document::parse(svg).map_err(|_| renderer("Invalid equation SVG."))?;
    let root = doc.root_element();
    let namespace = Some("http://www.w3.org/2000/svg");
    let invalid = || renderer("Invalid equation geometry.");
    if root.tag_name().name() != "svg" || root.tag_name().namespace() != namespace {
        return Err(invalid());
    }
    let view: Vec<f64> = root
        .attribute("viewBox")
        .unwrap_or("")
        .split_whitespace()
        .map(str::parse::<f64>)
        .collect::<Result<_, _>>()
        .map_err(|_| invalid())?;
    let &[0.0, 0.0, width, height] = view.as_slice() else {
        return Err(invalid());
    };
    if !width.is_finite() || !height.is_finite() || width <= 0. || height <= 0. {
        return Err(invalid());
    }
    // Copy validated children straight into the canonical SVG viewport.
    let mut output = format!(
        r#"<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}">"#
    );
    let header_len = output.len();
    for node in root.children().filter(|node| node.is_element()) {
        let tag = node.tag_name();
        if tag.namespace() != namespace || !matches!(tag.name(), "path" | "rect" | "line") {
            return Err(source(
                "This equation requires a glyph or image without a supported outline.",
            ));
        }
        if node.children().next().is_some() {
            return Err(invalid());
        }
        let mut outline = None;
        for attr in node.attributes() {
            let value = attr.value();
            let permitted = attr.namespace().is_none()
                && match attr.name() {
                    "d" => BezPath::from_svg(value).is_ok_and(|path| {
                        if path.is_empty() || !path.is_finite() {
                            return false;
                        }
                        let bounds = path.bounding_box();
                        if !bounds.is_finite() {
                            return false;
                        }
                        if selection.is_some() {
                            outline = Some((path, bounds));
                        }
                        true
                    }),
                    "x" | "y" | "x1" | "y1" | "x2" | "y2" | "width" | "height" | "stroke-width"
                    | "fill-opacity" | "stroke-opacity" => {
                        value.parse::<f64>().is_ok_and(f64::is_finite)
                    }
                    "stroke-dasharray" => value
                        .split_whitespace()
                        .all(|n| n.parse::<f64>().is_ok_and(f64::is_finite)),
                    "fill" | "stroke" => {
                        value == "none"
                            || value
                                .strip_prefix("rgb(")
                                .and_then(|v| v.strip_suffix(')'))
                                .is_some_and(|rgb| {
                                    let channels: Vec<_> = rgb.split(',').collect();
                                    channels.len() == 3
                                        && channels
                                            .iter()
                                            .all(|channel| channel.parse::<u8>().is_ok())
                                })
                    }
                    "fill-rule" => value == "nonzero",
                    "stroke-linejoin" | "stroke-linecap" => value == "round",
                    _ => false,
                };
            if !permitted {
                return Err(invalid());
            }
        }
        if selection
            .as_mut()
            .is_some_and(|proof| proof.observe(node, outline, width, height).is_none())
        {
            selection = None;
        }
        output.push_str(&svg[node.range()]);
    }
    if output.len() == header_len {
        return Err(source("This equation has no visible marks."));
    }
    output.push_str("</svg>");
    if output.len() > SVG_UTF16_UNITS {
        return Err(source("The equation image exceeds the reading limit."));
    }
    Ok(Equation {
        svg: output,
        width,
        height,
        selection: selection.and_then(|proof| proof.finish(width, height)),
    })
}

// Selection walks only constructs for which this RaTeX release preserves an
// explicit AST-node → LayoutBox → DisplayItem → emitted outline correspondence.
const MAX_SELECTION_MARKS: usize = 2048;
const MAX_SELECTION_GROUPS: usize = 512;
const MAX_SELECTION_PATH_ELEMENTS: usize = 131_072;
pub(crate) const MAX_SELECTION_WORK: usize = 2_500_000;

fn take_work(remaining: &mut usize, work: usize) -> Option<()> {
    *remaining = remaining.checked_sub(work)?;
    Some(())
}

#[derive(Clone, Copy)]
enum MathPaint {
    Glyph {
        start: usize,
        end: usize,
        character: char,
        font: &'static str,
    },
    FractionBar {
        start: usize,
        split: usize,
        end: usize,
    },
    Vinculum {
        start: usize,
        split: usize,
        end: usize,
    },
}

impl MathPaint {
    fn start(self) -> usize {
        match self {
            Self::Glyph { start, .. }
            | Self::FractionBar { start, .. }
            | Self::Vinculum { start, .. } => start,
        }
    }
}

#[derive(Default)]
struct MathSpacing {
    scope_start: usize,
    pending: bool,
}

struct PaintedMark {
    bounds: Rect,
    outline: Option<BezPath>,
}

#[derive(Default)]
struct MathSelection {
    text: String,
    utf16: usize,
    groups: Vec<(usize, usize, Value)>,
    breaks: Vec<usize>,
    row_breaks: Vec<usize>,
    aligned_cells: Vec<Vec<Range<usize>>>,
    paint: Vec<MathPaint>,
    marks: Vec<PaintedMark>,
    path_elements: usize,
}

impl MathSelection {
    fn prepare(ast: &[ParseNode], layout: &LayoutBox, display: &DisplayList, expected_color: Color) -> Option<Self> {
        if display.items.len() > MAX_SELECTION_MARKS {
            return None;
        }
        let mut proof = Self::default();
        if let [array @ ParseNode::Array { .. }] = ast {
            proof.aligned(array, layout)?;
        } else {
            proof.row(ast, layout, 0, &mut MathSpacing::default())?;
        }
        if proof.text.is_empty() || proof.paint.len() != display.items.len() {
            return None;
        }
        for (owner, item) in proof.paint.iter().zip(&display.items) {
            match (owner, item) {
                (
                    MathPaint::Glyph {
                        character,
                        font: face,
                        ..
                    },
                    DisplayItem::GlyphPath {
                        char_code,
                        font,
                        color,
                        ..
                    },
                ) if *char_code == u32::from(*character)
                    && font.as_str() == *face
                    && *color == expected_color => {}
                (
                    MathPaint::FractionBar { .. } | MathPaint::Vinculum { .. },
                    DisplayItem::Line {
                        width,
                        thickness,
                        dashed: false,
                        color,
                        ..
                    },
                ) if width.is_finite()
                    && *width > 0.
                    && thickness.is_finite()
                    && *thickness > 0.
                    && *color == expected_color => {}
                _ => return None,
            }
        }
        Some(proof)
    }

    fn aligned(&mut self, array: &ParseNode, layout: &LayoutBox) -> Option<()> {
        // An unnumbered aligned block owns the entire expression. Do not
        // infer rows from positions in an arbitrary matrix or delimited array.
        let ParseNode::Array {
            mode: Mode::Math,
            body,
            col_separation_type: Some(kind),
            tags: None,
            is_cd: None,
            hlines_before_row,
            row_gaps,
            ..
        } = array
        else {
            return None;
        };
        if kind != "align"
            || hlines_before_row.iter().any(|rules| !rules.is_empty())
            || row_gaps.iter().any(Option::is_some)
        {
            return None;
        }
        let BoxContent::HBox(whole) = &layout.content else {
            return None;
        };
        let [grid] = whole.as_slice() else {
            return None;
        };
        let BoxContent::Array {
            cells,
            col_aligns,
            col_gaps,
            col_separators,
            hlines_before_row,
            row_tags,
            tag_col_width,
            ..
        } = &grid.content
        else {
            return None;
        };
        if body.len() != cells.len()
            || body.is_empty()
            || col_aligns.is_empty()
            || col_gaps.len() != col_aligns.len() - 1
            || *tag_col_width != 0.
            || col_separators.iter().any(Option::is_some)
            || row_tags.iter().any(Option::is_some)
            || hlines_before_row.iter().any(|rules| !rules.is_empty())
            || col_aligns
                .iter()
                .enumerate()
                .any(|(index, align)| *align != if index % 2 == 0 { b'r' } else { b'l' })
        {
            return None;
        }
        for (source, rendered) in body.iter().zip(cells) {
            if source.len() != rendered.len() || source.len() != col_aligns.len() {
                return None;
            }
            let row_start = self.utf16;
            let mut spacing = MathSpacing {
                scope_start: row_start,
                pending: false,
            };
            let mut boxes = Vec::new();
            let mut previous_column = None;
            for (column, (cell, rendered)) in source.iter().zip(rendered).enumerate() {
                // parse_array emits one display-style wrapper around each source
                // cell. layout_array lays out a singleton row containing it.
                let ParseNode::Styling {
                    mode: Mode::Math,
                    style: StyleStr::Display,
                    body,
                    loc: None,
                } = cell
                else {
                    return None;
                };
                if !matches!(
                    body.as_slice(),
                    [ParseNode::OrdGroup {
                        mode: Mode::Math,
                        ..
                    }]
                ) {
                    return None;
                }
                let BoxContent::HBox(wrapper) = &rendered.content else {
                    return None;
                };
                let [styled] = wrapper.as_slice() else {
                    return None;
                };
                let start = self.utf16;
                let bytes = self.text.len();
                let paint_start = self.paint.len();
                self.row(body, styled, 1, &mut spacing)?;
                if start == self.utf16 {
                    continue;
                }
                if let Some(previous) = previous_column {
                    let left = self.text[..bytes].chars().next_back()?;
                    let right = self.text[bytes..].chars().next()?;
                    // `x &= y` deliberately aligns a relation in one expression.
                    // Otherwise retain the cell boundary even when the gap is zero:
                    // `1 & .5` must not copy as the single literal `1.5`.
                    let joins_relation = math_relation(left) != math_relation(right);
                    if !joins_relation
                        || col_gaps.get(previous..column)?.iter().any(|gap| *gap > 0.)
                    {
                        self.breaks.push(start);
                    }
                }
                previous_column = Some(column);
                boxes.push(paint_start..self.paint.len());
            }
            if row_start == self.utf16 {
                return None;
            }
            if row_start > 0 {
                self.row_breaks.push(row_start);
            }
            self.aligned_cells.push(boxes);
        }
        Some(())
    }

    fn row(
        &mut self,
        ast: &[ParseNode],
        layout: &LayoutBox,
        depth: usize,
        spacing: &mut MathSpacing,
    ) -> Option<()> {
        if ast.is_empty() {
            return matches!(layout.content, BoxContent::Empty).then_some(());
        }
        let BoxContent::HBox(children) = &layout.content else {
            return None;
        };
        let mut layouts = children.iter();
        for node in ast {
            let mut layout = layouts.next()?;
            if matches!(
                node,
                ParseNode::SpacingNode {
                    mode: Mode::Math,
                    ..
                } | ParseNode::Kern {
                    mode: Mode::Math,
                    ..
                }
            ) {
                // These classless AST nodes own the next Kern. The emitter never
                // inserts implicit atom spacing before a classless node.
                if !matches!(layout.content, BoxContent::Kern)
                    || !layout.width.is_finite()
                    || layout.width < 0.
                {
                    return None;
                }
                spacing.pending |= layout.width > 0. && self.utf16 > spacing.scope_start;
                continue;
            }
            if matches!(layout.content, BoxContent::Kern) {
                // One implicit atom-space Kern can precede a painted atom.
                layout = layouts.next()?;
            }
            self.node(node, layout, depth, spacing)?;
        }
        layouts.next().is_none().then_some(())
    }

    fn node(
        &mut self,
        node: &ParseNode,
        layout: &LayoutBox,
        depth: usize,
        spacing: &mut MathSpacing,
    ) -> Option<()> {
        if depth > gridcraft_math::MAX_DEPTH || self.paint.len() >= MAX_SELECTION_MARKS {
            return None;
        }
        // Ordinary TeX braces do not create a copied operator or operand boundary.
        if let ParseNode::OrdGroup {
            mode: Mode::Math,
            body,
            ..
        } = node
        {
            return self.row(body, layout, depth + 1, spacing);
        }
        if std::mem::take(&mut spacing.pending) {
            self.breaks.push(self.utf16);
        }
        match node {
            ParseNode::MathOrd {
                mode: Mode::Math,
                text,
                ..
            }
            | ParseNode::TextOrd {
                mode: Mode::Math,
                text,
                ..
            }
            | ParseNode::Atom {
                mode: Mode::Math,
                text,
                ..
            }
            | ParseNode::OpToken {
                mode: Mode::Math,
                text,
                ..
            } => {
                let character = ratex_font::get_math_symbol(text)
                    .and_then(|symbol| symbol.codepoint)
                    .or_else(|| {
                        let mut chars = text.chars();
                        let first = chars.next()?;
                        (first != '\\' && chars.next().is_none()).then_some(first)
                    })?;
                self.glyph(character, layout)
            }
            ParseNode::Op {
                mode: Mode::Math,
                symbol: true,
                name: Some(name),
                body: None,
                ..
            } => self.glyph(ratex_font::get_math_symbol(name)?.codepoint?, layout),
            ParseNode::Sqrt {
                mode: Mode::Math,
                body,
                index: None,
                ..
            } => {
                let BoxContent::Radical {
                    body: radicand,
                    index: None,
                    rule_thickness,
                    inner_height,
                    ..
                } = &layout.content
                else {
                    return None;
                };
                if !rule_thickness.is_finite() || *rule_thickness <= 0. || !inner_height.is_finite()
                {
                    return None;
                }
                // The pinned radical emitter draws this exact KaTeX glyph, then
                // the non-dashed rule, then the original radicand child.
                let start = self.utf16;
                let face = ratex_layout::surd::surd_font_for_inner_height(*inner_height);
                self.own_glyph('√', face.as_str())?;
                let split = self.utf16;
                let rule_at = self.paint.len();
                self.operand(body, radicand, depth + 1)?;
                let end = self.utf16;
                if split == end || self.paint.len() == MAX_SELECTION_MARKS {
                    return None;
                }
                self.paint.push(MathPaint::Vinculum { start, split, end });
                self.paint[rule_at..].rotate_right(1);
                self.group(
                    start,
                    end,
                    json!({"kind":"radical","start":start,"split":split,"end":end}),
                )
            }
            ParseNode::GenFrac {
                mode: Mode::Math,
                numer,
                denom,
                has_bar_line: true,
                continued: false,
                left_delim: None,
                right_delim: None,
                bar_size: None,
                ..
            } => {
                let BoxContent::HBox(children) = &layout.content else {
                    return None;
                };
                let [left, content, right] = children.as_slice() else {
                    return None;
                };
                if !matches!(
                    (&left.content, &right.content),
                    (BoxContent::Kern, BoxContent::Kern)
                ) {
                    return None;
                }
                let BoxContent::Fraction {
                    numer: upper,
                    denom: lower,
                    bar_thickness,
                    ..
                } = &content.content
                else {
                    return None;
                };
                if *bar_thickness <= 0. {
                    return None;
                }
                let start = self.utf16;
                self.operand(numer, upper, depth + 1)?;
                let split = self.utf16;
                self.operand(denom, lower, depth + 1)?;
                let end = self.utf16;
                if start == split || split == end || self.paint.len() == MAX_SELECTION_MARKS {
                    return None;
                }
                self.paint
                    .push(MathPaint::FractionBar { start, split, end });
                self.group(
                    start,
                    end,
                    json!({"kind":"fraction","start":start,"split":split,"end":end}),
                )
            }
            ParseNode::SupSub {
                mode: Mode::Math,
                base: Some(base),
                sup,
                sub,
                ..
            } => {
                let (kind, root, lower, upper) = match &layout.content {
                    BoxContent::SupSub { base, sub, sup, .. } => ("scripts", base, sub, sup),
                    BoxContent::OpLimits { base, sub, sup, .. } => ("limits", base, sub, sup),
                    _ => return None,
                };
                let start = self.utf16;
                self.operand(base, root, depth + 1)?;
                let base_end = self.utf16;
                let base_paint_end = self.paint.len();
                self.script(sub.as_deref(), lower.as_deref(), depth + 1)?;
                let lower_end = self.utf16;
                let lower_paint_count = self.paint.len() - base_paint_end;
                self.script(sup.as_deref(), upper.as_deref(), depth + 1)?;
                let end = self.utf16;
                if start == base_end || end == base_end {
                    return None;
                }
                // RaTeX emits both script types base→upper→lower. The wire order
                // is base→lower→upper; only disjoint inversions qualify later.
                self.paint[base_paint_end..].rotate_left(lower_paint_count);
                self.group(start, end, json!({"kind":kind,"start":start,"baseEnd":base_end,"lowerEnd":lower_end,"end":end}))
            }
            _ => None,
        }
    }

    fn operand(&mut self, node: &ParseNode, layout: &LayoutBox, depth: usize) -> Option<()> {
        // Padding inside a structural operand cannot turn into a separator in its parent.
        self.node(
            node,
            layout,
            depth,
            &mut MathSpacing {
                scope_start: self.utf16,
                pending: false,
            },
        )
    }

    fn script(
        &mut self,
        node: Option<&ParseNode>,
        layout: Option<&LayoutBox>,
        depth: usize,
    ) -> Option<()> {
        match (node, layout) {
            (None, None) => Some(()),
            (Some(node), Some(layout)) => {
                let start = self.utf16;
                self.operand(node, layout, depth)?;
                (self.utf16 > start).then_some(())
            }
            _ => None,
        }
    }

    fn glyph(&mut self, character: char, layout: &LayoutBox) -> Option<()> {
        let BoxContent::Glyph { font_id, char_code } = layout.content else {
            return None;
        };
        if char_code != u32::from(character) {
            return None;
        }
        self.own_glyph(character, font_id.as_str())
    }

    fn own_glyph(&mut self, character: char, font: &'static str) -> Option<()> {
        if character.is_control()
            || character.is_whitespace()
            || matches!(character as u32, 0x061c | 0x200b..=0x200f | 0x202a..=0x202e | 0x2060..=0x206f
                | 0xe000..=0xf8ff | 0xf0000..=0x10ffff | 0xfeff)
        {
            return None;
        }
        let start = self.utf16;
        self.text.push(character);
        self.utf16 += character.len_utf16();
        self.paint.push(MathPaint::Glyph {
            start,
            end: self.utf16,
            character,
            font,
        });
        Some(())
    }

    fn group(&mut self, start: usize, end: usize, group: Value) -> Option<()> {
        if self.groups.len() == MAX_SELECTION_GROUPS {
            return None;
        }
        self.groups.push((start, end, group));
        Some(())
    }

    fn observe(
        &mut self,
        node: roxmltree::Node<'_, '_>,
        outline: Option<(BezPath, Rect)>,
        width: f64,
        height: f64,
    ) -> Option<()> {
        if node.attribute("fill") != Some("rgb(0,0,0)") {
            return None;
        }
        let (bounds, outline) = match self.paint.get(self.marks.len())? {
            MathPaint::Glyph { .. }
                if node.has_tag_name("path")
                    && node.attributes().len() == 4
                    && node.attribute("stroke") == Some("none")
                    && node.attribute("fill-rule") == Some("nonzero") =>
            {
                let (path, bounds) = outline?;
                self.path_elements = self.path_elements.checked_add(path.elements().len())?;
                if self.path_elements > MAX_SELECTION_PATH_ELEMENTS
                    || path.area().abs() <= 0.000_001
                {
                    return None;
                }
                (bounds, Some(path))
            }
            MathPaint::FractionBar { .. } | MathPaint::Vinculum { .. }
                if node.has_tag_name("rect") && node.attributes().len() == 5 =>
            {
                let field = |name| node.attribute(name)?.parse::<f64>().ok();
                let (x, y, w, h) = (field("x")?, field("y")?, field("width")?, field("height")?);
                (Rect::new(x, y, x + w, y + h), None)
            }
            _ => return None,
        };
        let margin = paint_margin(width, height);
        if !bounds.is_finite()
            || bounds.width() <= margin
            || bounds.height() <= margin
            || bounds.x0 < margin
            || bounds.y0 < margin
            || bounds.x1 > width - margin
            || bounds.y1 > height - margin
        {
            return None;
        }
        self.marks.push(PaintedMark { bounds, outline });
        Some(())
    }

    fn verify_alignment(&self, margin: f64, work: &mut usize) -> Option<()> {
        let mut prior_bottom = None;
        for row in &self.aligned_cells {
            let mut top = f64::INFINITY;
            let mut bottom = f64::NEG_INFINITY;
            let mut prior_right = None;
            for cell in row {
                take_work(work, cell.len())?;
                let ink = self
                    .marks
                    .get(cell.clone())?
                    .iter()
                    .map(|mark| mark.bounds)
                    .reduce(|a, b| a.union(b))?;
                if prior_right.is_some_and(|right| right + margin >= ink.x0) {
                    return None;
                }
                prior_right = Some(ink.x1);
                top = top.min(ink.y0);
                bottom = bottom.max(ink.y1);
            }
            if prior_bottom.is_some_and(|edge| edge + margin >= top) {
                return None;
            }
            prior_bottom = Some(bottom);
        }
        Some(())
    }

    fn finish(mut self, width: f64, height: f64) -> Option<Value> {
        if self.paint.len() != self.marks.len() {
            return None;
        }
        let margin = paint_margin(width, height);
        let mut glyphs = Vec::new();
        let mut remaining = MAX_SELECTION_WORK;
        self.verify_alignment(margin, &mut remaining)?;
        for (i, (owner, mark)) in self.paint.iter().zip(&self.marks).enumerate() {
            let bounds = mark.bounds;
            match *owner {
                MathPaint::FractionBar { start, split, end } => {
                    // Both typed operands actually straddle this positive emitted rule.
                    take_work(&mut remaining, self.paint.len())?;
                    for (part, other) in self.paint.iter().zip(&self.marks) {
                        if let MathPaint::Glyph { start: at, .. } = *part
                            && (start..end).contains(&at)
                        {
                            let clear = if at < split {
                                other.bounds.y1 + margin < bounds.y0
                            } else {
                                other.bounds.y0 - margin > bounds.y1
                            };
                            if !clear {
                                return None;
                            }
                        }
                    }
                }
                MathPaint::Vinculum { start, split, end } => {
                    let preceding = i.checked_sub(1)?;
                    if !matches!(self.paint[preceding], MathPaint::Glyph { start: at, end: edge, character: '√', .. }
                        if at == start && edge == split)
                    {
                        return None;
                    }
                    let surd = self.marks[preceding].bounds;
                    // The bar belongs to the right shoulder of its own surd.
                    // Permit one rule thickness for the font's metrics-to-ink offset.
                    let join = bounds.height() + margin;
                    if bounds.x0 <= surd.x0
                        || (bounds.x0 - surd.x1).abs() > join
                        || bounds.y0 > surd.y0 + join
                        || bounds.y1 + join < surd.y0
                    {
                        return None;
                    }
                    take_work(&mut remaining, self.paint.len())?;
                    for (part, other) in self.paint.iter().zip(&self.marks) {
                        if (split..end).contains(&part.start())
                            && (other.bounds.y0 <= bounds.y1 + margin
                                || other.bounds.x1 <= bounds.x0
                                || other.bounds.x0 >= bounds.x1)
                        {
                            return None;
                        }
                    }
                }
                MathPaint::Glyph { start, end, .. } => glyphs.push((
                    start,
                    json!({"start":start,"end":end,
                    "rtl":false,"left":bounds.x0/width,"top":bounds.y0/height,
                    "right":bounds.x1/width,"bottom":bounds.y1/height}),
                )),
            }
            let mut covers = Vec::new();
            take_work(&mut remaining, self.paint.len() - i - 1)?;
            for (next, later) in self.paint[i + 1..].iter().zip(&self.marks[i + 1..]) {
                let padded = later.bounds.inflate(margin, margin);
                if !bounds.overlaps(padded) {
                    continue;
                }
                match (*owner, *next) {
                    (MathPaint::Glyph { start, .. }, MathPaint::Glyph { start: after, .. })
                        if start < after =>
                    {
                        covers.push(padded)
                    }
                    (
                        MathPaint::Glyph {
                            start,
                            character: '√',
                            ..
                        },
                        MathPaint::Vinculum { start: owner, .. },
                    ) if start == owner => covers.push(padded),
                    _ => return None, // No other rule overlap or inverted ink overlap is admitted.
                }
            }
            if !covers.is_empty()
                && !uncovered_ink(
                    mark.outline.as_ref()?,
                    bounds,
                    &covers,
                    margin,
                    &mut remaining,
                )?
            {
                return None;
            }
        }
        glyphs.sort_unstable_by_key(|(start, _)| *start);
        self.groups
            .sort_unstable_by_key(|(start, end, _)| (*start, std::cmp::Reverse(*end)));
        self.breaks.sort_unstable();
        self.breaks.dedup();
        let mut geometry = json!({"version":1,"status":"available","scope":"RENDERED_LABELS","order":"MATH_ORDER",
            "reasons":[],"viewBox":[0.,0.,width,height],"text":self.text,
            "clusters":glyphs.into_iter().map(|(_, glyph)|glyph).collect::<Vec<_>>(),
            "mathGroups":self.groups.into_iter().map(|(_, _, group)|group).collect::<Vec<_>>(),
            "mathBreaks":self.breaks});
        if !self.row_breaks.is_empty() {
            geometry["mathRows"] = json!(self.row_breaks);
        }
        Some(geometry)
    }
}

fn math_relation(character: char) -> bool {
    let mut utf8 = [0; 4];
    ratex_font::get_math_symbol(character.encode_utf8(&mut utf8))
        .is_some_and(|symbol| matches!(symbol.group, ratex_font::Group::Rel))
}

fn paint_margin(width: f64, height: f64) -> f64 {
    // The emitter already flattens f32 glyph positions into absolute paths.
    // Leave room for the raster parser's float representation and SVG rounding.
    0.001 + width.max(height) * f64::from(f32::EPSILON) * 4.
}

fn uncovered_ink(
    path: &BezPath,
    bounds: Rect,
    covers: &[Rect],
    margin: f64,
    remaining: &mut usize,
) -> Option<bool> {
    Some(uncovered_point(path, bounds, covers, margin, remaining, None)?.is_some())
}

fn uncovered_point(path: &BezPath, bounds: Rect, covers: &[Rect], margin: f64,
    remaining: &mut usize, control: Option<&merman::OperationControl>) -> Option<Option<Point>> {
    // A same-order overlap (e.g. an integral with a lower limit) can still
    // expose visible ink. Require one interior point clear of every later mark.
    for y in 1..10 {
        if control.is_some_and(|c| c.checkpoint().is_err()) { return None; }
        for x in 1..10 {
            let point = Point::new(
                bounds.x0 + bounds.width() * f64::from(x) / 10.,
                bounds.y0 + bounds.height() * f64::from(y) / 10.,
            );
            take_work(remaining, covers.len())?;
            if covers.iter().any(|cover| cover.contains(point)) {
                continue;
            }
            take_work(remaining, path.elements().len())?;
            if path.winding(point) == 0 {
                continue;
            }
            // A nearest-curve query costs more than walking bounds or winding.
            take_work(remaining, path.elements().len() * 32)?;
            if path
                .segments()
                .all(|segment| segment.nearest(point, margin / 4.).distance_sq > margin * margin)
            {
                return Some(Some(point));
            }
        }
    }
    Some(None)
}

// The standalone path still requires complete unclipped output. An embedded
// formula owns a smaller, intentionally clipping viewport and a different role color.
pub(crate) fn observe_inline_formula(occurrence: &str, source_bytes: usize, ast: &[ParseNode], layout: &LayoutBox,
    display: &DisplayList, svg: &str, work: &mut usize, control: &merman::OperationControl)
    -> Option<alldoc_merman_consumer::InlineMathReceipt> {
    use alldoc_merman_consumer::{InlineMathGlyph, InlineMathReceipt, InlineMathScripts};
    use sha2::{Digest, Sha256};
    if !occurrence.starts_with("flowchart/node-label/") && !occurrence.starts_with("flowchart/edge-label/") {
        return None;
    }
    if svg.len() > 32_768 || display.items.len() > 16 { return None; }
    control.checkpoint().ok()?;
    take_work(work, source_bytes.checked_add(svg.len())?.checked_add(ast.len())?)?;
    let color = Color::new(0.2, 0.2, 0.2, 1.);
    let proof = MathSelection::prepare(ast, layout, display, color)?;
    if !proof.row_breaks.is_empty() || proof.groups.len() > 16 || proof.breaks.len() > 16 { return None; }
    let scripts = proof.groups.iter().map(|&(start, end, ref group)| {
        if group["kind"] != "scripts" { return None; }
        Some(InlineMathScripts { start, end,
            base_end: usize::try_from(group["baseEnd"].as_u64()?).ok()?,
            lower_end: usize::try_from(group["lowerEnd"].as_u64()?).ok()?,
        })
    }).collect::<Option<Vec<_>>>()?;
    let doc = roxmltree::Document::parse(svg).ok()?;
    let root = doc.root_element();
    let view_box: [f64; 4] = root.attribute("viewBox")?.split_ascii_whitespace()
        .map(str::parse::<f64>).collect::<Result<Vec<_>, _>>().ok()?.try_into().ok()?;
    let [x, y, w, h] = view_box;
    if ![x,y,w,h].iter().all(|n| n.is_finite() && n.abs() <= 128.) || w <= 0. || h <= 0. { return None; }
    let viewport = Rect::new(x,y,x+w,y+h);
    let margin = 0.01 + paint_margin(w,h);
    let mut glyphs = Vec::new();
    let mut path_elements = 0usize;
    let mut shapes = root.children().filter(roxmltree::Node::is_element);
    let array = |r: Rect| [r.x0,r.y0,r.x1,r.y1];
    for mark in proof.paint {
        control.checkpoint().ok()?;
        let MathPaint::Glyph { start, end, .. } = mark else { return None };
        let path = shapes.next()?;
        if !path.has_tag_name("path") || path.children().next().is_some() || path.attributes().len() != 5
            || path.attribute("fill") != Some("rgba(51,51,51,1)") || path.attribute("fill-rule") != Some("nonzero")
            || path.attribute("stroke") != Some("none") || !path.attribute("style")?.starts_with("fill:rgba(51,51,51,1)!important;") {
            return None;
        }
        let ink = BezPath::from_svg(path.attribute("d")?).ok()?;
        path_elements = path_elements.checked_add(ink.elements().len())?;
        take_work(work, ink.elements().len())?;
        if path_elements > 4096 || ink.area().abs() <= f64::EPSILON { return None; }
        let hull = ink.bounding_box().intersect(viewport);
        if !hull.is_finite() || hull.width() <= margin || hull.height() <= margin { return None; }
        // The actual clip can remove the tip of a glyph. Certify a square of
        // filled ink strictly within the viewport for the selected raster hook.
        let sample = hull.intersect(viewport.inflate(-3.*margin,-3.*margin));
        if sample.width() <= margin || sample.height() <= margin { return None; }
        let point = uncovered_point(&ink, sample, &[], margin, work, Some(control))??;
        let half_side = margin / 2.;
        let interior = Rect::new(point.x-half_side,point.y-half_side,point.x+half_side,point.y+half_side);
        if glyphs.iter().any(|prior: &InlineMathGlyph| {
            let [l,t,r,b] = prior.bounds;
            hull.inflate(margin,margin).overlaps(Rect::new(l,t,r,b))
        }) { return None; }
        glyphs.push(InlineMathGlyph { start, end, bounds:array(hull), interior:array(interior) });
    }
    if shapes.next().is_some() { return None; }
    glyphs.sort_unstable_by_key(|glyph| glyph.start);
    let start = svg.find('>')? + 1;
    let body = svg.get(start..)?.strip_suffix("</svg>")?;
    Some(InlineMathReceipt { occurrence:occurrence.into(), view_box,
        body_digest:Sha256::digest(body.as_bytes()).into(), text:proof.text, glyphs, scripts, breaks:proof.breaks })
}

fn unavailable_selection(reason: &str) -> Value {
    json!({"version":1,"status":"unavailable","scope":"RENDERED_LABELS","order":"PAINT_ORDER","reasons":[reason]})
}

fn write_new(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(path)?
        .write_all(bytes)
}

pub fn run() -> i32 {
    let args: Vec<_> = std::env::args_os().skip(2).collect();
    let [input, image, result] = args.as_slice() else {
        return 2;
    };
    let (input, image, result) = (Path::new(input), Path::new(image), Path::new(result));
    if input.parent() != image.parent()
        || input.parent() != result.parent()
        || input.file_name() != Some("input.utf8".as_ref())
        || image.file_name() != Some("layout.svg".as_ref())
        || result.file_name() != Some("result.json".as_ref())
        || image.exists()
        || result.exists()
        || !fs::symlink_metadata(input).is_ok_and(|m| m.is_file())
    {
        return 2;
    }
    let select = std::env::var_os("ALLDOC_DIAGRAM_SELECTION").as_deref() == Some("1".as_ref());
    let outcome = std::panic::catch_unwind(|| {
        let mut bytes = Vec::new();
        File::open(input)
            .and_then(|f| {
                f.take((gridcraft_math::MAX_SOURCE_BYTES + 1) as u64)
                    .read_to_end(&mut bytes)
            })
            .map_err(|_| renderer("Could not read the equation source."))?;
        if bytes.len() > gridcraft_math::MAX_SOURCE_BYTES {
            return Err(source(gridcraft_math::SOURCE_TOO_LONG.message.clone()));
        }
        let latex =
            std::str::from_utf8(&bytes).map_err(|_| source("The equation source is not UTF-8."))?;
        expression(latex, select)
    })
    .unwrap_or_else(|_| Err(renderer("Equation rendering failed.")));
    let (metadata, exit) = match outcome {
        Ok(eq) => {
            if write_new(image, eq.svg.as_bytes()).is_err() {
                return 2;
            }
            let mut metadata = json!({"ok":true, "width":eq.width, "height":eq.height,
                "semanticGraph":{"version":1,"status":"unavailable","reason":"unsupported_diagram"}});
            if select {
                metadata["textGeometry"] = eq
                    .selection
                    .unwrap_or_else(|| unavailable_selection("unsupported_math_selection"));
                if metadata.to_string().len()
                    > crate::managed_dot::diagram_text_geometry::MAX_RESULT_BYTES
                {
                    metadata["textGeometry"] = unavailable_selection("resource_limit");
                }
            }
            (metadata, 0)
        }
        Err(error) => {
            let from_source = error.kind == FailureKind::Source;
            (
                json!({"ok":false,"errorKind":if from_source {"source"} else {"renderer"},
                "error":error.message.chars().take(2048).collect::<String>()}),
                if from_source { 1 } else { 2 },
            )
        }
    };
    if write_new(result, metadata.to_string().as_bytes()).is_err() {
        return 2;
    }
    exit
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fraction_has_two_outlines_and_a_bar() {
        let eq = expression(r"\frac{x}{y}", false).unwrap();
        let doc = roxmltree::Document::parse(&eq.svg).unwrap();
        assert_eq!(
            doc.descendants().filter(|n| n.has_tag_name("path")).count(),
            2
        );
        assert!(doc.descendants().any(|n| n.has_tag_name("rect")));
        assert!(eq.width > 0.0 && eq.height > 20.0);
        assert!(!eq.svg.contains("font-family"));
    }

    #[test]
    fn formula_selection_keeps_output_and_uses_measured_fraction_parts() {
        let source = r"\frac{x+y}{2}";
        let ordinary = expression(source, false).unwrap();
        let selected = expression(source, true).unwrap();
        assert_eq!(ordinary.svg, selected.svg);
        assert!(ordinary.selection.is_none());
        let selected = selected.selection.unwrap();
        assert_eq!(selected["text"], "x+y2");
        assert_eq!(selected["clusters"].as_array().unwrap().len(), 4);
        assert_eq!(
            selected["mathGroups"],
            json!([{"kind":"fraction","start":0,"split":3,"end":4}])
        );
    }

    #[test]
    fn script_selection_uses_lower_before_upper_in_measured_math_order() {
        let geometry = expression(r"x_2^2", true).unwrap().selection.unwrap();
        assert_eq!(geometry["text"], "x22");
        assert_eq!(
            geometry["mathGroups"],
            json!([{"kind":"scripts","start":0,"baseEnd":1,"lowerEnd":2,"end":3}])
        );
        assert!(
            geometry["clusters"][1]["top"].as_f64().unwrap()
                > geometry["clusters"][2]["top"].as_f64().unwrap()
        );
    }

    #[test]
    fn overlap_witness_requires_filled_ink_and_respects_work_limit() {
        let path = BezPath::from_svg("M0 0 L10 0 L10 10 L0 10Z M2 2 L2 8 L8 8 L8 2Z").unwrap();
        let bounds = path.bounding_box();
        let ring_cover = [
            Rect::new(0., 0., 2.1, 10.),
            Rect::new(7.9, 0., 10., 10.),
            Rect::new(0., 0., 10., 2.1),
            Rect::new(0., 7.9, 10., 10.),
        ];
        let witness =
            |covers: &[Rect], mut work| uncovered_ink(&path, bounds, covers, 0.001, &mut work);
        assert_eq!(witness(&[], 2048), Some(true));
        assert_eq!(witness(&[bounds], 2048), Some(false));
        assert_eq!(witness(&ring_cover, 2048), Some(false));
        assert_eq!(witness(&ring_cover, 10), None);
    }

    #[test]
    fn positive_explicit_math_space_is_a_local_semantic_boundary() {
        let inspect = |s| expression(s, true).unwrap().selection.unwrap();
        let geometry = inspect(r"1\quad 2");
        assert_eq!(geometry["text"], "12");
        assert_eq!(geometry["mathBreaks"], json!([1]));
        assert_eq!(inspect("1 2")["mathBreaks"], json!([]));
        for grouped in [r"{1\quad}2", r"1{\quad 2}", r"1{\quad}2"] {
            let proof = inspect(grouped);
            assert_eq!(proof["text"], "12");
            assert_eq!(proof["mathBreaks"], json!([1]));
        }
        assert_eq!(inspect(r"a^{b\, c\,}d")["mathBreaks"], json!([2]));
        assert!(expression(r"1\! 2", true).unwrap().selection.is_none());
    }

    #[test]
    fn radical_selection_uses_the_painted_surd_and_excludes_the_vinculum_from_hits() {
        let input = r"\sqrt{x}";
        let ordinary = expression(input, false).unwrap();
        let selected = expression(input, true).unwrap();
        assert_eq!(ordinary.svg, selected.svg);
        let proof = selected.selection.unwrap();
        assert_eq!(proof["text"], "√x");
        assert_eq!(
            proof["mathGroups"],
            json!([{"kind":"radical","start":0,"split":1,"end":2}])
        );
        assert_eq!(proof["clusters"].as_array().unwrap().len(), 2);
        let svg = roxmltree::Document::parse(&ordinary.svg).unwrap();
        let order: Vec<_> = svg
            .root_element()
            .children()
            .filter(roxmltree::Node::is_element)
            .map(|element| element.tag_name().name())
            .collect();
        assert_eq!(order, ["path", "rect", "path"]);
    }

    #[test]
    fn aligned_selection_uses_authored_row_and_cell_order_with_a_neutral_empty_cell() {
        for (input, text, row) in [
            (
                r"\begin{aligned} x &= \frac{1}{2} \\ y &= 2 \end{aligned}",
                "x=12y=2",
                4,
            ),
            (
                r"\begin{align*} a &= b+c \\ &= d \end{align*}",
                "a=b+c=d",
                5,
            ),
        ] {
            let normal = expression(input, false).unwrap();
            let selected = expression(input, true).unwrap();
            assert_eq!(normal.svg, selected.svg);
            let proof = selected.selection.unwrap();
            assert_eq!(proof["text"], text);
            assert_eq!(proof["mathRows"], json!([row]));
            assert_eq!(proof["mathBreaks"], json!([]));
            let rows = proof["clusters"].as_array().unwrap();
            assert_eq!(rows.len(), text.len());
            assert!(rows[..row].iter().all(|earlier| {
                rows[row..].iter().all(|later| {
                    earlier["bottom"].as_f64().unwrap() < later["top"].as_f64().unwrap()
                })
            }));
        }
        let breaks = expression(r"\begin{aligned} 1 & 2 \\ 3 & 4 \end{aligned}", true)
            .unwrap()
            .selection
            .unwrap();
        assert_eq!(breaks["mathBreaks"], json!([1, 3]));
        assert_eq!(breaks["mathRows"], json!([2]));
        let edge = expression(r"\begin{aligned} x\quad &= 1 \\ y &= 2 \end{aligned}", true)
            .unwrap()
            .selection
            .unwrap();
        assert_eq!(edge["mathBreaks"], json!([1]));
        assert_eq!(edge["mathRows"], json!([3]));
        let decimal = expression(r"\begin{aligned} 1 & .5 \\ 2. & 5 \end{aligned}", true)
            .unwrap()
            .selection
            .unwrap();
        assert_eq!(decimal["text"], "1.52.5");
        assert_eq!(decimal["mathRows"], json!([3]));
        assert_eq!(decimal["mathBreaks"], json!([1, 5]));
    }

    #[test]
    fn unsupported_math_semantics_does_not_change_rendered_equation() {
        for input in [
            r"\sqrt[3]{x}",
            r"\frac{x}{}",
            r"\color{red}x",
            r"\begin{align} x &= 1 \\ y &= 2 \end{align}",
            r"\begin{gathered} x=1 \\ y=2 \end{gathered}",
        ] {
            let ordinary = expression(input, false).unwrap();
            let selected = expression(input, true).unwrap();
            assert_eq!(ordinary.svg, selected.svg);
            assert!(selected.selection.is_none());
        }
    }

    #[test]
    fn invalid_and_unresolved_equations_keep_source_failure() {
        for input in [
            " ",
            r"\frac{x}{",
            r"\def\a{x}\a",
            &"x".repeat(gridcraft_math::MAX_SOURCE_BYTES + 1),
        ] {
            assert!(matches!(
                expression(input, true),
                Err(Failure {
                    kind: FailureKind::Source,
                    ..
                })
            ));
        }
        for child in [
            "<text>x</text>",
            "<image href='https://invalid.example/x'/>",
        ] {
            let svg = format!(
                "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 20 20'>{child}</svg>"
            );
            assert!(matches!(
                outline_svg(&svg, None),
                Err(Failure {
                    kind: FailureKind::Source,
                    ..
                })
            ));
        }
    }
}
