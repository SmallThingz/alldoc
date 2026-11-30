//! Extract only the final sanitized Graphviz ancestry and elements identified by
//! the emit/normalize receipts. Unsupported ancestry and nested text stay omitted.
use super::diagram_text_geometry::PaintFrame;
use quick_xml::{
    Reader, XmlVersion,
    events::{BytesStart, Event},
};
use std::{
    collections::{BTreeMap, BTreeSet},
    ops::Range,
};

pub(super) type Attributes = BTreeMap<String, String>;
pub(super) struct Leaf {
    pub name: String,
    pub node: Option<usize>,
    pub frame: PaintFrame,
    pub element: Range<usize>,
    pub content: Range<usize>,
    pub attributes: Attributes,
}
fn attributes(tag: &BytesStart<'_>) -> Option<Attributes> {
    tag.attributes()
        .map(|item| {
            let attribute = item.ok()?;
            Some((
                attribute.key.as_ref().to_owned(),
                attribute
                    .normalized_value(XmlVersion::Implicit1_0)
                    .ok()?
                    .into_owned(),
            ))
        })
        .collect()
}
pub(super) fn finite(input: &str) -> Option<f64> {
    input.parse::<f64>().ok().filter(|n| n.is_finite())
}
fn numbers<const N: usize>(input: &str) -> Option<[f64; N]> {
    let mut parts = input.split_ascii_whitespace();
    let mut values = [0.0; N];
    for value in &mut values {
        *value = finite(parts.next()?)?;
    }
    parts.next().is_none().then_some(values)
}
fn root(a: &Attributes) -> Option<PaintFrame> {
    if a.keys().any(|key| {
        !matches!(
            key.as_str(),
            "viewBox" | "xmlns" | "xmlns:xlink" | "width" | "height"
        )
    }) || a.get("xmlns")? != "http://www.w3.org/2000/svg"
    {
        return None;
    }
    let v = numbers::<4>(a.get("viewBox")?)?;
    if v[2] <= 0.0
        || v[3] <= 0.0
        || finite(a.get("width")?)? != v[2]
        || finite(a.get("height")?)? != v[3]
    {
        return None;
    }
    Some(PaintFrame {
        matrix: [1.0, 0.0, 0.0, 1.0, 0.0, 0.0],
        view_box: v,
    })
}
fn group(parent: PaintFrame, a: &Attributes) -> Option<PaintFrame> {
    if a.keys()
        .any(|key| !matches!(key.as_str(), "id" | "class" | "transform"))
    {
        return None;
    }
    let Some(transform) = a.get("transform") else {
        return Some(parent);
    };
    let transform = transform.strip_prefix("scale(")?;
    let (scale, transform) = transform.split_once(") rotate(")?;
    let (rotate, translate) = transform.split_once(") translate(")?;
    let [tx, ty] = numbers::<2>(translate.strip_suffix(')')?)?;
    let [sx, sy] = numbers::<2>(scale)?;
    if sx <= 0.0 || sy <= 0.0 || finite(rotate)? != 0.0 {
        return None;
    }
    let [a, _, _, d, e, f] = parent.matrix;
    let matrix = [a * sx, 0.0, 0.0, d * sy, e + a * sx * tx, f + d * sy * ty];
    if !matrix.iter().all(|v| v.is_finite()) {
        return None;
    }
    Some(PaintFrame { matrix, ..parent })
}
struct Open {
    kind: &'static str,
    frame: Option<PaintFrame>,
    leaf: Option<Leaf>,
}
pub(super) fn leaves(svg: &str, wanted: &BTreeSet<usize>) -> Option<(BTreeMap<usize, Leaf>, Option<super::dot_census::Census>)> {
    let mut result = BTreeMap::new();
    let mut census = Some(super::dot_census::Census::default());
    let mut stack: Vec<Open> = Vec::new();
    let mut reader = Reader::from_str(svg);
    loop {
        let before = usize::try_from(reader.buffer_position()).ok()?;
        let event = reader.read_event().ok()?;
        let after = usize::try_from(reader.buffer_position()).ok()?;
        match event {
            Event::Start(tag) => {
                let name = tag.name();
                let name: &str = name.as_ref();
                if let Some(parent) = stack.last_mut() {
                    parent.leaf = None;
                }
                let parent = stack.last().and_then(|p| p.frame);
                let kind = match name { "svg" => "svg", "g" => "g", _ => "other" };
                let decoded = if census.is_some() || matches!(name, "svg" | "g") || wanted.contains(&before) { attributes(&tag) } else { None };
                let context = match (name, stack.len(), parent) {
                    ("svg", 0, _) => root(decoded.as_ref()?),
                    ("g", _, Some(parent)) => group(parent, decoded.as_ref()?),
                    _ => None,
                };
                if census.is_some() {
                    let ok = decoded.as_ref().and_then(|a| census.as_mut()?.open(name, stack.len(), stack.last().map(|p|p.kind), a, wanted.contains(&before), context));
                    if ok.is_none() { census=None; }
                }
                let leaf = if wanted.contains(&before) && matches!(name, "text" | "path") {
                    parent
                        .map(|frame| {
                            decoded.map(|attributes| Leaf {
                                name: name.to_owned(),
                                node: census.as_ref().and_then(|c|c.node()),
                                frame,
                                element: before..after,
                                content: after..after,
                                attributes,
                            })
                        })
                        .flatten()
                } else {
                    None
                };
                stack.push(Open {
                    kind, frame: context,
                    leaf,
                });
            }
            Event::End(_) => {
                if let Some(c)=&mut census { c.close(stack.len()); }
                if let Some(mut leaf) = stack.pop()?.leaf {
                    leaf.element.end = after;
                    leaf.content.end = before;
                    result.insert(leaf.element.start, leaf);
                }
            }
            Event::Text(_) | Event::GeneralRef(_) => {}
            Event::Eof => return stack.is_empty().then_some((result,census)),
            _ => return None, // normalized worker emits paired elements and escaped UTF-8 text
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn receipts_follow_real_rounded_ancestors_ignore_decorative_paths_and_drop_hidden_or_nested_spans()
     {
        let svg = r#"<svg xmlns="http://www.w3.org/2000/svg" viewBox="-2 -3 120 110" width="120" height="110"><g transform="scale(1.25 2) rotate(0) translate(4.7 11.09)"><path d="M0 0"></path><text x="7.23">A&amp;B</text><g style="display:none"><text>B</text></g><text><tspan>C</tspan></text></g></svg>"#;
        let wanted: BTreeSet<_> = svg.match_indices("<text").map(|(at, _)| at).collect();
        let (found,_) = leaves(svg, &wanted).unwrap();
        assert_eq!(found.len(), 1);
        let (_, leaf) = found.first_key_value().unwrap();
        assert_eq!(
            leaf.frame.matrix,
            [1.25, 0.0, 0.0, 2.0, 1.25 * 4.7, 2.0 * 11.09]
        );
        assert_eq!(&svg[leaf.content.clone()], "A&amp;B");
        assert_eq!(
            &svg[leaf.element.clone()],
            r#"<text x="7.23">A&amp;B</text>"#
        );
    }
    #[test]
    fn census_requires_every_painted_label_to_have_an_occurrence() {
        let svg = r##"<svg xmlns="http://www.w3.org/2000/svg" width="100" height="100" viewBox="0 0 100 100"><g id="g" class="graph"><g id="a" class="node"><ellipse fill="none" stroke="#101010" cx="40" cy="20" rx="25" ry="15"></ellipse><text>A</text></g><g id="b" class="node"><ellipse fill="none" stroke="#101010" cx="40" cy="70" rx="25" ry="15"></ellipse><text>A</text></g></g></svg>"##;
        let wanted: BTreeSet<_> = svg.match_indices("<text>").map(|(index, _)| index).collect();
        let (tags, census) = leaves(svg, &wanted).unwrap();
        assert!(census.is_some());
        assert_eq!(tags.values().map(|leaf| leaf.node).collect::<Vec<_>>(), [Some(0), Some(1)]);
        let (direct, incomplete) = leaves(svg, &BTreeSet::from([*wanted.first().unwrap()])).unwrap();
        assert_eq!(direct.len(), 1);
        assert!(incomplete.is_none());
        let extra = svg.replace("</svg>", "<path d=\"M0 0L2 2\"></path></svg>");
        assert!(leaves(&extra, &wanted).unwrap().1.is_none());
    }
}
