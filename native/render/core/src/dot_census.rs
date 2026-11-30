//! Optional proof for a vertically ordered collection of plain Graphviz ellipse or rectangular nodes.
//! Coordinates are in the untranslated graph frame. Unsupported paint leaves direct labels partial.
use super::diagram_text_geometry::{MAX_CLUSTERS, PaintFrame};
use super::dot_selection_svg::{Attributes, finite};

#[derive(Clone, Copy, Debug)]
pub(super) struct Bounds {
    x0: f64,
    y0: f64,
    x1: f64,
    y1: f64,
}
impl Bounds {
    pub fn new(x0: f64, y0: f64, x1: f64, y1: f64) -> Option<Self> {
        ([x0, y0, x1, y1].iter().all(|x| x.is_finite()) && x0 <= x1 && y0 <= y1).then_some(Self {
            x0,
            y0,
            x1,
            y1,
        })
    }
    pub fn union(self, b: Self) -> Self {
        Self {
            x0: self.x0.min(b.x0),
            y0: self.y0.min(b.y0),
            x1: self.x1.max(b.x1),
            y1: self.y1.max(b.y1),
        }
    }
    fn pad(self, n: f64) -> Option<Self> {
        Self::new(self.x0 - n, self.y0 - n, self.x1 + n, self.y1 + n)
    }
    fn clearance(self, inner: Self) -> f64 {
        (inner.x0 - self.x0)
            .min(inner.y0 - self.y0)
            .min(self.x1 - inner.x1)
            .min(self.y1 - inner.y1)
    }
}
#[derive(Clone, Copy)]
enum Outline {
    Ellipse(Bounds),
    Rectangle(Bounds),
}
impl Outline {
    // Both variants store the outer extent of a default, one-unit stroke.
    fn outer(self) -> Bounds {
        match self {
            Self::Ellipse(bounds) | Self::Rectangle(bounds) => bounds,
        }
    }
    fn clearance(self, b: Bounds) -> f64 {
        let ellipse = match self {
            Self::Rectangle(outer) => return outer.clearance(b) - 1.0,
            Self::Ellipse(ellipse) => ellipse,
        };
        // The ellipse was inflated by half a unit when stored. Bound distance to
        // its inner stroke by mapping all four corners into the unit circle.
        let (cx, cy) = (
            (ellipse.x0 + ellipse.x1) * 0.5,
            (ellipse.y0 + ellipse.y1) * 0.5,
        );
        let (rx, ry) = (
            (ellipse.x1 - ellipse.x0) * 0.5 - 0.5,
            (ellipse.y1 - ellipse.y0) * 0.5 - 0.5,
        );
        let dx = (cx - b.x0).abs().max((b.x1 - cx).abs()) / rx;
        let dy = (cy - b.y0).abs().max((b.y1 - cy).abs()) / ry;
        rx.min(ry) * (1. - dx.hypot(dy)) - 0.5
    }
}
#[derive(Default)]
struct Node {
    outline: Option<Outline>,
    occupied: Option<Bounds>,
    text_opened: bool,
}
#[derive(Clone, Copy)]
enum Object {
    Node(usize),
    Edge,
}
#[derive(Default)]
pub(super) struct Census {
    page: Option<Bounds>,
    translation_y: Option<f64>,
    graph_seen: bool,
    current: Option<Object>,
    nodes: Vec<Node>,
    edges: Vec<Bounds>,
    edge_line: bool,
    edge_arrow: bool,
}
fn attrs(a: &Attributes, keys: &[&str]) -> bool {
    a.len() == keys.len() && keys.iter().all(|k| a.contains_key(*k))
}
fn opaque(value: &str) -> bool {
    value.len() == 7
        && value.starts_with('#')
        && value.as_bytes()[1..].iter().all(u8::is_ascii_hexdigit)
}
fn pair(s: &str) -> Option<(f64, f64)> {
    let (x, y) = s.split_once(',')?;
    Some((finite(x)?, finite(y)?))
}
fn hull(points: &[(f64, f64)]) -> Option<Bounds> {
    let (&(x, y), tail) = points.split_first()?;
    let mut b = Bounds::new(x, y, x, y)?;
    for &(x, y) in tail {
        b = b.union(Bounds::new(x, y, x, y)?);
    }
    Some(b)
}
fn rectangle(points: &str) -> Option<Bounds> {
    let mut iter = points.split_ascii_whitespace();
    let [a, b, c, d] = [
        pair(iter.next()?)?,
        pair(iter.next()?)?,
        pair(iter.next()?)?,
        pair(iter.next()?)?,
    ];
    if pair(iter.next()?)? != a || iter.next().is_some() || a.0 == c.0 || a.1 == c.1 {
        return None;
    }
    // Opposite corners must be distinct on both axes. The other two must be the
    // remaining exact corners in perimeter order (either winding or start point).
    let horizontal = (c.0, a.1);
    let vertical = (a.0, c.1);
    if (b, d) != (horizontal, vertical) && (b, d) != (vertical, horizontal) {
        return None;
    }
    Bounds::new(a.0.min(c.0), a.1.min(c.1), a.0.max(c.0), a.1.max(c.1))?.pad(0.5)
}
impl Census {
    pub fn translation_y(&self) -> Option<f64> {
        self.translation_y
    }
    pub fn open(
        &mut self,
        name: &str,
        depth: usize,
        parent: Option<&str>,
        a: &Attributes,
        owned: bool,
        frame: Option<PaintFrame>,
    ) -> Option<()> {
        match (depth, parent, name) {
            (0, None, "svg") => {
                frame?;
            }
            (1, Some("svg"), "g") if !self.graph_seen && a.get("class")?.as_str() == "graph" => {
                let frame = frame?;
                let [1., 0., 0., 1., tx, ty] = frame.matrix else {
                    return None;
                };
                let [x, y, w, h] = frame.view_box;
                self.page = Bounds::new(x - tx, y - ty, x + w - tx, y + h - ty);
                self.translation_y = Some(ty);
                self.graph_seen = true;
            }
            (2, Some("g"), "g") if self.graph_seen && attrs(a, &["id", "class"]) => {
                self.current = Some(match a.get("class")?.as_str() {
                    "node" if self.nodes.len() < MAX_CLUSTERS => {
                        self.nodes.try_reserve(1).ok()?;
                        self.nodes.push(Node::default());
                        Object::Node(self.nodes.len() - 1)
                    }
                    "edge" => {
                        self.edge_line = false;
                        self.edge_arrow = false;
                        Object::Edge
                    }
                    _ => return None,
                });
            }
            (2 | 3, Some("g"), "title") if a.is_empty() => {}
            (3, Some("g"), "ellipse") => {
                let Object::Node(i) = self.current? else {
                    return None;
                };
                let node = &mut self.nodes[i];
                if node.outline.is_some()
                    || node.text_opened
                    || !attrs(a, &["fill", "stroke", "cx", "cy", "rx", "ry"])
                    || a["fill"] != "none"
                    || !opaque(&a["stroke"])
                {
                    return None;
                }
                let (x, y, rx, ry) = (
                    finite(&a["cx"])?,
                    finite(&a["cy"])?,
                    finite(&a["rx"])?,
                    finite(&a["ry"])?,
                );
                if rx <= 0. || ry <= 0. {
                    return None;
                }
                node.outline = Some(Outline::Ellipse(
                    Bounds::new(x - rx, y - ry, x + rx, y + ry)?.pad(0.5)?,
                ));
            }
            (3, Some("g"), "polygon")
                if !owned && matches!(self.current, Some(Object::Node(_))) =>
            {
                let i = self.node()?;
                let node = &mut self.nodes[i];
                if node.outline.is_some()
                    || node.text_opened
                    || !attrs(a, &["fill", "stroke", "points"])
                    || a["fill"] != "none"
                    || !opaque(&a["stroke"])
                {
                    return None;
                }
                node.outline = Some(Outline::Rectangle(rectangle(&a["points"])?));
            }
            (3, Some("g"), "text") if owned => {
                let Object::Node(i) = self.current? else {
                    return None;
                };
                let node = &mut self.nodes[i];
                node.outline?;
                node.text_opened = true;
            }
            (3, Some("g"), "path")
                if !owned
                    && matches!(self.current, Some(Object::Edge))
                    && !self.edge_line
                    && !self.edge_arrow =>
            {
                if !attrs(a, &["fill", "stroke", "d"])
                    || a["fill"] != "none"
                    || !opaque(&a["stroke"])
                {
                    return None;
                }
                // The pinned svg_bezier writes an absolute M and then C with comma-paired points.
                // Limit this optional proof to a single cubic (all control points, not just its ends).
                let (start, curve) = a["d"].strip_prefix('M')?.split_once('C')?;
                let mut cs = curve.split_ascii_whitespace();
                let b = hull(&[
                    pair(start)?,
                    pair(cs.next()?)?,
                    pair(cs.next()?)?,
                    pair(cs.next()?)?,
                ])?;
                if cs.next().is_some() {
                    return None;
                }
                self.edge_line = true;
                self.add_edge(b)?;
            }
            (3, Some("g"), "polygon")
                if !owned
                    && matches!(self.current, Some(Object::Edge))
                    && self.edge_line
                    && !self.edge_arrow =>
            {
                if !attrs(a, &["fill", "stroke", "points"])
                    || !opaque(&a["fill"])
                    || !opaque(&a["stroke"])
                {
                    return None;
                }
                let mut ps = a["points"].split_ascii_whitespace();
                let p = pair(ps.next()?)?;
                let b = hull(&[p, pair(ps.next()?)?, pair(ps.next()?)?])?;
                if pair(ps.next()?)? != p || ps.next().is_some() {
                    return None;
                }
                self.edge_arrow = true;
                self.add_edge(b)?;
            }
            _ => return None,
        }
        Some(())
    }
    fn add_edge(&mut self, b: Bounds) -> Option<()> {
        if self.edges.len() >= MAX_CLUSTERS {
            return None;
        }
        self.edges.try_reserve(1).ok()?;
        // width=1 and default SVG miterlimit=4; use a conservative full-width multiple.
        self.edges.push(b.pad(4.)?);
        Some(())
    }
    pub fn node(&self) -> Option<usize> {
        match self.current? {
            Object::Node(i) => Some(i),
            Object::Edge => None,
        }
    }
    pub fn close(&mut self, depth: usize) {
        if depth == 3 {
            self.current = None;
        }
    }
    pub fn label(&mut self, i: usize, b: Bounds) -> Option<()> {
        let n = self.nodes.get_mut(i)?;
        if !n.text_opened || n.occupied.replace(b).is_some() {
            return None;
        }
        Some(())
    }
    pub fn gap(&self, count: usize) -> Option<f64> {
        if count == 0 || count != self.nodes.len() {
            return None;
        }
        let page = self.page?;
        let mut gap = f64::INFINITY;
        for (i, n) in self.nodes.iter().enumerate() {
            let b = n.occupied?;
            let outline = n.outline?;
            gap = gap.min(page.clearance(b));
            let clearance = outline.clearance(b);
            if !clearance.is_finite() {
                return None;
            }
            gap = gap.min(clearance);
            if i > 0 {
                let prev = &self.nodes[i - 1];
                let prior = prev.occupied?;
                gap = gap
                    .min(b.y0 - prior.y1)
                    .min(b.y0 - prev.outline?.outer().y1)
                    .min(outline.outer().y0 - prior.y1);
            }
        }
        // Accepted bands are strictly ordered. Check the nearest bands for each unrelated primitive.
        if gap <= 0. {
            return None;
        }
        for edge in &self.edges {
            let i = self
                .nodes
                .partition_point(|n| n.occupied.unwrap().y1 < edge.y0);
            if i > 0 {
                gap = gap.min(edge.y0 - self.nodes[i - 1].occupied?.y1);
            }
            if i < count {
                gap = gap.min(self.nodes[i].occupied?.y0 - edge.y1);
            }
        }
        (gap.is_finite() && gap > 0.).then_some(gap)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn fixture() -> Census {
        let b = |a, c, d, e| Bounds::new(a, c, d, e).unwrap();
        let node = |cy| Node {
            outline: Some(Outline::Ellipse(b(-30.5, cy - 15.5, 30.5, cy + 15.5))),
            occupied: Some(b(-10., cy - 4., 10., cy + 4.)),
            text_opened: true,
        };
        Census {
            page: Some(b(-40., -26., 40., 85.)),
            nodes: vec![node(0.), node(60.)],
            edges: vec![b(-3., 20., 3., 40.)],
            ..Default::default()
        }
    }
    #[test]
    fn rectangular_outline_requires_the_exact_unfilled_perimeter_before_its_label() {
        let mut census = fixture();
        census.nodes.truncate(1);
        census.edges.clear();
        census.nodes[0] = Node::default();
        census.current = Some(Object::Node(0));
        let mut attrs = Attributes::from([
            ("fill".into(), "none".into()),
            ("stroke".into(), "#20232a".into()),
            ("points".into(), "30,-15 -30,-15 -30,15 30,15 30,-15".into()),
        ]);
        attrs.insert("stroke-width".into(), "4".into());
        assert!(
            census
                .open("polygon", 3, Some("g"), &attrs, false, None)
                .is_none()
        );
        attrs.remove("stroke-width");
        census
            .open("polygon", 3, Some("g"), &attrs, false, None)
            .unwrap();
        assert!(
            census
                .open("polygon", 3, Some("g"), &attrs, false, None)
                .is_none()
        );
        census
            .open("text", 3, Some("g"), &Attributes::new(), true, None)
            .unwrap();
        census
            .label(0, Bounds::new(-10., -4., 10., 4.).unwrap())
            .unwrap();
        assert_eq!(census.gap(1), Some(10.5));
        census.nodes[0].occupied = Bounds::new(-29.5, -4., 10., 4.);
        assert!(census.gap(1).is_none());
        assert!(rectangle("0,0 0,3 4,3 4,0 0,0").is_some());
        for malformed in [
            "0,0 4,3 4,0 0,3 0,0",
            "0,0 3,0 4,3 0,3 0,0",
            "0,0 0,0 0,3 0,3 0,0",
            "0,0 4,0 4,3 0,3",
            "0,0 4,0 4,3 0,3 0,0 0,0",
        ] {
            assert!(rectangle(malformed).is_none());
        }
    }
    #[test]
    fn one_plain_node_requires_one_owned_label_and_positive_clearance() {
        let mut c = fixture();
        c.edges.clear();
        c.nodes.truncate(1);
        let ink = c.nodes[0].occupied.take().unwrap();
        assert!(c.gap(0).is_none());
        assert!(c.gap(1).is_none());
        c.label(0, ink).unwrap();
        assert!(c.gap(1).unwrap() > 2.);
        c.nodes.clear();
        assert!(c.gap(0).is_none());
    }

    #[test]
    fn disjoint_ordered_occurrences_require_positive_clearance_and_complete_count() {
        let mut c = fixture();
        assert!(c.gap(2).unwrap() > 2.);
        assert!(c.gap(1).is_none());
        assert!(c.label(0, Bounds::new(0., 0., 1., 1.).unwrap()).is_none());
        let mut c = fixture();
        c.nodes.swap(0, 1);
        assert!(c.gap(2).is_none());
        let mut c = fixture();
        c.edges.push(Bounds::new(-1., -3., 1., 3.).unwrap());
        assert!(c.gap(2).is_none());
        let mut c = fixture();
        c.nodes[0].occupied = Bounds::new(-29., -14., 29., 14.);
        assert!(c.gap(2).is_none());
    }
}
