//! Whole-label inventory for flat classic boards with solid, disjoint columns and cards.
use super::{
    CapturedFrame, CapturedPaintReceipt, Document, Failure, HashMap, HashSet, LabelPaintLayer,
    Node, OperationControl, ProjectedCoordinates, ProjectedFrameIndex, ProjectedLabel,
    checkpoint, class_vector_gap, projected_label_instance, projected_label_layer,
    projected_label_root,
};
use merman::model::families::kanban::KanbanDiagramRenderModel;

pub(super) const MAX_LABELS: usize = 16;
const CSS: [u8; 32] = [
    0xba, 0xef, 0x46, 0x7f, 0x54, 0x1d, 0xc0, 0xd5, 0x5e, 0x05, 0x55, 0xc9, 0x34, 0x9f, 0x86, 0x59,
    0xe1, 0x55, 0x29, 0x53, 0x2d, 0xe8, 0x3f, 0x40, 0x77, 0xbf, 0x98, 0xa4, 0xc2, 0xb1, 0xba, 0x45,
];

#[derive(Debug)]
pub struct KanbanLabelInventory {
    pub order: Vec<usize>,
    /// Direct, scale-bound proof including the known viewport clips.
    pub min_vector_gap: f64,
    /// Known solid paint clearance when the real raster's clips are proven separately.
    pub paint_gap: f64,
    pub clips: Vec<KanbanClipCheck>,
}

#[derive(Debug)]
pub struct KanbanClipCheck {
    pub owner: String,
    pub origin: [f64; 2],
    pub bounds: [f64; 4],
}

#[derive(Clone, Copy)]
struct OwnedLabel {
    index: usize,
    shell: [f64; 4],
    ink: [f64; 4],
}

pub(super) fn complete_kanban_inventory<'doc, 'xml>(
    doc: &'doc Document<'xml>, model: &KanbanDiagramRenderModel, receipts: &[CapturedPaintReceipt],
    frames: &[CapturedFrame], occurrences: &HashMap<usize, usize>, view_box: [f64; 4],
    control: &OperationControl,
) -> Result<Option<KanbanLabelInventory>, Failure> {
    let count = model.nodes.len();
    if !(1..=MAX_LABELS).contains(&count) || frames.len() != count || receipts.len() != count || occurrences.len() != count {
        return Ok(None);
    }
    let Some(coordinates) = ProjectedCoordinates::new(view_box) else { return Ok(None) };
    let Some(root) = projected_label_root(doc, None, 12187, CSS) else { return Ok(None) };
    let Some((sections, items)) = board_layers(root) else { return Ok(None) };
    let Some(index) = ProjectedFrameIndex::new(doc, frames, control)? else { return Ok(None) };
    let mut typed: HashMap<_, _> = model.nodes.iter().map(|node| (node.id.as_str(), node)).collect();
    if typed.len() != count || typed.values().any(|node| node.ticket.is_some() || node.priority.is_some()
        || node.assigned.is_some() || node.icon.is_some() || node.compatibility().css_classes.is_some()) {
        return Ok(None);
    }
    let mut layers = Vec::with_capacity(count * 2);
    let mut bindings = HashSet::new();
    let mut paint = frames.iter().enumerate();
    let mut paint_gap = f64::INFINITY;
    let mut clip_gap = f64::INFINITY;
    let mut clips = Vec::with_capacity(count);
    let mut bind = |label: Node<'doc, 'xml>, expected: &str, shell| {
        let (i,frame) = paint.next()?;
        let instance = projected_label_instance(only_child(label)?)?;
        if frame.occurrence_offset != instance.range().start { return None; }
        let binding = *occurrences.get(&frame.group_offset)?;
        let receipt = receipts.get(binding)?;
        if expected.is_empty() || expected.contains(['\r','\n']) || receipt.paint.logical_text != expected
            || !bindings.insert(binding) { return None; }
        let glyphs = *index.defs.get(&frame.group_offset)?;
        if !glyphs.children().filter(Node::is_element).all(|glyph| glyph.attribute("fill") == Some("#333")) { return None; }
        let layer = projected_label_layer(instance, frame, receipt, glyphs, view_box, coordinates, ProjectedLabel::Node)?;
        let (_,ink) = layer.row?;
        // Past the rounded left/right corner, this is over the light opaque backing.
        let [l,t,r,b] = shell;
        let backdrop = [l+6.,t+1.,r-6.,b-1.];
        let [x,y,w,h] = view_box;
        let viewport = layer.bounds?;
        paint_gap = paint_gap.min(interior_gap(backdrop,ink)?);
        clip_gap = clip_gap.min(interior_gap(viewport,ink)?)
            .min(interior_gap([x,y,x+w,y+h],ink)?);
        let owner = instance.attribute("href")?.strip_prefix('#')?;
        let suffix = owner.strip_prefix("merman-foreignobject-label-")?;
        if suffix.is_empty() || suffix.len() > 6 || !suffix.bytes().all(|byte| byte.is_ascii_digit()) { return None; }
        let origin = [(viewport[0]-x)/w, (viewport[1]-y)/h];
        let bounds = [(ink[0]-x)/w, (ink[1]-y)/h, (ink[2]-x)/w, (ink[3]-y)/h];
        clips.push(KanbanClipCheck { owner: owner.into(), origin, bounds });
        // Classic default shell outlines are at most 1px. The rounded rectangle has no miter spike.
        layers.push(LabelPaintLayer { bounds: Some([l-1.,t-1.,r+1.,b+1.]), row: None, shadow_owner: None });
        layers.push(layer);
        Some(OwnedLabel { index:i, shell, ink })
    };
    let mut columns = Vec::new();
    for group in sections.children().filter(Node::is_element) {
        checkpoint(control)?;
        let Some(id) = group.attribute("id").and_then(|id| id.strip_prefix("merman-")) else { return Ok(None) };
        let Some(node) = typed.remove(id).filter(|node| node.is_group && node.parent_id.is_none()) else { return Ok(None) };
        let Some((label, shell)) = section(group, coordinates) else { return Ok(None) };
        let Some(head) = bind(label, &node.label, shell) else { return Ok(None) };
        columns.push((id, head, Vec::new()));
    }
    for group in items.children().filter(Node::is_element) {
        checkpoint(control)?;
        let Some(id) = group.attribute("id").and_then(|id| id.strip_prefix("merman-")) else { return Ok(None) };
        let Some(node) = typed.remove(id).filter(|node| !node.is_group) else { return Ok(None) };
        let Some((_, head, cards)) = columns.iter_mut().find(|(id,_,_)| node.parent_id.as_deref() == Some(*id)) else { return Ok(None) };
        let Some((label, shell)) = card(group, coordinates) else { return Ok(None) };
        let Some(bound) = bind(label, &node.label, shell) else { return Ok(None) };
        if interior_gap(head.shell, shell).is_none() || shell[1] <= head.ink[3] { return Ok(None); }
        cards.push(bound);
    }
    if !typed.is_empty() || bindings.len() != count || paint.next().is_some() { return Ok(None); }
    columns.sort_by(|(_,a,_),(_,b,_)| a.shell[0].total_cmp(&b.shell[0]));
    if columns.windows(2).any(|v| v[0].1.shell[2] + view_box[2]/16_384. >= v[1].1.shell[0]) { return Ok(None); }
    let mut order = Vec::with_capacity(count);
    for (_, head, mut cards) in columns {
        checkpoint(control)?;
        cards.sort_by(|a,b| a.shell[1].total_cmp(&b.shell[1]));
        if cards.windows(2).any(|v| v[0].shell[3] + view_box[3]/16_384. >= v[1].shell[1]) { return Ok(None); }
        order.push(head.index);
        order.extend(cards.into_iter().map(|row| row.index));
    }
    for (i, layer) in layers.iter().enumerate() {
        let Some((_, ink)) = layer.row else { continue };
        checkpoint(control)?;
        for later in &layers[i+1..] {
            let Some(gap) = later.bounds.and_then(|bounds| class_vector_gap(ink,bounds)) else { return Ok(None) };
            paint_gap = paint_gap.min(gap);
        }
    }
    if order.len() != count || !paint_gap.is_finite() || !clip_gap.is_finite() { return Ok(None); }
    // A viewport that begins outside the root can still qualify for the direct
    // scale-bound proof, but does not enter the simple on-raster receipt.
    if clips.iter().any(|check| check.origin.iter().any(|v| !(0. ..=1.).contains(v))) { clips.clear(); }
    Ok(Some(KanbanLabelInventory { order, min_vector_gap: paint_gap.min(clip_gap), paint_gap, clips }))
}

fn interior_gap(outer: [f64; 4], inner: [f64; 4]) -> Option<f64> {
    let gap = (inner[0]-outer[0]).min(inner[1]-outer[1]).min(outer[2]-inner[2]).min(outer[3]-inner[3]);
    (gap.is_finite() && gap > 0.).then_some(gap)
}

fn only_child<'doc,'xml>(node: Node<'doc,'xml>) -> Option<Node<'doc,'xml>> {
    node.first_element_child().filter(|child| child.next_sibling_element().is_none())
}

fn board_layers<'doc,'xml>(root: Node<'doc,'xml>) -> Option<(Node<'doc,'xml>,Node<'doc,'xml>)> {
    if root.attribute("aria-roledescription") != Some("kanban") { return None; }
    let mut rows = root.children().filter(Node::is_element);
    let (style, empty, sections, items) = (rows.next()?, rows.next()?, rows.next()?, rows.next()?);
    if !style.has_tag_name("style") || !empty.has_tag_name("g") || empty.attributes().len()!=0 || empty.first_element_child().is_some()
        || rows.any(|def| !def.has_tag_name("defs") || def.attributes().len()!=0)
        || [(sections,"sections"),(items,"items")].into_iter().any(|(node, class)|
            !node.has_tag_name("g") || node.attributes().len()!=1 || node.attribute("class")!=Some(class)) {
        return None;
    }
    Some((sections,items))
}

fn section<'doc,'xml>(group: Node<'doc,'xml>, coordinates: ProjectedCoordinates) -> Option<(Node<'doc,'xml>,[f64;4])> {
    let slot = group.attribute("class")?.strip_prefix("cluster undefined section-")?;
    // This default stylesheet fixes these section backgrounds to opaque light colors.
    if !group.has_tag_name("g") || group.attributes().len()!=3 || group.attribute("data-look")!=Some("classic")
        || !matches!(slot,"1"|"2"|"3"|"4"|"5"|"6"|"7"|"8"|"9"|"10") { return None; }
    let rect = group.first_element_child()?;
    let label = rect.next_sibling_element()?;
    if label.next_sibling_element().is_some() || !label.has_tag_name("g") || label.attributes().len()!=2
        || label.attribute("class")!=Some("cluster-label") { return None; }
    coordinates.translation(label.attribute("transform")?)?;
    Some((label,rectangle(rect,None,[0.,0.],coordinates)?))
}

fn card<'doc,'xml>(group: Node<'doc,'xml>, coordinates: ProjectedCoordinates) -> Option<(Node<'doc,'xml>,[f64;4])> {
    if !group.has_tag_name("g") || group.attributes().len()!=3 || group.attribute("class")!=Some("node undefined") { return None; }
    let delta = coordinates.translation(group.attribute("transform")?)?;
    let mut children = group.children().filter(Node::is_element);
    let (rect, label, extra_left, extra_right) = (children.next()?,children.next()?,children.next()?,children.next()?);
    if children.next().is_some() || [extra_left,extra_right].into_iter().any(|extra| extra.first_element_child().is_some()) { return None; }
    for part in [label,extra_left,extra_right] {
        if !part.has_tag_name("g") || part.attributes().len()!=3 || part.attribute("class")!=Some("label")
            || part.attribute("style")!=Some("text-align:left !important") { return None; }
        coordinates.translation(part.attribute("transform")?)?;
    }
    Some((label,rectangle(rect,Some("basic label-container __APA__"),delta,coordinates)?))
}

fn rectangle(rect: Node<'_, '_>, class: Option<&str>, [dx,dy]: [f64; 2], coordinates: ProjectedCoordinates) -> Option<[f64;4]> {
    if !rect.has_tag_name("rect") || rect.first_element_child().is_some()
        || rect.attribute("class")!=class || rect.attributes().len()!=6+usize::from(class.is_some())
        || rect.attribute("rx")!=Some("5") || rect.attribute("ry")!=Some("5") { return None; }
    let number = |name| rect.attribute(name)?.parse::<f64>().ok();
    let [x,y,w,h] = [number("x")?,number("y")?,number("width")?,number("height")?];
    (w>0. && h>0. && coordinates.contains(x,y) && coordinates.contains(w,h)).then_some([x+dx,y+dy,x+dx+w,y+dy+h])
}
