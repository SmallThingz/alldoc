//! The ordinary ER renderer paints relationship captions first and then entity boxes.
//! Its selected viewport can certify each later rectangle's actual shadow once.
use super::{
    CapturedFrame, CapturedPaintReceipt, Document, ErCompleteLabelInventory, ErViewportLabelSelection,
    Failure, HashMap, HashSet,
    LabelPaintLayer, MAX_CLASS_SELECTION_ROWS, Node, OperationControl, ProjectedCoordinates,
    ProjectedFrameIndex, ProjectedLabel, checkpoint, label_viewport_proof,
    projected_label_instance, projected_label_layer, projected_label_nodes,
};
use merman::model::families::er::{ErDiagramModel, ErEntity, ErRelationship};

#[derive(Clone, Copy, Eq, Hash, PartialEq)]
enum ErLabel<'a> {
    Entity(&'a str),
    Relationship(usize),
}

pub(super) fn retain_er_occurrences<'doc, 'xml>(
    doc: &'doc Document<'xml>,
    model: &ErDiagramModel,
    receipts: &[CapturedPaintReceipt],
    frames: &mut Vec<CapturedFrame>,
    occurrences: &HashMap<usize, usize>,
    view_box: [f64; 4],
    offer_viewport: bool,
    control: &OperationControl,
) -> Result<Option<(ErViewportLabelSelection, Vec<CapturedFrame>)>, Failure> {
    let input = std::mem::take(frames);
    let Some(coordinates) = ProjectedCoordinates::new(view_box) else {
        return Ok(None);
    };
    let css = [
        0xae, 0xd0, 0xa2, 0x29, 0x94, 0xcc, 0xf5, 0x78, 0x38, 0x95, 0x59, 0x07, 0xa5, 0x7a, 0xef,
        0x65, 0x43, 0xc1, 0x86, 0x7a, 0x50, 0x61, 0x9b, 0xc8, 0xe8, 0x10, 0xb0, 0x0c, 0xbc, 0x1e,
        0x7d, 0xba,
    ];
    if input.is_empty()
        || input.len() > MAX_CLASS_SELECTION_ROWS
        || model.entities.len() > MAX_CLASS_SELECTION_ROWS
    {
        return Ok(None);
    }
    let Some(nodes) = projected_label_nodes(doc, "erDiagram", 2876, css) else {
        return Ok(None);
    };
    let Some(index) = ProjectedFrameIndex::new(doc, &input, control)? else {
        return Ok(None);
    };
    let entities: HashMap<_, _> = model
        .entities
        .values()
        .map(|entity| (entity.id.as_str(), entity))
        .collect();
    if entities.len() != model.entities.len() {
        return Ok(None);
    }
    let project = |label: Node<'doc, 'xml>, kind, expected: &str| {
        let mut children = label.children().filter(Node::is_element);
        let instance = projected_label_instance(children.next()?)?;
        if children.next().is_some() || expected.is_empty() {
            return None;
        }
        let frame = *index.by_offset.get(&instance.range().start)?;
        let receipt = receipts.get(*occurrences.get(&frame.group_offset)?)?;
        if receipt.paint.logical_text != expected {
            return None;
        }
        let painted = *index.defs.get(&frame.group_offset)?;
        let layer = projected_label_layer(
            instance,
            frame,
            receipt,
            painted,
            view_box,
            coordinates,
            kind,
        )?;
        layer.row?;
        Some((layer, *frame, painted))
    };
    let entity = |owner: Node<'doc, 'xml>| er_entity(owner, &entities, coordinates);
    // The terminal simple entity is independent of later shadow evidence.
    if let Some(last) = nodes.children().filter(Node::is_element).last()
        && let Some((semantic, _, label)) = entity(last)
        && let Some((_, frame, _)) = project(
            label,
            ProjectedLabel::Node,
            semantic.label_source_for_render(),
        )
    {
        frames.push(frame);
    }
    if frames.is_empty()
        || !offer_viewport
        || input.len() != occurrences.len()
        || input.len() != receipts.len()
        || !model.subgraphs.is_empty()
        || model.relationships.len().checked_add(model.entities.len()) != Some(input.len())
    {
        return Ok(None);
    }
    let semantic_order = er_chain(model, &entities);
    let Some(semantic_order) = semantic_order else {
        return Ok(None);
    };
    let Some(root) = nodes.parent_element() else {
        return Ok(None);
    };
    let early: Vec<_> = root.children().filter(Node::is_element).take(5).collect();
    let [clusters, edges, labels, end] = early.as_slice() else {
        return Ok(None);
    };
    if [
        (*clusters, "clusters"),
        (*edges, "edges edgePaths"),
        (*labels, "edgeLabels"),
    ]
    .iter()
    .any(|(n, class)| {
        !n.has_tag_name("g") || n.attributes().len() != 1 || n.attribute("class") != Some(*class)
    }) || *end != nodes
        || clusters.children().any(|n| n.is_element())
    {
        return Ok(None);
    }
    let relationships: HashMap<_, _> = model
        .relationships
        .iter()
        .enumerate()
        .map(|(i, r)| (format!("id_{}_{}_{i}", r.entity_a, r.entity_b), (i, r)))
        .collect();
    let mut completeness = ErCompleteness::scene(
        doc, nodes, *edges, &relationships, input.len(), view_box, coordinates, control,
    );
    checkpoint(control)?;
    let mut layers = Vec::with_capacity(input.len() + entities.len());
    let mut owners = HashMap::new();
    for caption in labels.children().filter(Node::is_element) {
        checkpoint(control)?;
        if owners.len() == input.len()
            || !caption.has_tag_name("g")
            || caption.attribute("class") != Some("edgeLabel")
            || caption.attributes().len() != 2
            || caption
                .attribute("transform")
                .and_then(|v| coordinates.translation(v))
                .is_none()
        {
            return Ok(None);
        }
        let mut children = caption.children().filter(Node::is_element);
        let Some(label) = children.next() else {
            return Ok(None);
        };
        if children.next().is_some()
            || !label.has_tag_name("g")
            || label.attribute("class") != Some("label")
            || label.attributes().len() != 3
            || label
                .attribute("transform")
                .and_then(|v| coordinates.translation(v))
                .is_none()
        {
            return Ok(None);
        }
        let Some((relation, model_relation)) = label
            .attribute("data-id")
            .and_then(|id| relationships.get(id))
        else {
            return Ok(None);
        };
        let Some((layer, frame, painted)) = project(
            label,
            ProjectedLabel::ErRelationship,
            &model_relation.role_a,
        ) else {
            return Ok(None);
        };
        if owners
            .insert(
                ErLabel::Relationship(*relation),
                (frame.occurrence_offset, layer.row.unwrap().1),
            )
            .is_some()
        {
            return Ok(None);
        }
        if completeness.as_mut().is_some_and(|scene| scene.label(&layer, painted, None).is_none()) {
            completeness = None;
        }
        layers.push(layer);
    }
    for owner in nodes.children().filter(Node::is_element) {
        checkpoint(control)?;
        if owners.len() == input.len() {
            return Ok(None);
        }
        let Some((semantic, shell, label)) = entity(owner) else {
            return Ok(None);
        };
        let Some((layer, frame, painted)) = project(
            label,
            ProjectedLabel::Node,
            semantic.label_source_for_render(),
        ) else {
            return Ok(None);
        };
        if owners
            .insert(
                ErLabel::Entity(semantic.id.as_str()),
                (frame.occurrence_offset, layer.row.unwrap().1),
            )
            .is_some()
        {
            return Ok(None);
        }
        if completeness.as_mut().is_some_and(|scene| scene.label(&layer, painted, shell.bounds).is_none()) {
            completeness = None;
        }
        layers.extend([shell, layer]);
    }
    if owners.len() != input.len() || semantic_order.len() != input.len() {
        return Ok(None);
    }
    // Require the actual label traversal offered to the hit map to be exactly the SVG paint order.
    if !layers
        .iter()
        .filter_map(|layer| layer.row.map(|(offset, _)| offset))
        .eq(input.iter().map(|frame| frame.occurrence_offset))
    {
        return Ok(None);
    }
    let mut reading_order = Vec::with_capacity(input.len());
    let mut complete_text = String::new();
    let mut bottom = f64::NEG_INFINITY;
    for owner in semantic_order {
        checkpoint(control)?;
        let Some(&(offset, rect)) = owners.get(&owner) else {
            return Ok(None);
        };
        if rect[1] <= bottom + view_box[3] / 16_384. {
            return Ok(None);
        }
        bottom = rect[3];
        let Ok(index) = input.binary_search_by_key(&offset, |frame| frame.occurrence_offset) else {
            return Ok(None);
        };
        reading_order.push(index);
        if completeness.is_some() {
            let label = match owner {
                ErLabel::Entity(id) => entities[id].label_source_for_render(),
                ErLabel::Relationship(index) => model.relationships[index].role_a.as_str(),
            };
            if label.contains(['\n', '\r']) {
                completeness = None;
            } else {
                if !complete_text.is_empty() { complete_text.push('\n'); }
                complete_text.push_str(label);
            }
        }
    }
    let proof = label_viewport_proof(&layers, input.len(), view_box, control)?;
    Ok(proof.map(|proof| {
        let n = entities.len();
        let complete = completeness.filter(|scene| scene.definitions.is_empty()
            && proof.checks.len() == 3 * n * n.saturating_sub(1) / 2)
            .map(|scene| ErCompleteLabelInventory { text: complete_text, min_vector_gap: scene.gap });
        (ErViewportLabelSelection { proof, reading_order, complete }, input)
    }))
}

// The stock Neo writer emits these eight cardinality definitions before the
// paint spine (`svg/parity/er/render.rs`), followed by the two root filter
// definitions and lowered label definitions. Pin the renderer's exact
// reference-free profiles rather than implementing a second marker parser.
const MARKERS: [u8; 32] = [
    0x8e, 0x03, 0xfa, 0x7f, 0x00, 0x20, 0xe4, 0xdc, 0x0a, 0xdb, 0xf9, 0x3d, 0xf7, 0xce, 0x02, 0x30,
    0xf7, 0x44, 0x16, 0x92, 0xac, 0xb3, 0x66, 0xc1, 0xf6, 0xdf, 0x13, 0xab, 0x5c, 0xab, 0x5a, 0x10,
];
const FILTERS: [u8; 32] = [
    0x23, 0x51, 0xaa, 0x18, 0x01, 0x4f, 0xb1, 0x9c, 0x05, 0x89, 0x93, 0x29, 0x2b, 0xf7, 0x1d, 0x82,
    0x86, 0xb0, 0xbc, 0xf3, 0x18, 0x2b, 0xdb, 0xc9, 0x9f, 0x9b, 0xe0, 0x4a, 0xcc, 0xa3, 0x27, 0xda,
];
const SVG: &str = "http://www.w3.org/2000/svg";
const HIDDEN_BACKING: &str = "fill:none;stroke:none;opacity:0;display:inline;transform:none";
const CAPTION_BACKING: &str = "fill:rgba(232,232,232, 0.8);fill-opacity:1;stroke:none;opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none";

struct ErCompleteness {
    definitions: HashSet<usize>,
    root_clip: [f64; 4],
    reserve: [f64; 2],
    gap: f64,
}

impl ErCompleteness {
    fn scene(
        doc: &Document<'_>, nodes: Node<'_, '_>, edges: Node<'_, '_>,
        relationships: &HashMap<String, (usize, &ErRelationship)>, label_count: usize,
        [x,y,w,h]: [f64; 4], coordinates: ProjectedCoordinates, control: &OperationControl,
    ) -> Option<Self> {
        let root = doc.root_element();
        let spine = nodes.parent_element()?;
        let container = spine.parent_element()?;
        let children: Vec<_> = root.children().filter(Node::is_element).take(label_count+5).collect();
        let [style, paint, filter_a, filter_b, labels @ ..] = children.as_slice() else { return None };
        if !style.has_tag_name("style") || *paint != container || labels.len() != label_count
            || !exact_definitions(*filter_a, *filter_b, 346, FILTERS) {
            return None;
        }
        let content: Vec<_> = container.children().filter(Node::is_element).take(10).collect();
        if content.len() != 9 || content[8] != spine
            || !exact_definitions(content[0], content[7], 2170, MARKERS) {
            return None;
        }
        // Root, spine and active descendants belong to the same SVG namespace.
        // Otherwise a local tag name is insufficient evidence of Android paint.
        for node in doc.descendants().filter(Node::is_element) {
            control.checkpoint().ok()?;
            if node.tag_name().namespace() != Some(SVG) { return None; }
        }
        let mut definitions = HashSet::new();
        for &defs in labels {
            let label = defs.first_element_child()?;
            if !defs.has_tag_name("defs") || defs.attributes().len() != 0 || !label.has_tag_name("g")
                || label.next_sibling_element().is_some() || label.attributes().len() != 1
                || !label.attribute("id")?.starts_with("merman-foreignobject-label-") {
                return None;
            }
            definitions.insert(label.range().start);
        }
        let mut seen = HashSet::new();
        for path in edges.children().filter(Node::is_element) {
            control.checkpoint().ok()?;
            let id = path.attribute("data-id")?;
            let (_, relation) = relationships.get(id)?;
            if !seen.insert(id) || !complete_edge(path, id, relation, coordinates) { return None; }
        }
        (seen.len()==relationships.len()).then_some(Self {
            definitions, root_clip: [x,y,x+w,y+h], reserve: [w/16_384.,h/16_384.], gap: f64::INFINITY,
        })
    }

    fn label(&mut self, layer: &LabelPaintLayer<'_>, painted: Node<'_, '_>, shell: Option<[f64; 4]>) -> Option<()> {
        let viewport = painted.parent_element()?;
        let def = viewport.parent_element()?;
        if !self.definitions.remove(&def.range().start) || !painted.children().filter(Node::is_element)
            .all(|path| path.has_tag_name("path") && path.attribute("fill")==Some("#333")) {
            return None;
        }
        // The shared projection has already checked the active use, equal-size
        // nested viewBox, neutral cascade, and finite identity-scale placement.
        let hidden = viewport.first_element_child()?;
        if !backing(hidden, viewport, "none", HIDDEN_BACKING) { return None; }
        let clip = layer.bounds?;
        let ink = layer.row?.1;
        let backdrop = if let Some([l,t,r,b]) = shell {
            if hidden.next_sibling_element() != Some(painted) { return None; }
            // er_entity expanded the stock rectangle by 2. Exclude its 1-unit
            // outline, with another half unit for the interior corner margin.
            [l+3.,t+3.,r-3.,b-3.]
        } else {
            let active = hidden.next_sibling_element()?;
            if !backing(active, viewport, "rgba(232,232,232, 0.8)", CAPTION_BACKING)
                || active.next_sibling_element()!=Some(painted) {
                return None;
            }
            // This full-size overlay is before the actual opaque #333 glyphs.
            // Even over a black path/marker it composites to at least RGB 185.
            clip
        };
        for region in [self.root_clip, clip, backdrop] {
            self.gap = self.gap.min(complete_inset(region,ink,self.reserve)?);
        }
        Some(())
    }
}

fn exact_definitions(first: Node<'_, '_>, last: Node<'_, '_>, len: usize, digest: [u8;32]) -> bool {
    use sha2::{Digest, Sha256};
    first.document().input_text().get(first.range().start..last.range().end)
        .is_some_and(|bytes| bytes.len()==len && <[u8;32]>::from(Sha256::digest(bytes.as_bytes()))==digest)
}

fn backing(rect: Node<'_, '_>, viewport: Node<'_, '_>, fill: &str, style: &str) -> bool {
    rect.has_tag_name("rect") && rect.first_element_child().is_none() && rect.attributes().len()==6
        && rect.attribute("fill")==Some(fill) && rect.attribute("style")==Some(style)
        && ["x","y","width","height"].into_iter().all(|key| rect.attribute(key).is_some()
            && rect.attribute(key)==viewport.attribute(key))
}

pub(super) fn complete_inset([l,t,r,b]: [f64;4], [x,y,u,v]: [f64;4], [sx,sy]: [f64;2]) -> Option<f64> {
    let gap = (x-l-sx).min(y-t-sy).min(r-u-sx).min(b-v-sy);
    (gap.is_finite() && gap>0.).then_some(gap)
}

fn complete_edge(path: Node<'_, '_>, id: &str, relation: &ErRelationship, coords: ProjectedCoordinates) -> bool {
    let marker = |field: &str, card: &str, end: &str| {
        let kind = match card {
            "ONLY_ONE" => "onlyOne", "ZERO_OR_ONE" => "zeroOrOne", "ONE_OR_MORE" => "oneOrMore",
            "ZERO_OR_MORE" => "zeroOrMore", _ => return false,
        };
        path.attribute(field).and_then(|value| value.strip_prefix("url(#merman_er-"))
            .and_then(|value| value.strip_suffix(')')).and_then(|value| value.strip_prefix(kind))==Some(end)
    };
    if !path.has_tag_name("path") || path.first_element_child().is_some() || path.attributes().len()!=11
        || path.attribute("id").and_then(|value| value.strip_prefix("merman-"))!=Some(id)
        || path.attribute("data-edge")!=Some("true") || path.attribute("data-et")!=Some("edge")
        || path.attribute("data-look")!=Some("neo")
        || !path.attribute("data-points").is_some_and(|v| v.len()<=4096 && !v.is_empty()
            && v.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b,b'+'|b'/'|b'=')))
        || !marker("marker-start",&relation.rel_spec.card_b,"Start")
        || !marker("marker-end",&relation.rel_spec.card_a,"End") {
        return false;
    }
    let class = path.attribute("class").and_then(|v| v.strip_prefix("edge-thickness-normal edge-pattern-"))
        .and_then(|v| v.strip_suffix(" relationshipLine"));
    let dashes = path.attribute("style").filter(|v| v.len()<=4096)
        .and_then(|v| v.strip_prefix("stroke-dasharray:0 0 "))
        .and_then(|v| v.strip_suffix(" 0;stroke-dashoffset:0;fill:none;fill:none"));
    let style_matches = match (relation.rel_spec.rel_type.as_str(), class, dashes) {
        ("IDENTIFYING",Some("solid"),Some(length)) => length.parse::<f64>().is_ok_and(|n| n.is_finite() && n>0.),
        ("NON_IDENTIFYING",Some("dashed"),Some(pairs)) => !pairs.is_empty()
            && pairs.split(' ').all(|value| value=="2") && pairs.split(' ').count()%2==0,
        _ => false,
    };
    style_matches && path.attribute("d").filter(|d| d.len()<=2048 && d.starts_with('M'))
        .and_then(merman_render::svg::emitted_class_path_control_bounds)
        .is_some_and(|[x,y,r,b]| (r>x || b>y) && coords.contains(x,y) && coords.contains(r,b))
}

fn er_entity<'a, 'doc, 'xml>(
    owner: Node<'doc, 'xml>,
    entities: &HashMap<&'a str, &'a ErEntity>,
    coordinates: ProjectedCoordinates,
) -> Option<(&'a ErEntity, LabelPaintLayer<'doc>, Node<'doc, 'xml>)> {
    let id = owner.attribute("id")?;
    let semantic = *entities.get(id.strip_prefix("merman-")?)?;
    if !owner.has_tag_name("g")
        || owner.attribute("class") != Some("node default")
        || owner.attribute("data-look") != Some("neo")
        || owner.attributes().len() != 4
        || !id.starts_with("merman-entity-")
        || id.len() > 200
        || !id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
        || !semantic.attributes.is_empty()
        || !semantic.css_styles.is_empty()
        || semantic.css_classes != "default"
    {
        return None;
    }
    let [dx, dy] = coordinates.translation(owner.attribute("transform")?)?;
    let mut children = owner.children().filter(Node::is_element);
    let rect = children.next()?;
    let label = children.next()?;
    if children.next().is_some()
        || !label.has_tag_name("g")
        || label.attribute("class") != Some("label")
        || label.attributes().len() != 2
        || coordinates
            .translation(label.attribute("transform")?)
            .is_none()
        || !rect.has_tag_name("rect")
        || rect.attribute("class") != Some("basic label-container")
        || rect.attributes().len() != 5
        || rect.children().any(|n| n.is_element())
    {
        return None;
    }
    let parse = |field| rect.attribute(field)?.parse::<f64>().ok();
    let (x, y, w, h) = (parse("x")?, parse("y")?, parse("width")?, parse("height")?);
    if !coordinates.contains(x, y) || !coordinates.contains(w, h) || w <= 0. || h <= 0. {
        return None;
    }
    // The pinned cascade has a 1px rectangle outline. Two units safely enclose its corners.
    // Blur from the actual rectangle is checked separately at the destination raster scale.
    let bounds = [dx + x - 2., dy + y - 2., dx + x + w + 2., dy + y + h + 2.];
    Some((
        semantic,
        LabelPaintLayer {
            bounds: Some(bounds),
            shadow_owner: Some(id),
            row: None,
        },
        label,
    ))
}

fn er_chain<'a>(
    model: &'a ErDiagramModel,
    entities: &HashMap<&'a str, &'a ErEntity>,
) -> Option<Vec<ErLabel<'a>>> {
    if model.direction != "TB" || model.relationships.len() + 1 != entities.len() {
        return None;
    }
    let mut next = HashMap::new();
    let mut incoming = HashSet::new();
    for (i, edge) in model.relationships.iter().enumerate() {
        let (a, b) = (edge.entity_a.as_str(), edge.entity_b.as_str());
        if a == b
            || !entities.contains_key(a)
            || !entities.contains_key(b)
            || next.insert(a, (i, b)).is_some()
            || !incoming.insert(b)
        {
            return None;
        }
    }
    let mut roots = entities.keys().copied().filter(|id| !incoming.contains(id));
    let mut current = roots.next()?;
    if roots.next().is_some() {
        return None;
    }
    let mut order = vec![ErLabel::Entity(current)];
    while let Some((relationship, to)) = next.remove(current) {
        order.extend([ErLabel::Relationship(relationship), ErLabel::Entity(to)]);
        current = to;
    }
    next.is_empty().then_some(order)
}

#[cfg(test)]
mod tests {
    use super::*;

    const STOCK_MARKER_BLOCK: &str = r###"<defs><marker id="merman_er-onlyOneStart" class="marker onlyOne er" refX="0" refY="9" markerWidth="18" markerHeight="18" orient="auto" markerUnits="userSpaceOnUse"><path d="M9,0 L9,18 M15,0 L15,18" stroke-width="1"/></marker></defs>
<defs><marker id="merman_er-onlyOneEnd" class="marker onlyOne er" refX="18" refY="9" markerWidth="18" markerHeight="18" orient="auto" markerUnits="userSpaceOnUse"><path d="M3,0 L3,18 M9,0 L9,18" stroke-width="1"/></marker></defs>
<defs><marker id="merman_er-zeroOrOneStart" class="marker zeroOrOne er" refX="0" refY="9" markerWidth="30" markerHeight="18" orient="auto" markerUnits="userSpaceOnUse"><circle fill="#ECECFF" cx="21" cy="9" stroke-width="1" r="6"/><path d="M9,0 L9,18" stroke-width="1"/></marker></defs>
<defs><marker id="merman_er-zeroOrOneEnd" class="marker zeroOrOne er" refX="30" refY="9" markerWidth="30" markerHeight="18" orient="auto" markerUnits="userSpaceOnUse"><circle fill="#ECECFF" cx="9" cy="9" stroke-width="1" r="6"/><path d="M21,0 L21,18" stroke-width="1"/></marker></defs>
<defs><marker id="merman_er-oneOrMoreStart" class="marker oneOrMore er" refX="18" refY="18" markerWidth="45" markerHeight="36" orient="auto" markerUnits="userSpaceOnUse"><path d="M0,18 Q 18,0 36,18 Q 18,36 0,18 M42,9 L42,27" stroke-width="1"/></marker></defs>
<defs><marker id="merman_er-oneOrMoreEnd" class="marker oneOrMore er" refX="27" refY="18" markerWidth="45" markerHeight="36" orient="auto" markerUnits="userSpaceOnUse"><path d="M3,9 L3,27 M9,18 Q27,0 45,18 Q27,36 9,18" stroke-width="1"/></marker></defs>
<defs><marker id="merman_er-zeroOrMoreStart" class="marker zeroOrMore er" refX="18" refY="18" markerWidth="57" markerHeight="36" orient="auto" markerUnits="userSpaceOnUse"><circle fill="#ECECFF" cx="45.5" cy="18" stroke-width="1" r="6"/><path d="M0,18 Q18,0 36,18 Q18,36 0,18" stroke-width="1"/></marker></defs>
<defs><marker id="merman_er-zeroOrMoreEnd" class="marker zeroOrMore er" refX="39" refY="18" markerWidth="57" markerHeight="36" orient="auto" markerUnits="userSpaceOnUse"><circle fill="#ECECFF" cx="11" cy="18" stroke-width="1" r="6"/><path d="M21,18 Q39,0 57,18 Q39,36 21,18" stroke-width="1"/></marker></defs>"###;
    const STOCK_FILTER_BLOCK: &str = r###"<defs><filter id="merman-drop-shadow" height="130%" width="130%"><feDropShadow dx="4" dy="4" stdDeviation="0" flood-opacity="0.06" flood-color="#000000"/></filter></defs><defs><filter id="merman-drop-shadow-small" height="150%" width="150%"><feDropShadow dx="2" dy="2" stdDeviation="0" flood-opacity="0.06" flood-color="#000000"/></filter></defs>"###;
    const STOCK_EDGE_A: &str = r###"<path d="M75.2,96L75.2,197" id="merman-id_entity-CUSTOMER-0_entity-ORDER-1_0" class="edge-thickness-normal edge-pattern-solid relationshipLine" style="stroke-dasharray:0 0 101 0;stroke-dashoffset:0;fill:none;fill:none" data-edge="true" data-et="edge" data-id="id_entity-CUSTOMER-0_entity-ORDER-1_0" data-points="W3sieCI6NzUuMTk5OTk5OTk5OTk5OTksInkiOjk2LjB9LHsieCI6NzUuMTk5OTk5OTk5OTk5OTksInkiOjE5Ny4wfV0=" data-look="neo" marker-start="url(#merman_er-onlyOneStart)" marker-end="url(#merman_er-zeroOrMoreEnd)" />"###;
    const STOCK_EDGE_B: &str = r###"<path d="M75.2,281L75.2,382" id="merman-id_entity-ORDER-1_entity-LINE_ITEM-2_1" class="edge-thickness-normal edge-pattern-solid relationshipLine" style="stroke-dasharray:0 0 101 0;stroke-dashoffset:0;fill:none;fill:none" data-edge="true" data-et="edge" data-id="id_entity-ORDER-1_entity-LINE_ITEM-2_1" data-points="W3sieCI6NzUuMTk5OTk5OTk5OTk5OTksInkiOjI4MS4wfSx7IngiOjc1LjE5OTk5OTk5OTk5OTk5LCJ5IjozODIuMH1d" data-look="neo" marker-start="url(#merman_er-onlyOneStart)" marker-end="url(#merman_er-oneOrMoreEnd)" />"###;

    #[test]
    fn complete_er_requires_the_retained_edge_and_definition_inventory() {
        use merman::model::families::er::ErRelSpec;
        let svg = format!(r#"<svg xmlns="{SVG}"><style/><g>{STOCK_MARKER_BLOCK}<g class="root">
            <g class="clusters"/><g class="edges edgePaths">{STOCK_EDGE_A}{STOCK_EDGE_B}</g>
            <g class="edgeLabels"/><g class="nodes"/></g></g>{STOCK_FILTER_BLOCK}</svg>"#);
        let a = ErRelationship { rel_spec: ErRelSpec { card_a: "ZERO_OR_MORE".into(), card_b: "ONLY_ONE".into(),
            rel_type: "IDENTIFYING".into() }, ..Default::default() };
        let b = ErRelationship { rel_spec: ErRelSpec { card_a: "ONE_OR_MORE".into(), ..a.rel_spec.clone() }, ..Default::default() };
        let relationships = HashMap::from([
            ("id_entity-CUSTOMER-0_entity-ORDER-1_0".into(), (0,&a)),
            ("id_entity-ORDER-1_entity-LINE_ITEM-2_1".into(), (1,&b)),
        ]);
        let admit = |svg: &str| {
            let doc = Document::parse(svg).unwrap();
            let find = |class| doc.descendants().find(|n| n.attribute("class")==Some(class)).unwrap();
            let view = [4.,4.,142.4,470.];
            ErCompleteness::scene(&doc,find("nodes"),find("edges edgePaths"),&relationships,0,view,
                ProjectedCoordinates::new(view).unwrap(),&OperationControl::new()).is_some()
        };
        assert!(admit(&svg));
        assert!(!admit(&svg.replacen("<style/>","<style/><path d='M0,0L10,20'/>",1)));
        assert!(!admit(&svg.replacen("<g class=\"root\">","<rect width='5' height='9'/><g class=\"root\">",1)));
        assert!(!admit(&svg.replace(STOCK_EDGE_A,"")));
        assert!(!admit(&svg.replace(STOCK_EDGE_B,STOCK_EDGE_A)));
        assert!(!admit(&svg.replacen("url(#merman_er-onlyOneStart)","url(#merman_er-zeroOrOneStart)",1)));
        assert!(!admit(&svg.replacen("M9,0 L9,18 M15,0 L15,18","M9,0 L9,18",1)));
        let edge_with_text = STOCK_EDGE_A.trim_end_matches("/>").to_owned()+"><text>extra</text></path>";
        assert!(!admit(&svg.replace(STOCK_EDGE_A,&edge_with_text)));
        let edge_with_filter = STOCK_EDGE_A.replacen("data-edge=","filter='url(#merman-drop-shadow)' data-edge=",1);
        assert!(!admit(&svg.replace(STOCK_EDGE_A,&edge_with_filter)));
    }

    #[test]
    fn complete_er_checks_own_backing_and_nested_clip_independently() {
        let hidden = format!(r#"<rect x="0" y="0" width="50" height="24" fill="none" style="{HIDDEN_BACKING}"/>"#);
        let active = format!(r#"<rect x="0" y="0" width="50" height="24" fill="rgba(232,232,232, 0.8)" style="{CAPTION_BACKING}"/>"#);
        let prove = |background: &str, fill: &str, ink: [f64;4], shell| {
            let xml = format!(r#"<g><svg x="0" y="0" width="50" height="24">{hidden}{background}
                <g data-merman-prepared-paint="x"><path fill="{fill}"/></g></svg></g>"#);
            let doc = Document::parse(&xml).unwrap();
            let def = doc.root_element();
            let glyphs = def.descendants().find(|node| node.has_attribute("data-merman-prepared-paint")).unwrap();
            let mut scene = ErCompleteness { definitions: HashSet::from([def.range().start]),
                root_clip: [0.,0.,100.,100.], reserve: [0.01,0.02], gap: f64::INFINITY };
            let layer = LabelPaintLayer { bounds: Some([10.,20.,60.,44.]), shadow_owner: None, row: Some((0,ink)) };
            scene.label(&layer,glyphs,shell).map(|_|scene.gap)
        };
        let ink = [11.19,24.,50.,36.];
        assert!((prove(&active,"#333",ink,None).unwrap()-1.18).abs()<1e-10);
        assert_eq!(prove("","#333",ink,None),None);
        assert_eq!(prove(&active.replace("width=\"50\"","width=\"49\""),"#333",ink,None),None);
        assert_eq!(prove(&active,"#fff",ink,None),None);
        assert_eq!(prove(&active,"#333",[10.001,24.,50.,36.],None),None);
        assert!(prove("","#333",ink,Some([4.,16.,64.,50.])).is_some());
        assert_eq!(prove("","#333",ink,Some([9.,16.,64.,50.])),None);
    }
    #[test]
    fn typed_er_chain_orders_relations_without_using_repeatable_label_strings() {
        use merman::model::families::er::ErRelationship;
        let mut model = ErDiagramModel {
            direction: "TB".into(),
            ..Default::default()
        };
        for id in ["a", "b", "c"] {
            model.entities.insert(
                id.into(),
                ErEntity {
                    id: id.into(),
                    label: "Same".into(),
                    ..Default::default()
                },
            );
        }
        for (a, b) in [("b", "c"), ("a", "b")] {
            model.relationships.push(ErRelationship {
                entity_a: a.into(),
                entity_b: b.into(),
                role_a: "owns".into(),
                ..Default::default()
            });
        }
        let check = |m: &ErDiagramModel| {
            let entities = m
                .entities
                .values()
                .map(|entity| (entity.id.as_str(), entity))
                .collect();
            er_chain(m, &entities).map(|order| {
                order
                    == [
                        ErLabel::Entity("a"),
                        ErLabel::Relationship(1),
                        ErLabel::Entity("b"),
                        ErLabel::Relationship(0),
                        ErLabel::Entity("c"),
                    ]
            })
        };
        assert_eq!(check(&model), Some(true));
        model.relationships[0].entity_a = "a".into();
        assert_eq!(check(&model), None);
    }
}
