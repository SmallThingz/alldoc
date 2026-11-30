//! Scope State selection to an accounted default root and its actual painter order.
use super::{
    CapturedFrame, CapturedPaintReceipt, Document, Failure, HashMap, HashSet, LabelPaintLayer,
    Node, OperationControl, OrderedViewportLabelSelection, ProjectedCoordinates,
    ProjectedFrameIndex, ProjectedLabel, checkpoint, label_viewport_proof, projected_label_instance,
    projected_label_layer, projected_label_nodes, projected_path_bounds,
};
use merman::model::families::state::StateDiagramRenderModel;

pub(super) const MAX_LABELS: usize = 8;
const CSS: [u8; 32] = [
    0x5d, 0x6c, 0xf8, 0x6e, 0x15, 0xf6, 0x40, 0xd8, 0x0f, 0x52, 0xd9, 0x8c, 0x9a, 0x53, 0x20, 0xc3,
    0x8b, 0x06, 0x9f, 0xd4, 0xb5, 0x9c, 0xcf, 0x44, 0x81, 0x36, 0x1d, 0x4c, 0x86, 0xe6, 0x74, 0x26,
];
const MARKER: &str = "merman_stateDiagram-barbEnd-margin";

pub(super) fn complete_state_inventory<'doc, 'xml>(
    doc: &'doc Document<'xml>, model: &StateDiagramRenderModel, receipts: &[CapturedPaintReceipt],
    frames: &[CapturedFrame], occurrences: &HashMap<usize, usize>, view_box: [f64; 4],
    control: &OperationControl,
) -> Result<Option<OrderedViewportLabelSelection>, Failure> {
    let count = receipts.len();
    if !(1..=MAX_LABELS).contains(&count) || frames.len() != count || occurrences.len() != count
        || model.nodes.len() > MAX_LABELS + 2 || model.edges.len() > 16
        || !model.style_classes.is_empty() || !model.links.is_empty() || model.direction != "TB" {
        return Ok(None);
    }
    let Some(coordinates) = ProjectedCoordinates::new(view_box) else { return Ok(None) };
    let Some(nodes) = projected_label_nodes(doc, "statediagram", 4684, CSS) else { return Ok(None) };
    let Some((edges, captions)) = ordinary_layers(nodes) else { return Ok(None) };
    let Some(index) = ProjectedFrameIndex::new(doc, frames, control)? else { return Ok(None) };
    let node_ids: HashSet<_> = model.nodes.iter().map(|node| node.id.as_str()).collect();
    let mut typed_nodes: HashMap<_, _> = model.nodes.iter().map(|node| (node.dom_id.as_str(), node)).collect();
    if node_ids.len() != model.nodes.len() || typed_nodes.len() != model.nodes.len() { return Ok(None); }
    let mut typed_edges: HashMap<_, _> = model.edges.iter().map(|edge| (edge.id.as_str(), edge)).collect();
    if typed_edges.len() != model.edges.len() { return Ok(None); }
    let mut required_captions = HashMap::new();
    for path in edges.children().filter(Node::is_element) {
        checkpoint(control)?;
        let Some(edge) = path.attribute("data-id").and_then(|id| typed_edges.remove(id)) else { return Ok(None) };
        if edge.classes != "transition" || !node_ids.contains(edge.start.as_str()) || !node_ids.contains(edge.end.as_str())
            || !plain_transition(path, edge.id.as_str()) {
            return Ok(None);
        }
        if !edge.label.is_empty() { required_captions.insert(edge.id.as_str(), edge.label.as_str()); }
    }
    if !typed_edges.is_empty() { return Ok(None); }
    let mut layers = Vec::with_capacity(count + model.nodes.len());
    let mut claimed = HashSet::new();
    let mut paint_order = frames.iter();
    let mut project = |label: Node<'doc, 'xml>, expected: &str, kind| {
        let frame = paint_order.next()?;
        let instance = projected_label_instance(only_child(label)?)?;
        if frame.occurrence_offset != instance.range().start { return None; }
        let receipt_index = *occurrences.get(&frame.group_offset)?;
        let receipt = receipts.get(receipt_index)?;
        if expected.is_empty() || expected.contains(['\r', '\n']) || receipt.paint.logical_text != expected
            || !claimed.insert(receipt_index) {
            return None;
        }
        let painted = *index.defs.get(&frame.group_offset)?;
        if !default_label_ink(painted, kind) { return None; }
        let layer = projected_label_layer(instance, frame, receipt, painted, view_box, coordinates, kind)?;
        layer.row?;
        Some(layer)
    };
    for caption in captions.children().filter(Node::is_element) {
        checkpoint(control)?;
        let Some(label) = only_child(caption) else { return Ok(None) };
        if translation(caption, "edgeLabel", 2, coordinates).is_none()
            || translation(label, "label", 3, coordinates).is_none() {
            return Ok(None);
        }
        let Some(expected) = label.attribute("data-id").and_then(|id| required_captions.remove(id)) else { return Ok(None) };
        let Some(layer) = project(label, expected, ProjectedLabel::StateTransition) else { return Ok(None) };
        layers.push(layer);
    }
    if !required_captions.is_empty() { return Ok(None); }
    for node in nodes.children().filter(Node::is_element) {
        checkpoint(control)?;
        let Some(id) = node.attribute("id").filter(|id| id.len() <= 200 && id.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))) else { return Ok(None) };
        let Some(typed) = id.strip_prefix("merman-").and_then(|id| typed_nodes.remove(id)) else { return Ok(None) };
        let shell_class = if typed.shape == "rect" { "node statediagram-state" } else { "node default" };
        let Some([dx, dy]) = translation(node, shell_class, 4, coordinates) else { return Ok(None) };
        if node.attribute("data-look") != Some("neo") || typed.is_group || typed.parent_id.is_some()
            || !typed.css_styles.is_empty() || !typed.css_compiled_styles.is_empty() || typed.css_classes != "statediagram-state"
            || typed.description.as_ref().is_some_and(|v| !v.is_empty()) {
            return Ok(None);
        }
        let Some(shell) = node.first_element_child() else { return Ok(None) };
        let known_shell = match typed.shape.as_str() {
            "stateStart" if typed.id == "root_start" && only_child(node).is_some() => start_circle(shell),
            "stateEnd" if typed.id == "root_end" && only_child(node).is_some() => end_shell(shell, coordinates),
            "rect" => state_rectangle(shell, coordinates),
            _ => None,
        };
        let Some([l,t,r,b]) = known_shell else { return Ok(None) };
        layers.push(LabelPaintLayer { row: None, bounds: Some([dx+l,dy+t,dx+r,dy+b]), shadow_owner: Some(id) });
        if typed.shape == "rect" {
            let Some(label) = shell.next_sibling_element().filter(|label| label.next_sibling_element().is_none()) else { return Ok(None) };
            if translation(label, "label", 2, coordinates).is_none() { return Ok(None); }
            let Some(expected) = typed.label.as_ref().and_then(|label| label.as_str()) else { return Ok(None) };
            let Some(layer) = project(label, expected, ProjectedLabel::Node) else { return Ok(None) };
            // The glyphs must lie over their own solid fill, inside the 5-unit rounded corner
            // and outline. The shell envelope already extends 2 units beyond the rectangle.
            let Some((_, ink)) = layer.row else { return Ok(None) };
            let [mx, my] = [view_box[2]/16_384., view_box[3]/16_384.];
            if ink[0] < dx+l+8.+mx || ink[1] < dy+t+8.+my
                || ink[2] > dx+r-8.-mx || ink[3] > dy+b-8.-my { return Ok(None); }
            layers.push(layer);
        }
    }
    if !typed_nodes.is_empty() || claimed.len() != count || paint_order.next().is_some() { return Ok(None); }
    let Some(reading_order) = visual_reading_order(&layers, view_box) else { return Ok(None) };
    Ok(label_viewport_proof(&layers, count, view_box, control)?.map(|proof|
        OrderedViewportLabelSelection { proof, reading_order }))
}

// The verified default painter must actually distinguish each label from its box.
fn default_label_ink(painted: Node<'_, '_>, kind: ProjectedLabel) -> bool {
    let fill = match kind {
        ProjectedLabel::Node => "#131300",
        ProjectedLabel::StateTransition => "#333",
        _ => return false,
    };
    painted.first_element_child().is_some() && painted.children().filter(Node::is_element)
        .all(|path| path.attribute("fill") == Some(fill))
}

fn visual_reading_order(layers: &[LabelPaintLayer<'_>], view_box: [f64; 4]) -> Option<Vec<usize>> {
    // A cyclic state graph has no traversal rank. Require disjoint measured bands.
    // Identical viewport top/bottom can share a band, with disjoint columns.
    let mut rows: Vec<_> = layers.iter().filter_map(|layer| layer.row.and(layer.bounds)).enumerate().collect();
    rows.sort_by(|(_,a),(_,b)| a[1].total_cmp(&b[1]).then_with(|| a[0].total_cmp(&b[0])));
    for ((_,a),(_,b)) in rows.iter().zip(rows.iter().skip(1)) {
        let overlap = if a[1] == b[1] && a[3] == b[3] { a[2] + view_box[2] / 16_384. >= b[0] }
            else { a[3] + view_box[3] / 16_384. >= b[1] };
        if overlap { return None; }
    }
    Some(rows.into_iter().map(|(i,_)| i).collect())
}

fn only_child<'doc, 'xml>(node: Node<'doc, 'xml>) -> Option<Node<'doc, 'xml>> {
    node.first_element_child().filter(|child| child.next_sibling_element().is_none())
}

fn translation(node: Node<'_, '_>, class: &str, attributes: usize, coordinates: ProjectedCoordinates) -> Option<[f64; 2]> {
    if !node.has_tag_name("g") || node.attribute("class") != Some(class) || node.attributes().len() != attributes { return None; }
    coordinates.translation(node.attribute("transform")?)
}

fn ordinary_layers<'doc, 'xml>(nodes: Node<'doc, 'xml>) -> Option<(Node<'doc, 'xml>, Node<'doc, 'xml>)> {
    let root = nodes.parent_element()?;
    if root.parent_element()?.prev_siblings().skip(1).any(|n| n.is_element() && !n.has_tag_name("style")) { return None; }
    let mut active_marker = false;
    for def in root.prev_siblings().skip(1).filter(Node::is_element) {
        if !def.has_tag_name("defs") || def.attributes().len() != 0 { return None; }
        let marker = only_child(def)?;
        if !marker.has_tag_name("marker") { return None; }
        if marker.attribute("id") == Some(MARKER) {
            if active_marker || !plain_marker(marker) { return None; }
            active_marker = true;
        }
    }
    let mut groups = root.children().filter(Node::is_element);
    let (clusters, edges, labels) = (groups.next()?, groups.next()?, groups.next()?);
    if !active_marker || clusters.first_element_child().is_some() || groups.next() != Some(nodes)
        || groups.next().is_some() || [(clusters,"clusters"), (edges,"edges edgePaths"), (labels,"edgeLabels")]
            .into_iter().any(|(el,class)| !el.has_tag_name("g") || el.attributes().len()!=1 || el.attribute("class") != Some(class)) {
        return None;
    }
    Some((edges, labels))
}

fn plain_marker(marker: Node<'_, '_>) -> bool {
    let attributes = [("id", MARKER), ("refX","17"), ("refY","7"), ("markerWidth","20"),
        ("markerHeight","14"), ("markerUnits","userSpaceOnUse"), ("orient","auto")];
    marker.attributes().len() == attributes.len() && attributes.iter().all(|&(k,v)| marker.attribute(k)==Some(v))
        && only_child(marker).is_some_and(|path| path.has_tag_name("path") && path.attributes().len()==2
            && path.first_element_child().is_none() && path.attribute("d")==Some("M 19,7 L11,14 L13,7 L11,0 Z")
            && path.attribute("fill")==Some("#333333"))
}

fn plain_transition(path: Node<'_, '_>, typed_id: &str) -> bool {
    path.has_tag_name("path") && path.first_element_child().is_none()
        && path.attribute("class")==Some("edge-thickness-normal edge-pattern-solid transition")
        && path.attribute("data-edge")==Some("true") && path.attribute("data-et")==Some("edge")
        && path.attribute("data-look")==Some("neo")
        && path.attribute("id").and_then(|id|id.strip_prefix("merman-"))==Some(typed_id)
        && path.attribute("marker-end")==Some("url(#merman_stateDiagram-barbEnd-margin)")
        && path.attributes().all(|a| a.namespace().is_none() && matches!(a.name(),
            "d"|"id"|"class"|"style"|"data-edge"|"data-et"|"data-id"|"data-points"|"data-look"|"marker-end"))
        && path.attribute("style").and_then(|s|s.strip_prefix("stroke-dasharray:"))
            .and_then(|s|s.strip_suffix(";stroke-dashoffset:0;fill:none;fill:none"))
            .is_some_and(|s|s.bytes().all(|b| b.is_ascii_digit() || matches!(b,b' '|b'.'|b'-')))
}

fn start_circle(circle: Node<'_, '_>) -> Option<[f64; 4]> {
    (circle.has_tag_name("circle") && circle.first_element_child().is_none() && circle.attributes().len()==4
        && circle.attribute("class")==Some("state-start") && circle.attribute("r")==Some("7")
        && circle.attribute("width")==Some("14") && circle.attribute("height")==Some("14"))
        .then_some([-9.,-9.,9.,9.])
}

fn state_rectangle(rect: Node<'_, '_>, coordinates: ProjectedCoordinates) -> Option<[f64; 4]> {
    if !rect.has_tag_name("rect") || rect.first_element_child().is_some() || rect.attributes().len()!=7
        || rect.attribute("class")!=Some("basic label-container")
        || rect.attribute("rx")!=Some("5") || rect.attribute("ry")!=Some("5") { return None; }
    let number = |name| rect.attribute(name)?.parse::<f64>().ok();
    let [x,y,w,h] = [number("x")?,number("y")?,number("width")?,number("height")?];
    (w>0. && h>0. && coordinates.contains(x,y) && coordinates.contains(w,h)).then_some([x-2.,y-2.,x+w+2.,y+h+2.])
}

fn end_shell(shell: Node<'_, '_>, coordinates: ProjectedCoordinates) -> Option<[f64; 4]> {
    if !shell.has_tag_name("g") || shell.attributes().len()!=1 || shell.attribute("class")!=Some("outer-path") { return None; }
    let mut outer = shell.children().filter(Node::is_element);
    let (fill, stroke, inner) = (outer.next()?, outer.next()?, outer.next()?);
    if outer.next().is_some() || !inner.has_tag_name("g") || inner.attributes().len()!=0 { return None; }
    let mut parts = inner.children().filter(Node::is_element);
    let (dot, rim) = (parts.next()?, parts.next()?);
    if parts.next().is_some() { return None; }
    let mut bounds = [f64::INFINITY,f64::INFINITY,f64::NEG_INFINITY,f64::NEG_INFINITY];
    for (path, fill, stroke, width, dash) in [(fill,"#ECECFF","none","0",None),
        (stroke,"none","#333333","2",Some("0 0")), (dot,"#9370DB","none","0",None),
        (rim,"none","#9370DB","2",Some("0 0"))] {
        let [l,t,r,b] = projected_path_bounds(path, fill, stroke, width, dash, coordinates, 8192)?;
        bounds = [bounds[0].min(l),bounds[1].min(t),bounds[2].max(r),bounds[3].max(b)];
    }
    // Two-unit maximum stroke with the default miter limit of four.
    Some([bounds[0]-4.,bounds[1]-4.,bounds[2]+4.,bounds[3]+4.])
}

#[cfg(test)]
#[test]
fn visual_bands_keep_caption_order_and_decline_crossing_rows() {
    let row = |bounds| LabelPaintLayer { bounds: Some(bounds), row: Some((0, bounds)), shadow_owner: None };
    let mut layers = [row([32.,146.,80.,170.]),row([84.,146.,123.,170.]),
        row([20.,74.,140.,98.]),row([20.,218.,140.,242.])];
    let view = [4.,4.,152.,308.];
    assert_eq!(visual_reading_order(&layers, view), Some(vec![2,0,1,3]));
    layers[1] = row([84.,145.,123.,169.]);
    assert!(visual_reading_order(&layers, view).is_none());
    layers[1] = row([80.,146.,123.,170.]);
    assert!(visual_reading_order(&layers, view).is_none());
}

#[cfg(test)]
#[test]
fn state_inventory_requires_the_actual_reference_free_margin_marker() {
    let source = format!(r##"<marker id="{MARKER}" refX="17" refY="7" markerWidth="20"
        markerHeight="14" markerUnits="userSpaceOnUse" orient="auto">
        <path d="M 19,7 L11,14 L13,7 L11,0 Z" fill="#333333"/>
        </marker>"##);
    let admitted = |svg: &str| plain_marker(Document::parse(svg).unwrap().root_element());
    assert!(admitted(&source));
    assert!(!admitted(&source.replace("userSpaceOnUse", "strokeWidth")));
    assert!(!admitted(&source.replace("#333333", "url(#other)")));
}

#[cfg(test)]
#[test]
fn state_inventory_requires_distinguishable_default_label_ink() {
    let allowed = |fill, kind| {
        let svg = format!(r#"<g><path fill="{fill}"/></g>"#);
        default_label_ink(Document::parse(&svg).unwrap().root_element(), kind)
    };
    assert!(allowed("#131300", ProjectedLabel::Node));
    assert!(allowed("#333", ProjectedLabel::StateTransition));
    assert!(!allowed("#ECECFF", ProjectedLabel::Node));
    assert!(!allowed("rgba(51,51,51,0.001)", ProjectedLabel::StateTransition));
}
