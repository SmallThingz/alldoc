//! Inventory for ordinary directed chains whose labels are already in paint order.
use super::{
    CapturedFrame, CapturedPaintReceipt, Document, Failure, HashMap, HashSet, LabelPaintLayer,
    Node, OperationControl, ProjectedCoordinates, ProjectedFrameIndex, ProjectedLabel,
    ViewportLabelSelection, checkpoint, label_viewport_proof, projected_label_instance,
    projected_label_layer, projected_label_nodes,
};
use merman::model::families::flowchart::{
    FlowEdgeMarker, FlowEdgeStroke, FlowEdgeVisibility, FlowchartModel,
};

const NODE_PREFIX: &str = "merman-merman-flowchart-document-node-";
const END_MARKER_ID: &str = "merman-merman-flowchart-document_flowchart-v2-pointEnd-margin";
pub(super) const STYLESHEET: [u8; 32] = [
    0x8c, 0x7f, 0xd0, 0x80, 0xc8, 0x01, 0x06, 0x86, 0x12, 0x03, 0x53, 0xe0, 0x6a, 0x59, 0xaf, 0xc6,
    0x01, 0xfa, 0x3c, 0xed, 0x01, 0x97, 0xcc, 0xdc, 0xbf, 0xa2, 0x90, 0x3f, 0xff, 0xb5, 0xaf, 0x2b,
];

pub(super) fn complete_flow_inventory<'doc, 'xml>(
    doc: &'doc Document<'xml>,
    model: &FlowchartModel,
    receipts: &[CapturedPaintReceipt],
    frames: &[CapturedFrame],
    occurrences: &HashMap<usize, usize>,
    view_box: [f64; 4],
    axis: usize,
    control: &OperationControl,
) -> Result<Option<ViewportLabelSelection>, Failure> {
    let Some((layers, _)) = ordered_layers(doc, model, receipts, frames, occurrences, view_box, axis, control, None, None)? else { return Ok(None) };
    label_viewport_proof(&layers, model.nodes.len(), view_box, control)
}

#[derive(Debug)]
pub struct ConfiguredFlowInventory {
    pub rows: Vec<(String, [f64; 4])>,
    pub min_gap: f64,
}

use merman_render::svg::ConfiguredFlowPaint;

type FilterIndex<'doc, 'xml> = HashMap<&'doc str, Node<'doc, 'xml>>;

pub(super) fn configured_inventory<'doc,'xml>(doc: &'doc Document<'xml>, model: &FlowchartModel,
    receipts: &[CapturedPaintReceipt], paints: &[ConfiguredFlowPaint], bindings: &HashMap<usize,usize>,
    view: [f64;4], control: &OperationControl) -> Result<Option<ConfiguredFlowInventory>, Failure> {
    if paints.len() != model.nodes.len() || !(2..=8).contains(&paints.len()) { return Ok(None); }
    let axis = match model.direction.as_deref() { Some("LR") => 0, Some("TB" | "TD") => 1, _ => return Ok(None) };
    let Some((root, _)) = super::projected_styled_root(doc, Some("flowchart")) else { return Ok(None) };
    let Some(nodes) = super::projected_nodes_from_root(doc, root) else { return Ok(None) };
    let mut filters = HashMap::new();
    for def in root.children().filter(|node| node.has_tag_name("defs")) {
        checkpoint(control)?;
        for filter in def.children().filter(|node| node.has_tag_name("filter")) {
            checkpoint(control)?;
            let Some(id) = filter.attribute("id") else { return Ok(None) };
            if paints.iter().any(|p| p.filter_id.as_deref() == Some(id)) && filters.insert(id, filter).is_some() { return Ok(None); }
        }
    }
    let frames: Vec<_> = paints.iter().map(|p| p.frame).collect();
    let Some((layers, mut inventory)) = ordered_layers(doc, model, receipts, &frames, bindings, view, axis, control,
        Some(nodes), Some((paints, &filters)))? else { return Ok(None) };
    let guard = view[2].max(view[3]) / 16_384.;
    for (i, layer) in layers.iter().enumerate().filter(|(_, layer)| layer.row.is_some()) {
        checkpoint(control)?;
        let Some(viewport) = layer.bounds else { return Ok(None) };
        for later in &layers[i+1..] {
            let Some(gap) = later.bounds.and_then(|b| super::class_vector_gap(viewport,b)) else { return Ok(None) };
            inventory.min_gap = inventory.min_gap.min(gap - guard);
        }
    }
    Ok((inventory.rows.len() == paints.len() && inventory.min_gap.is_finite() && inventory.min_gap > 0.).then_some(inventory))
}

// Both variants use one model-to-drawn-node traversal, including the exact edge, occurrence,
// rectangle, projected viewport, captured binding and spatial reading-order checks.
fn ordered_layers<'doc,'xml>(doc: &'doc Document<'xml>, model: &FlowchartModel, receipts: &[CapturedPaintReceipt],
    frames: &[CapturedFrame], occurrences: &HashMap<usize,usize>, view_box: [f64;4], axis: usize,
    control: &OperationControl, nodes: Option<Node<'doc,'xml>>, configured: Option<(&[ConfiguredFlowPaint], &FilterIndex<'doc,'xml>)>)
    -> Result<Option<(Vec<LabelPaintLayer<'doc>>, ConfiguredFlowInventory)>, Failure> {
    let count = model.nodes.len();
    // Eight nodes require at most 28 later-rectangle checks.
    if !(2..=8).contains(&count) || model.edges.len() + 1 != count
        || !model.subgraphs.is_empty() || !model.class_defs.is_empty()
        || frames.len() != count || receipts.len() != count || occurrences.len() != count {
        return Ok(None);
    }
    let Some(coordinates) = ProjectedCoordinates::new(view_box) else { return Ok(None) };

    let Some(nodes) = nodes.or_else(|| projected_label_nodes(doc, "flowchart", 4194, STYLESHEET)) else { return Ok(None) };
    let Some((edges, _)) = flow_layers(nodes, None) else { return Ok(None) };
    let Some(frame_index) = ProjectedFrameIndex::new(doc, frames, control)? else { return Ok(None) };
    let mut edge_ids = HashSet::new();
    let mut adjacent = HashSet::new();
    for edge in &model.edges {
        if edge.label.as_ref().is_some_and(|label| !label.is_empty()) || !edge.classes.is_empty()
            || !edge.style.is_empty() || edge.animate == Some(true)
            || edge.stroke_kind != FlowEdgeStroke::Normal || edge.visibility != FlowEdgeVisibility::Visible
            || edge.start_marker != FlowEdgeMarker::None || edge.end_marker != FlowEdgeMarker::Point
            || !edge_ids.insert(edge.id.as_str()) || !adjacent.insert((edge.from.as_str(), edge.to.as_str())) {
            return Ok(None);
        }
    }
    for path in edges.children().filter(Node::is_element) {
        if !plain_edge(path, false) || !edge_ids.remove(path.attribute("data-id").unwrap_or("")) {
            return Ok(None);
        }
    }
    if !edge_ids.is_empty() { return Ok(None); }
    let mut source: HashMap<_, _> = model.nodes.iter().map(|node| (node.id.as_str(), node)).collect();
    if source.len() != count { return Ok(None); }
    let mut bindings = HashSet::new();
    let mut layers = Vec::with_capacity(2 * count);
    let mut checks = ConfiguredFlowInventory { rows: Vec::new(), min_gap: f64::INFINITY };
    let mut previous = None;
    let mut end = f64::NEG_INFINITY;
    let mut paint_order = frames.iter();
    for (position, owner) in nodes.children().filter(Node::is_element).enumerate() {
        checkpoint(control)?;
        let Some((id, label, rect, bounds)) = plain_node_parts(owner, coordinates) else { return Ok(None) };
        let Some(semantic) = source.remove(id) else { return Ok(None) };
        if semantic.is_subgraph_anchor() || semantic.icon.is_some() || semantic.img.is_some()
            || !semantic.classes.is_empty() || !semantic.styles.is_empty()
            || previous.is_some_and(|before| !adjacent.remove(&(before, id))) {
            return Ok(None);
        }
        let Some(frame) = paint_order.next() else { return Ok(None) };
        let kind = if configured.is_some() { ProjectedLabel::ConfiguredFlowNode } else { ProjectedLabel::FlowNode };
        let expected = semantic.label.as_deref().unwrap_or(id);
        let Some((layer, row, index)) = typed_label_layer(label, frame, &frame_index, receipts, occurrences,
            expected, view_box, coordinates, kind) else { return Ok(None) };
        let shell = if let Some((paints, filters)) = configured {
            let Some(item) = paints.get(position) else { return Ok(None) };
            let Some(viewport) = layer.bounds else { return Ok(None) };
            let Some(normalized) = normalized_viewport(viewport, view_box) else { return Ok(None) };
            let Some([ox, oy]) = owner.attribute("transform").and_then(|v| coordinates.translation(v)) else {return Ok(None)};
            let Some([lx, ly]) = label.attribute("transform").and_then(|v| coordinates.translation(v)) else {return Ok(None)};
            if item.shell_offset != rect.range().start || frame.matrix != [1.,0.,0.,1.,ox+lx,oy+ly] { return Ok(None); }
            let filter = match item.filter_id.as_deref() {
                Some(id) => match filters.get(id) { Some(f) => Some(*f), None => return Ok(None) },
                None => None,
            };
            let Some((extent, own_gap)) = sharp_shell_coverage(filter, bounds, item.stroke_width, viewport, view_box) else { return Ok(None) };
            checks.rows.push((expected.to_owned(), normalized));
            checks.min_gap = checks.min_gap.min(own_gap);
            LabelPaintLayer { bounds: Some(extent), shadow_owner: None, row: None }
        } else { stock_shell(owner.attribute("id").expect("plain node"), bounds) };
        if !bindings.insert(index) || row[axis] <= end + view_box[axis+2]/16_384. {
            return Ok(None);
        }
        previous = Some(id);
        end = row[axis+2];
        layers.extend([shell, layer]);
    }
    if !source.is_empty() || !adjacent.is_empty() || bindings.len() != count || paint_order.next().is_some() {
        return Ok(None);
    }
    Ok(Some((layers, checks)))
}

pub(super) fn flow_layers<'doc, 'xml>(nodes: Node<'doc, 'xml>, math_definitions: Option<Node<'doc, 'xml>>)
    -> Option<(Node<'doc, 'xml>, Node<'doc, 'xml>)> {
    let root = nodes.parent_element()?;
    let container = root.parent_element()?;
    // Before the nodes there may be only the pinned stylesheet, marker definitions and edges.
    // Markers cannot introduce label paint. SVG definitions after the group remain inert.
    if container.prev_siblings().skip(1).any(|n| n.is_element() && !n.has_tag_name("style") && Some(n) != math_definitions) {
        return None;
    }
    let mut bound_marker = false;
    for marker in root.prev_siblings().skip(1).filter(Node::is_element) {
        if !marker.has_tag_name("marker") { return None; }
        if marker.attribute("id") == Some(END_MARKER_ID) {
            if bound_marker || !plain_end_marker(marker) { return None; }
            bound_marker = true;
        }
    }
    if !bound_marker { return None; }
    let mut children = root.children().filter(Node::is_element);
    let clusters = children.next()?;
    let edges = children.next()?;
    let labels = children.next()?;
    if [(clusters, "clusters"), (edges, "edges edgePaths"), (labels, "edgeLabels")].into_iter()
        .any(|(node, class)| !node.has_tag_name("g") || node.attributes().len() != 1 || node.attribute("class") != Some(class))
        || clusters.children().any(|c| c.is_element())
        || (math_definitions.is_none() && labels.children().any(|c| c.is_element()))
        || children.next() != Some(nodes) || children.next().is_some() {
        return None;
    }
    Some((edges, labels))
}

// The single referenced marker must be this exact solid, reference-free path.
// An ID alone could resolve to extra paint inside an otherwise inert definition.
fn plain_end_marker(marker: Node<'_, '_>) -> bool {
    let attributes = [("id", END_MARKER_ID), ("class", "marker flowchart-v2"), ("viewBox", "0 0 11.5 14"),
        ("refX", "11.5"), ("refY", "7"), ("markerUnits", "userSpaceOnUse"),
        ("markerWidth", "10.5"), ("markerHeight", "14"), ("orient", "auto")];
    marker.attributes().len() == attributes.len()
        && attributes.iter().all(|&(key, value)| marker.attribute(key) == Some(value))
        && marker.first_element_child().is_some_and(|path|
            path.next_sibling_element().is_none() && path.has_tag_name("path")
            && !path.children().any(|n| n.is_element()) && path.attributes().len() == 3
            && path.attribute("d") == Some("M 0 0 L 11.5 7 L 0 14 z")
            && path.attribute("class") == Some("arrowMarkerPath")
            && path.attribute("style") == Some("stroke-width:0;stroke-dasharray:1, 0"))
}

pub(super) fn plain_edge(path: Node<'_, '_>, with_math_clip: bool) -> bool {
    const CLASS: &str = "edge-thickness-normal edge-pattern-solid edge-thickness-normal edge-pattern-solid flowchart-link";
    path.has_tag_name("path") && !path.children().any(|n| n.is_element())
        && path.attribute("class") == Some(CLASS) && path.attribute("data-edge") == Some("true")
        && path.attribute("data-et") == Some("edge") && path.attribute("data-look") == Some("neo")
        && path.attribute("marker-end").and_then(|ref_| ref_.strip_prefix("url(#")).and_then(|ref_| ref_.strip_suffix(')')) == Some(END_MARKER_ID)
        && path.attributes().all(|a| a.namespace().is_none() && (matches!(a.name(),
            "d" | "id" | "class" | "style" | "data-edge" | "data-et" | "data-id" | "data-points" | "data-look" | "marker-end")
            || (with_math_clip && a.name() == "clip-path")))
        && path.attribute("style").and_then(|style| style.strip_prefix("stroke-dasharray:"))
            .and_then(|style| style.strip_suffix(";stroke-dashoffset:0"))
            .is_some_and(|dashes| dashes.bytes().all(|byte| byte.is_ascii_digit() || matches!(byte, b' ' | b'.' | b'-')))
}

pub(super) fn plain_node<'doc, 'xml>(owner: Node<'doc, 'xml>, coordinates: ProjectedCoordinates)
    -> Option<(&'doc str, Node<'doc, 'xml>, LabelPaintLayer<'doc>)> {
    let (id, label, _, bounds) = plain_node_parts(owner, coordinates)?;
    Some((id, label, stock_shell(owner.attribute("id")?, bounds)))
}

fn stock_shell(id: &str, [l,t,r,b]: [f64;4]) -> LabelPaintLayer<'_> {
    // Two root units enclose the pinned 1px outline. Only the actual raster can qualify its blur.
    LabelPaintLayer { bounds: Some([l-2.,t-2.,r+2.,b+2.]), shadow_owner: Some(id), row: None }
}

fn plain_node_parts<'doc,'xml>(owner: Node<'doc,'xml>, coordinates: ProjectedCoordinates)
    -> Option<(&'doc str, Node<'doc,'xml>, Node<'doc,'xml>, [f64;4])> {
    let id = owner.attribute("id")?;
    let ordinal = id.strip_prefix(NODE_PREFIX)?;
    if !owner.has_tag_name("g") || owner.attribute("class") != Some("node default")
        || owner.attributes().len() != 6 || owner.attribute("data-look") != Some("neo")
        || owner.attribute("data-et") != Some("node") || ordinal.is_empty() || ordinal.len() > 6
        || !ordinal.bytes().all(|byte| byte.is_ascii_digit()) {
        return None;
    }
    let [dx, dy] = coordinates.translation(owner.attribute("transform")?)?;
    let mut children = owner.children().filter(Node::is_element);
    let rect = children.next()?;
    let label = children.next()?;
    if children.next().is_some() || !label.has_tag_name("g") || label.attribute("class") != Some("label")
        || label.attributes().len() != 2 || coordinates.translation(label.attribute("transform")?).is_none()
        || !rect.has_tag_name("rect") || rect.attribute("class") != Some("basic label-container")
        || rect.attributes().len() != 5 || rect.children().any(|n| n.is_element()) {
        return None;
    }
    let number = |name| rect.attribute(name)?.parse::<f64>().ok();
    let [x, y, w, h] = [number("x")?, number("y")?, number("width")?, number("height")?];
    if !coordinates.contains(x, y) || !coordinates.contains(w, h) || w <= 0. || h <= 0. {
        return None;
    }
    Some((owner.attribute("data-id")?, label, rect, [dx+x, dy+y, dx+x+w, dy+y+h]))
}

pub(super) fn label_layer<'doc, 'xml>(label: Node<'doc, 'xml>, frame: &CapturedFrame,
    index: &ProjectedFrameIndex<'_, 'doc, 'xml>, receipts: &[CapturedPaintReceipt],
    occurrences: &HashMap<usize, usize>, expected: &str, view_box: [f64; 4], coordinates: ProjectedCoordinates)
    -> Option<(LabelPaintLayer<'doc>, [f64; 4], usize)> {
    typed_label_layer(label,frame,index,receipts,occurrences,expected,view_box,coordinates,ProjectedLabel::FlowNode)
}

fn typed_label_layer<'doc,'xml>(label: Node<'doc,'xml>, frame: &CapturedFrame, index: &ProjectedFrameIndex<'_, 'doc,'xml>,
    receipts: &[CapturedPaintReceipt], occurrences: &HashMap<usize,usize>, expected: &str, view_box: [f64;4],
    coordinates: ProjectedCoordinates, kind: ProjectedLabel) -> Option<(LabelPaintLayer<'doc>, [f64;4], usize)> {
    let mut wrappers = label.children().filter(Node::is_element);
    let instance = projected_label_instance(wrappers.next()?)?;
    if wrappers.next().is_some() || frame.occurrence_offset != instance.range().start {
        return None;
    }
    let binding = *occurrences.get(&frame.group_offset)?;
    let receipt = receipts.get(binding)?;
    if expected.is_empty() || receipt.paint.logical_text != expected { return None; }
    let painted = *index.defs.get(&frame.group_offset)?;
    let layer = projected_label_layer(instance, frame, receipt, painted, view_box, coordinates, kind)?;
    Some((layer, layer.row?.1, binding))
}

#[cfg(test)]
#[test]
fn flow_inventory_requires_the_active_plain_marker_before_the_scene() {
    let marker = format!(r#"<marker id="{END_MARKER_ID}" class="marker flowchart-v2" viewBox="0 0 11.5 14"
        refX="11.5" refY="7" markerUnits="userSpaceOnUse" markerWidth="10.5" markerHeight="14" orient="auto">
        <path d="M 0 0 L 11.5 7 L 0 14 z" class="arrowMarkerPath" style="stroke-width:0;stroke-dasharray:1, 0"/>
        </marker>"#);
    let admitted = |leading: &str, following: &str| {
        let svg = format!(r#"<svg><g>{leading}<g class="root"><g class="clusters"/><g class="edges edgePaths"/>
            <g class="edgeLabels"/><g class="nodes"/></g></g><defs>{following}</defs></svg>"#);
        let doc = Document::parse(&svg).unwrap();
        let nodes = doc.descendants().find(|n| n.attribute("class") == Some("nodes")).unwrap();
        flow_layers(nodes, None).is_some()
    };
    assert!(admitted(&marker, ""));
    assert!(!admitted("", &marker));
    assert!(!admitted(&marker.replace("stroke-width:0", "fill:url(#different);stroke-width:0"), ""));
}

fn normalized_viewport([l,t,r,b]: [f64;4], [x,y,w,h]: [f64;4]) -> Option<[f64;4]> {
    let b = [(l-x)/w,(t-y)/h,(r-x)/w,(b-y)/h];
    (b.iter().all(|v| (0. ..=1.).contains(v)) && (b[0] as f32) < b[2] as f32 && (b[1] as f32) < b[3] as f32).then_some(b)
}

// CSS has established an opaque, square-cornered backing whose different-colored glyphs are
// painted afterwards. The normalized filter region clips SourceGraphic as well as its shadow.
fn sharp_shell_coverage(filter: Option<Node<'_, '_>>, rect: [f64;4], stroke: f64,
    viewport: [f64;4], view: [f64;4]) -> Option<([f64;4], f64)> {
    let coords = ProjectedCoordinates::new(view)?;
    let [l,t,r,b] = rect;
    if !coords.contains(l,t) || !coords.contains(r,b) || l>=r || t>=b || !stroke.is_finite() || stroke<0.
        || !coords.contains(stroke,stroke) || !viewport.iter().all(|v| v.is_finite())
        || viewport[0]>=viewport[2] || viewport[1]>=viewport[3] { return None; }
    let mut shift = [0.,0.];
    if let Some(filter) = filter {
        if !filter.has_tag_name(("http://www.w3.org/2000/svg", "filter")) || super::validate_zero_blur_filter(filter).is_err()
            || filter.attribute("filterUnits").is_some_and(|v| v != "objectBoundingBox") { return None; }
        // Admit a generously enclosing object-relative filter box. A smaller/displaced box
        // can clip away the opaque backing even when its later occlusion bound is still safe.
        let fraction = |name, default| match filter.attribute(name) {
            None => Some(default),
            Some(value) => {
                let value = value.trim();
                let (n, multiplier) = value.strip_suffix('%').map_or((value,1f32), |v| (v,0.01f32));
                let fraction = n.parse::<f32>().ok()? * multiplier;
                ((-4. ..=4.).contains(&fraction)).then_some(fraction)
            }
        };
        let [x,y,w,h] = [fraction("x",-0.1)?,fraction("y",-0.1)?,fraction("width",1.2)?,fraction("height",1.2)?];
        if x > -0.01 || y > -0.01 || x+w < 1.01 || y+h < 1.01 { return None; }
        let shadow = filter.first_element_child()?;
        let offset = |key| shadow.attribute(key).unwrap_or("2").trim().parse::<f32>().ok().map(f64::from);
        shift = [offset("dx")?,offset("dy")?];
        if !coords.contains(shift[0],shift[1]) { return None; }
    }
    // A full stroke width encloses the joins of an axis-aligned rectangle. Keep it clear
    // of the whole clipped hit viewport on the inside as well, accounting for Float rounding.
    let [mx,my] = [view[2]/16_384.,view[3]/16_384.];
    let inner = [l+stroke,t+stroke,r-stroke,b-stroke];
    let own_gap = super::er_selection::complete_inset(inner,viewport,[mx,my])?;
    let [dx,dy] = shift;
    let extent = [l-stroke+dx.min(0.),t-stroke+dy.min(0.),r+stroke+dx.max(0.),b+stroke+dy.max(0.)];
    (coords.contains(extent[0],extent[1]) && coords.contains(extent[2],extent[3])).then_some((extent,own_gap))
}

#[cfg(test)]
#[test]
fn configured_flow_backing_clipping_and_translated_later_shadow_are_independent() {
    let check = |region: &str, shadow: &str, viewport| {
        let svg = format!("<svg xmlns='http://www.w3.org/2000/svg'><defs><filter id='f' {region}><feDropShadow {shadow}/></filter></defs></svg>");
        let doc = Document::parse(&svg).unwrap();
        let filter = doc.descendants().find(|node| node.has_tag_name("filter")).unwrap();
        sharp_shell_coverage(Some(filter), [12.,12.,164.,57.], 2., viewport, [4.,4.,552.,61.])
    };
    let valid = "width='130%' height='130%'";
    let shift = "dx='4' dy='4' stdDeviation='0'";
    let viewport = [28.,24.,148.,45.];
    let (extent, gap) = check(valid,shift,viewport).unwrap();
    assert_eq!(extent,[10.,10.,170.,63.]);
    assert!(gap>9. && gap<10.);
    assert!(super::class_vector_gap([166.,30.,174.,38.], extent).is_none());
    assert!(check("x='0.4' width='20%' height='130%'",shift,viewport).is_none());
    assert!(check("filterUnits='userSpaceOnUse' width='130%' height='130%'",shift,viewport).is_none());
    assert!(check(valid,"stdDeviation='2'",viewport).is_none());
    assert!(check(valid,shift,[13.,24.,148.,45.]).is_none());
    assert_eq!(check(valid,"dx='-4' dy='-6' stdDeviation='0'",viewport).unwrap().0,[6.,4.,166.,59.]);
}

#[cfg(test)]
#[test]
fn configured_chain_joins_repeated_real_receipts_to_their_own_shell_and_use_or_refuses_all() {
    use super::{paint_receipt_tests::{group,receipt}, presentation_renderer, validate_paint_occurrences};
    use merman_render::svg::CapturedPaintDocument;
    let control = OperationControl::new();
    let source = presentation_renderer().prepare_presentation("flowchart LR\nA[Owned] --> B[Owned]",control.clone())
        .unwrap().unwrap().prepared_source();
    let model = source.flowchart_model().unwrap();
    let marker = format!(r#"<marker id="{END_MARKER_ID}" class="marker flowchart-v2" viewBox="0 0 11.5 14" refX="11.5" refY="7" markerUnits="userSpaceOnUse" markerWidth="10.5" markerHeight="14" orient="auto"><path d="M 0 0 L 11.5 7 L 0 14 z" class="arrowMarkerPath" style="stroke-width:0;stroke-dasharray:1, 0"/></marker>"#);
    let edge = format!(r#"<path class="edge-thickness-normal edge-pattern-solid edge-thickness-normal edge-pattern-solid flowchart-link" data-edge="true" data-et="edge" data-id="{}" data-look="neo" style="stroke-dasharray:5 1;stroke-dashoffset:0" marker-end="url(#{END_MARKER_ID})" d="M35 20L55 20"/>"#, model.edges[0].id);
    let owner = |index, id, x| format!(r##"<g class="node default" id="{NODE_PREFIX}{index}" data-id="{id}" data-et="node" data-look="neo" transform="translate({x},20)"><rect class="basic label-container" x="-16" y="-12" width="32" height="24"/><g class="label" transform="translate(-10,-6)"><g class="merman-foreignobject-fallback" data-merman-foreignobject="fallback" data-merman-source-classes="label" style="opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:matrix(1 0 0 1 0 0)"><use href="#label{index}" x="0" y="0" style="opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none"/></g></g></g>"##);
    let defs = |index| format!(r#"<defs><g id="label{index}"><svg x="0" y="0" width="20" height="12" viewBox="0 0 20 12" preserveAspectRatio="none" style="overflow:visible;opacity:1;display:inline;visibility:inherit;clip-path:none;mask:none;filter:none;transform:none;font-family:sans-serif;font-size:14px"><rect x="0" y="0" width="20" height="12" style="fill:none;stroke:none;opacity:0;display:inline;transform:none"/>{}</svg></g></defs>"#,group());
    let filter = "<defs><filter id='f' width='130%' height='130%'><feDropShadow dx='4' dy='4' stdDeviation='0'/></filter></defs>";
    let svg = format!(r#"<svg xmlns="http://www.w3.org/2000/svg" id="merman" class="flowchart" viewBox="0 0 100 50"><style>.node path{{fill:white}}</style><g>{marker}<g class="root"><g class="clusters"/><g class="edges edgePaths">{edge}</g><g class="edgeLabels"/><g class="nodes">{}{}</g></g></g>{filter}{}{}</svg>"#,owner(0,"A",20),owner(1,"B",75),defs(0),defs(1));
    let run = |svg: &str, wrong_shell: bool, shift: f64| {
        let doc = CapturedPaintDocument::parse(svg).unwrap();
        let receipts = [receipt(),receipt()];
        let mut bindings = HashMap::new();
        if validate_paint_occurrences(&doc,&receipts,&control,false,Some(&mut bindings)).is_err() { return None; }
        let nodes: Vec<_> = doc.descendants().filter(|n| n.attribute("data-et") == Some("node")).collect();
        let groups: Vec<_> = doc.descendants().filter(|n| n.has_attribute("data-merman-prepared-paint")).collect();
        let paints: Vec<_> = nodes.iter().enumerate().map(|(i,n)| ConfiguredFlowPaint {
            frame: CapturedFrame { group_offset:groups[i].range().start,
                occurrence_offset:n.descendants().find(|c| c.has_tag_name("use")).unwrap().range().start,
                matrix:[1.,0.,0.,1.,if i==0 {10.} else {65.+shift},14.] },
            shell_offset:nodes[if wrong_shell {1-i} else {i}].first_element_child().unwrap().range().start,
            stroke_width:2., filter_id:Some("f".into()),
        }).collect();
        configured_inventory(&doc,model,&receipts,&paints,&bindings,[0.,0.,100.,50.],&control).unwrap()
    };
    let proof = run(&svg,false,0.).unwrap();
    assert_eq!(proof.rows,[("Owned".into(),[0.1,0.28,0.3,0.52]),("Owned".into(),[0.65,0.28,0.85,0.52])]);
    assert!(proof.min_gap > 3. && proof.min_gap < 4.);
    for same_id in ["<defs><g id='f'/></defs>", "<defs><g><filter id='f' width='2%'><feDropShadow stdDeviation='0'/></filter></g></defs>"] {
        assert!(run(&svg.replace(filter,&format!("{same_id}{filter}")),false,0.).is_none());
    }
    assert!(run(&svg.replace("width='130%'", "width='1%'"),false,0.).is_none());
    assert!(run(&svg.replace("</defs></svg>","</defs><rect width='100' height='50' fill='black'/></svg>"),false,0.).is_none());
    assert!(run(&svg,true,0.).is_none());
    assert!(run(&svg,false,1.).is_none());
    assert!(run(&svg.replace("</defs></svg>","</defs><path d='M0 0h100v50z'/></svg>"),false,0.).is_none());
    assert!(run(&svg.replace("href=\"#label1\"","href=\"#label0\""),false,0.).is_none());
    assert!(run(&svg.replace("data-id=\"B\"","data-id=\"A\""),false,0.).is_none());
}
