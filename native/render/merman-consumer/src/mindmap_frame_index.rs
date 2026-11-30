//! Build Mindmap's occurrence index after the caller validates the layer tree.
//! This index alone gives no visibility, geometry or selection credit.
use super::{
    CapturedFrame, Document, Failure, HashMap, HashSet, Node, OperationControl, checkpoint,
};
use merman::model::families::mindmap::MindmapDiagramRenderModel;
use sha2::{Digest, Sha256};

const MAX_NODES: usize = 16;
const READER_CSS: [u8; 32] = [
    0xfb, 0xb, 0x81, 0xad, 0x21, 0x64, 0x3c, 0x16, 0x3b, 0x16, 0x56, 0xb, 0xe9, 0x80, 0xc1, 0x21,
    0x1c, 0x95, 0xb7, 0x8e, 0xf2, 0x4f, 0x62, 0x8c, 0xe0, 0xe9, 0x42, 0x79, 0x63, 0x64, 0xd7, 0x22,
];
const ROOT_CSS: [u8; 32] = [
    0xb2, 0x53, 0x97, 0xc2, 0xf6, 0xff, 0xe8, 0xff, 0x0b, 0xdc, 0xc5, 0xcf, 0x23, 0x9c, 0x87, 0x54,
    0xb4, 0x08, 0xf6, 0x87, 0xad, 0xc7, 0xb8, 0x7b, 0x5c, 0xe1, 0x18, 0xcf, 0xe5, 0xb8, 0x83, 0xf1,
];

fn label_definitions<'d, 'x>(
    doc: &'d Document<'x>,
    nodes: Node<'d, 'x>,
    trusted_style: bool,
    gradient: Option<Node<'d, 'x>>,
    model: &MindmapDiagramRenderModel,
    control: &OperationControl,
) -> Result<Option<(HashMap<&'d str, Node<'d, 'x>>, bool)>, Failure> {
    if !(1..=MAX_NODES).contains(&model.nodes.len()) || model.edges.len() != model.nodes.len() - 1 {
        return Ok(None);
    }
    let root = doc.root_element();
    let mut styles = doc.descendants().filter(|n| n.has_tag_name("style"));
    let Some(style) = styles.next() else {
        return Ok(None);
    };
    let Some(css) = style
        .first_child()
        .filter(Node::is_text)
        .and_then(|n| n.text())
    else {
        return Ok(None);
    };
    if !trusted_style && !matches!(css.len(), 16389 | 16393) {
        return Ok(None);
    }
    let reader_ink = if trusted_style { false } else { match (css.len(), <[u8; 32]>::from(Sha256::digest(css.as_bytes()))) {
        (16393, ROOT_CSS) => false,
        (16389, READER_CSS) => true,
        _ => return Ok(None),
    }};
    if styles.next().is_some()
        || style.parent_element() != Some(root)
        || style.attributes().len() != 0
        || style.children().count() != 1
        || root.attribute("id") != Some("mindmap")
        || root.attribute("class") != Some("mindmapDiagram")
        || !nodes.has_tag_name("g")
        || nodes.attribute("class") != Some("nodes")
        || nodes.attributes().len() != 1
        || !nodes.parent_element().is_some_and(|scene| {
            scene.has_tag_name("g")
                && scene.attributes().len() == 0
                && scene.parent_element() == Some(root)
        })
    {
        return Ok(None);
    }
    let mut owners = nodes.children().filter(Node::is_element);
    let mut permitted_aliases = HashMap::new();
    for (ordinal, typed) in model.nodes.iter().enumerate() {
        checkpoint(control)?;
        let Some(owner) = owners.next() else {
            return Ok(None);
        };
        let expected = format!("mindmap-node_{ordinal}");
        if typed.id != ordinal.to_string()
            || typed.dom_id != format!("node_{ordinal}")
            || typed.icon.is_some()
            || !typed.css_styles.is_empty()
            || !owner.has_tag_name("g")
            || owner.attribute("id") != Some(expected.as_str())
            || owner.attribute("data-look") != Some("classic")
        {
            return Ok(None);
        }
        let Some(shell) = owner.first_element_child() else {
            return Ok(None);
        };
        match typed.shape.as_str() {
            "defaultMindmapNode"
                if shell.has_tag_name("path")
                    && shell.attribute("class") == Some("node-bkg node-0")
                    && shell.attribute("id") == Some(expected.as_str())
                    && shell.attributes().len() == 3
                    && shell.has_attribute("d")
                    && shell.first_element_child().is_none() =>
            {
                permitted_aliases.insert(expected, (owner.id(), shell.id()));
            }
            "mindmapCircle"
                if ordinal == 0
                    && shell.has_tag_name("circle")
                    && shell.attribute("class") == Some("basic label-container")
                    && !shell.has_attribute("id") => {}
            _ => return Ok(None),
        }
    }
    if owners.next().is_some() {
        return Ok(None);
    }
    let mut ids = HashMap::new();
    let mut matching_pairs = HashSet::new();
    let mut defs = HashMap::new();
    for n in doc.descendants().filter(Node::is_element) {
        checkpoint(control)?;
        let gradient_member = matches!(n.tag_name().name(), "linearGradient" | "stop") && gradient.is_some_and(|d| n.parent_element()==Some(d) || n.parent_element().and_then(|p| p.parent_element())==Some(d));
        if n.tag_name().namespace() != Some("http://www.w3.org/2000/svg")
            || !gradient_member && !matches!(
                n.tag_name().name(),
                "svg"
                    | "g"
                    | "style"
                    | "defs"
                    | "filter"
                    | "feDropShadow"
                    | "marker"
                    | "polygon"
                    | "path"
                    | "circle"
                    | "line"
                    | "rect"
                    | "use"
            )
        {
            return Ok(None);
        }
        if let Some(id) = n.attribute("id")
            && let Some(previous) = ids.insert(id, n.id())
        {
            if permitted_aliases.get(id) != Some(&(previous, n.id())) || !matching_pairs.insert(id)
            {
                return Ok(None);
            }
        }
        for a in n.attributes() {
            // The pinned stylesheet is checked separately. Any encoded or ambiguous reference
            // elsewhere fails closed. Only plain percentage dimensions on <filter> are needed.
            let v = a.value();
            let percent_dimension = n.has_tag_name("filter")
                && matches!(a.name(), "x" | "y" | "width" | "height")
                && v.strip_suffix('%')
                    .and_then(|s| s.parse::<f64>().ok())
                    .is_some_and(f64::is_finite);
            if a.namespace().is_some()
                || v.contains('\\')
                || v.contains("/*")
                || v.contains('%') && !percent_dimension && !gradient_member
            {
                return Ok(None);
            }
            // A single substring gate is sufficient for ALL family aliases, including bare IDREF
            // tokens and fragment URLs. No per-alias scan of long glyph path attributes.
            if a.name() != "id" && (v.contains("mindmap-node_") || gradient.is_some() && v.contains("mindmap-gradient")) {
                return Ok(None);
            }
        }
        if n.has_attribute("data-merman-prepared-paint") {
            let Some(owner) = n.parent_element().and_then(|v| v.parent_element()) else {
                return Ok(None);
            };
            let Some(id) = owner.attribute("id") else {
                return Ok(None);
            };
            if !owner
                .parent_element()
                .is_some_and(|d| d.has_tag_name("defs") && d.parent_element() == Some(root))
                || defs.len() >= model.nodes.len()
                || defs.insert(id, n).is_some()
            {
                return Ok(None);
            }
        }
    }
    if matching_pairs.len() != permitted_aliases.len() || defs.len() != model.nodes.len() {
        return Ok(None);
    }
    Ok(Some((defs, reader_ink)))
}

/// Edges paint before all node backdrops. Their empty label containers must not contribute text.
fn edge_layers(
    paths: Node<'_, '_>,
    labels: Node<'_, '_>,
    model: &MindmapDiagramRenderModel,
) -> Option<()> {
    let mut paths = paths.children().filter(Node::is_element);
    let mut labels = labels.children().filter(Node::is_element);
    for edge in &model.edges {
        let path = paths.next()?;
        let label = labels.next()?;
        let inner = only_child(label)?;
        let id = format!("mindmap-{}", edge.id);
        let class = format!("edge-thickness-normal edge-pattern-solid {}", edge.classes);
        if edge.thickness != "normal"
            || !path.has_tag_name("path")
            || path.attributes().len() != 8
            || path.attribute("id") != Some(id.as_str())
            || path.attribute("class") != Some(class.as_str())
            || path.attribute("data-id") != Some(edge.id.as_str())
            || path.attribute("data-look") != Some("classic")
            || path.attribute("data-edge") != Some("true")
            || path.attribute("data-et") != Some("edge")
            || !path.has_attribute("data-points")
            || !path.has_attribute("d")
            || path.first_element_child().is_some()
            || !group(label, "edgeLabel")
            || !inner.has_tag_name("g")
            || inner.attributes().len() != 3
            || inner.attribute("class") != Some("label")
            || inner.attribute("data-id") != Some(edge.id.as_str())
            || inner.attribute("transform") != Some("translate(0, 0)")
            || inner.first_element_child().is_some()
        {
            return None;
        }
    }
    (paths.next().is_none() && labels.next().is_none()).then_some(())
}
fn only_child<'a, 'b>(node: Node<'a, 'b>) -> Option<Node<'a, 'b>> {
    node.first_element_child()
        .filter(|c| c.next_sibling_element().is_none())
}
fn group(node: Node<'_, '_>, class: &str) -> bool {
    node.has_tag_name("g") && node.attributes().len() == 1 && node.attribute("class") == Some(class)
}
fn interior(outer: [f64; 4], ink: [f64; 4]) -> f64 {
    (ink[0] - outer[0])
        .min(ink[1] - outer[1])
        .min(outer[2] - ink[2])
        .min(outer[3] - ink[3])
}
pub(super) fn inventory(
    doc: &Document<'_>,
    model: &MindmapDiagramRenderModel,
    witness: Option<&merman_render::model::mindmap_witness::MindmapSelectionWitness>,
    receipts: &[super::CapturedPaintReceipt],
    occurrences: &HashMap<usize, usize>,
    view: [f64; 4],
    control: &OperationControl,
) -> Result<Option<(super::MindmapProof, Vec<CapturedFrame>)>, Failure> {
    let n = model.nodes.len();
    if !(1..=MAX_NODES).contains(&n) || receipts.len() != n || occurrences.len() != n {
        return Ok(None);
    }
    let root = doc.root_element();
    let mut children = root.children().filter(Node::is_element);
    let Some(style) = children.next().filter(|s| s.has_tag_name("style")) else { return Ok(None); };
    let mut scene = children.next();
    let gradient = if witness.is_some() && scene.is_some_and(|n| n.has_tag_name("defs")) {
        let gradient = scene; scene = children.next(); gradient
    } else { None };
    let attested = if let Some(witness) = witness {
        let raw = &doc.input_text()[style.range()];
        let Some(css) = raw.strip_prefix("<style>").and_then(|s|s.strip_suffix("</style>")) else { return Ok(None); };
        let Some(rows) = witness.verified_rows(css, gradient.map(|g| &doc.input_text()[g.range()])) else { return Ok(None); };
        if rows.len()!=n { return Ok(None); }
        Some(rows)
    } else { None };
    let Some(scene) = scene
        .filter(|s| s.has_tag_name("g") && s.attributes().len() == 0)
    else {
        return Ok(None);
    };
    if children.any(|d| !d.has_tag_name("defs") || d.attributes().len() != 0) {
        return Ok(None);
    }
    let mut layers = scene
        .children()
        .filter(Node::is_element)
        .skip_while(|e| e.has_tag_name("marker"));
    let (Some(sub), Some(edges), Some(labels), Some(nodes)) =
        (layers.next(), layers.next(), layers.next(), layers.next())
    else {
        return Ok(None);
    };
    if layers.next().is_some()
        || !group(sub, "subgraphs")
        || sub.first_element_child().is_some()
        || !group(edges, "edgePaths")
        || !group(labels, "edgeLabels")
        || !group(nodes, "nodes")
        || edge_layers(edges, labels, model).is_none()
    {
        return Ok(None);
    }
    let Some((defs, reader_ink)) = label_definitions(doc, nodes, attested.is_some(), gradient, model, control)? else {
        return Ok(None);
    };
    if root.attributes().any(|a| {
        !matches!(
            a.name(),
            "id" | "class"
                | "width"
                | "height"
                | "viewBox"
                | "role"
                | "aria-roledescription"
                | "style"
        )
    }) || root.attribute("aria-roledescription") != Some("mindmap")
        || !root
            .attribute("style")
            .and_then(|s| s.strip_prefix("max-width:"))
            .and_then(|s| s.strip_suffix("px"))
            .and_then(|s| s.parse::<f64>().ok())
            .is_some_and(|v| v.is_finite() && v > 0.)
        || doc.descendants().filter(|e| e.has_tag_name("use")).count() != n
    {
        return Ok(None);
    }
    let Some(coords) = super::ProjectedCoordinates::new(view) else {
        return Ok(None);
    };
    let [x, y, w, h] = view;
    let norm = |b: [f64; 4]| {
        [
            (b[0] - x) / w,
            (b[1] - y) / h,
            (b[2] - x) / w,
            (b[3] - y) / h,
        ]
    };
    let mut frames = Vec::with_capacity(n);
    let mut checks = Vec::with_capacity(n);
    let mut rows = Vec::with_capacity(n);
    let mut painted = Vec::with_capacity(n);
    let mut solid = f64::INFINITY;
    let mut clipped = f64::INFINITY;
    let mut used = HashSet::new();
    for (i, (owner, typed)) in nodes
        .children()
        .filter(Node::is_element)
        .zip(&model.nodes)
        .enumerate()
    {
        checkpoint(control)?;
        let result = (|| {
            let expected_class = format!("node {}", typed.css_classes);
            let color = if let Some(rows) = attested {
                let row = rows.get(i)?;
                if row.ordinal != i || typed.section.unwrap_or(-1) != row.section { return None; }
                row.glyph.as_str()
            } else { match (i, typed.css_classes.as_str()) {
                (0, "mindmap-node section-root section--1") => "#ffffff",
                (1.., "mindmap-node section-0" | "mindmap-node section-1") => "black",
                (1.., "mindmap-node section-2") => {
                    if reader_ink {
                        "black"
                    } else {
                        "#ffffff"
                    }
                }
                _ => return None,
            }};
            if owner.attributes().len() != 4
                || owner.attribute("class") != Some(expected_class.as_str())
                || typed.is_group
                || typed.label.trim().is_empty()
                || !typed
                    .label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b' ')
            {
                return None;
            }
            let [ox, oy] = coords.translation(owner.attribute("transform")?)?;
            let mut parts = owner.children().filter(Node::is_element);
            let shell = parts.next()?;
            let circle = shell.has_tag_name("circle");
            let (hw, hh) = if circle {
                let r = shell.attribute("r")?.parse::<f64>().ok()?;
                if shell.attributes().len() != 4
                    || shell.attribute("cx") != Some("0")
                    || shell.attribute("cy") != Some("0")
                    || shell.first_element_child().is_some()
                {
                    return None;
                }
                (r, r)
            } else {
                let line = parts.next()?;
                let v = |name| line.attribute(name)?.parse::<f64>().ok();
                let hw = v("x2")?;
                let hh = v("y1")?;
                if !line.has_tag_name("line")
                    || line.attributes().len() != 5
                    || line.attribute("class") != Some("node-line-")
                    || line.first_element_child().is_some()
                    || v("x1")? != -hw
                    || v("y2")? != hh
                    || !merman_render::svg::matches_classic_mindmap_background(
                        shell.attribute("d")?,
                        2. * hw,
                        2. * hh,
                    )
                {
                    return None;
                }
                (hw, hh)
            };
            if hw <= 0. || hh <= 0. || !coords.contains(hw, hh) {
                return None;
            }
            let label = parts.next()?;
            if parts.next().is_some()
                || !label.has_tag_name("g")
                || label.attributes().len() != 2
                || label.attribute("class") != Some("label")
            {
                return None;
            }
            let [lx, ly] = coords.translation(label.attribute("transform")?)?;
            let instance = super::projected_label_instance(only_child(label)?)?;
            let owner_id = format!("mindmap-foreignobject-label-{i}");
            if instance.attribute("href")?.strip_prefix('#')? != owner_id {
                return None;
            }
            let glyphs = *defs.get(owner_id.as_str())?;
            // The scene has no attributes. Owner and label allow translations only. The fallback
            // and use are exact identity instances; projected_label_layer verifies the referenced
            // identity viewport/definition and bounds, and validate_paint_occurrences authenticated
            // every positioned path against its captured receipt before this traversal.
            let frame = CapturedFrame {
                group_offset: glyphs.range().start,
                occurrence_offset: instance.range().start,
                matrix: [1., 0., 0., 1., ox + lx, oy + ly],
            };
            let binding = *occurrences.get(&frame.group_offset)?;
            let receipt = receipts.get(binding)?;
            if !used.insert(binding) || receipt.paint.logical_text != typed.label {
                return None;
            }
            if glyphs.first_element_child().is_none()
                || glyphs
                    .children()
                    .filter(Node::is_element)
                    .any(|p| p.attribute("fill") != Some(color))
            {
                return None;
            }
            let layer = super::projected_label_layer(
                instance,
                &frame,
                receipt,
                glyphs,
                view,
                coords,
                super::ProjectedLabel::Node,
            )?;
            frames.push(frame);
            let clip = layer.bounds?;
            let (_, ink) = layer.row?;
            let own = if circle {
                let dx = (ink[0] - ox).abs().max((ink[2] - ox).abs());
                let dy = (ink[1] - oy).abs().max((ink[3] - oy).abs());
                hw - 2. - dx.hypot(dy)
            } else {
                // Central flat-sided slab, 5-unit corners, cumulative three-decimal rounding reserve,
                // and 1.5 units for the classic 3-unit underline at the lower edge.
                interior(
                    [
                        ox - hw + 5.01,
                        oy - hh + 0.01,
                        ox + hw - 5.01,
                        oy + hh - 1.51,
                    ],
                    ink,
                )
            };
            solid = solid.min(own).min(interior([x, y, x + w, y + h], ink));
            clipped = clipped.min(interior(clip, ink));
            let bounds = norm(ink);
            let hit_clip = norm(clip);
            if !hit_clip.into_iter().all(|v| (0. ..=1.).contains(&v)) {
                return None;
            }
            checks.push(super::kanban_selection::KanbanClipCheck {
                owner: owner_id,
                origin: [hit_clip[0], hit_clip[1]],
                bounds,
            });
            rows.push((typed.label.clone(), hit_clip));
            painted.push((
                [ox - hw - 2., oy - hh - 2., ox + hw + 2., oy + hh + 2.],
                clip,
                ink,
            ));
            Some(())
        })();
        if result.is_none() {
            return Ok(None);
        }
    }
    for (i, (_, hit_viewport, ink)) in painted.iter().enumerate() {
        checkpoint(control)?;
        for (shell, clip, _) in &painted[i + 1..] {
            // Intersected hit rectangles lie inside these viewports. Overlapping owners
            // could give the same touched pixel two source positions.
            let Some(hit_gap) = super::class_vector_gap(*hit_viewport, *clip) else {
                return Ok(None);
            };
            solid = solid.min(hit_gap);
            for later in [shell, clip] {
                let Some(gap) = super::class_vector_gap(*ink, *later) else {
                    return Ok(None);
                };
                solid = solid.min(gap);
            }
        }
    }
    let reserve = w.max(h) / 16384.;
    let direct = solid.min(clipped) - reserve;
    solid -= reserve;
    if !direct.is_finite() || direct <= 0. || !solid.is_finite() {
        return Ok(None);
    }
    Ok(Some((
        super::MindmapProof {
            configured: attested.is_some(),
            rows,
            viewport: super::KanbanLabelInventory {
                order: (0..n).collect(),
                min_vector_gap: direct,
                paint_gap: solid,
                clips: checks,
            },
        },
        frames,
    )))
}
