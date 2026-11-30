//! Selected-only join between sealed prepared math, captured labels and stock Flow paint.
use super::{CapturedFrame, CapturedPaintReceipt, Document, Failure, HashMap, HashSet, LabelPaintLayer,
    OperationControl, ProjectedCoordinates, ProjectedFrameIndex, ViewportLabelSelection, checkpoint,
    label_viewport_proof, projected_label_nodes};
use super::flow_selection::{STYLESHEET, flow_layers, label_layer, plain_edge, plain_node};
use merman::model::families::flowchart::{FlowEdgeMarker, FlowEdgeStroke, FlowEdgeVisibility, FlowchartModel};
use roxmltree::Node;
use sha2::{Digest, Sha256};

const MAX_RECEIPTS: usize = 16;
const OCCURRENCE: &str = "data-merman-prepared-math-occurrence";
const CLASS: &str = "merman-prepared-math-native";

#[derive(Clone, Debug, PartialEq)]
pub struct InlineMathGlyph {
    pub start: usize, pub end: usize,
    pub bounds: [f64; 4], pub interior: [f64; 4],
}

#[derive(Clone, Debug, PartialEq)]
pub struct InlineMathScripts {
    pub start: usize, pub base_end: usize, pub lower_end: usize, pub end: usize,
}

#[derive(Clone, Debug, PartialEq)]
pub struct InlineMathReceipt {
    pub occurrence: String, pub view_box: [f64; 4], pub body_digest: [u8; 32],
    pub text: String, pub glyphs: Vec<InlineMathGlyph>, pub scripts: Vec<InlineMathScripts>,
    pub breaks: Vec<usize>,
}

pub struct InlineMathReceipts {
    entries: Option<Vec<InlineMathReceipt>>,
    remaining: usize,
    work: usize,
}

impl InlineMathReceipts {
    pub fn new(work: usize) -> Self { Self { entries:Some(Vec::new()), remaining:MAX_RECEIPTS, work } }

    pub fn observe(&mut self, prove: impl FnOnce(&mut usize) -> Option<InlineMathReceipt>) {
        if self.remaining == 0 { self.entries = None; return; }
        let Some(entries) = self.entries.as_mut() else { return; };
        self.remaining -= 1;
        let Some(receipt) = prove(&mut self.work) else { self.entries = None; return; };
        if entries.contains(&receipt) { return; }
        if entries.iter().any(|prior| prior.occurrence == receipt.occurrence) {
            // Differing preparations for one owner are ambiguous.
            self.entries = None;
        } else { entries.push(receipt); }
    }
}

#[derive(Debug)]
pub struct InlineMathFlowSelection {
    pub view_box: [f64; 4], pub viewport: ViewportLabelSelection,
    pub rows: Vec<InlineMathRow>, pub clips: Vec<InlineMathClip>, pub plain_count: usize,
}

#[derive(Debug)]
pub enum InlineMathRow {
    Plain(usize, String),
    Formula(InlineMathReceipt),
}

#[derive(Debug)]
pub struct InlineMathClip {
    pub owner: String, pub origin: [f64; 2], pub bounds: [f64; 4], pub local_bounds: [f64; 4],
}

fn contained(outer: [f64; 4], inner: [f64; 4], margin: f64) -> bool {
    inner[0] > outer[0]+margin && inner[1] > outer[1]+margin
        && inner[2]+margin < outer[2] && inner[3]+margin < outer[3]
}

fn hull(rectangles: impl Iterator<Item=[f64; 4]>) -> Option<[f64; 4]> {
    rectangles.reduce(|[l,t,r,b],[a,c,u,v]| [l.min(a),t.min(c),r.max(u),b.max(v)])
}

fn only_child<'doc,'xml>(node: Node<'doc,'xml>, tag: &str) -> Option<Node<'doc,'xml>> {
    let child = node.first_element_child()?;
    (child.has_tag_name(tag) && child.next_sibling_element().is_none()).then_some(child)
}

fn local_reference(value: &str) -> Option<&str> { value.strip_prefix("url(#")?.strip_suffix(')') }

fn numbered(id: &str, prefix: &str) -> bool {
    id.strip_prefix(prefix).is_some_and(|n| !n.is_empty() && n.len() <= 6 && n.bytes().all(|b| b.is_ascii_digit()))
}

fn root_rect([x,y,w,h]: [f64; 4]) -> [f64;4] { [x,y,x+w,y+h] }

struct SelectedFormula<'doc> {
    paint: LabelPaintLayer<'doc>, row: InlineMathReceipt, clip: InlineMathClip,
}

fn formula<'doc,'xml>(label: Node<'doc,'xml>, definitions: Node<'doc,'xml>, expected: &str,
    [x,y]: [f64; 2], view_box: [f64; 4], coordinates: ProjectedCoordinates,
    receipts: &[InlineMathReceipt], used: &mut HashSet<String>) -> Option<SelectedFormula<'doc>> {
    let instance = only_child(label,"use")?;
    if instance.attributes().len() != 4 || instance.attribute("class") != Some(CLASS)
        || instance.attribute(OCCURRENCE) != Some(expected) || instance.first_element_child().is_some() { return None; }
    let owner = instance.attribute("href")?.strip_prefix('#')?;
    if !numbered(owner,"merman-prepared-math-") || !used.insert(owner.into()) { return None; }
    let definition = definitions.children().find(|n| n.attribute("id") == Some(owner))?;
    let projection = only_child(definition,"g")?;
    let line = only_child(projection,"g")?;
    let svg = only_child(line,"svg")?;
    if definition.attributes().len() != 1 || projection.attributes().len() != 2
        || line.attributes().len() != 1 || line.attribute("transform") != Some("translate(0 0)")
        || svg.attributes().len() != 5 || svg.attribute("x") != Some("0") || svg.attribute("y") != Some("0")
        || !svg.attributes().all(|a| matches!(a.name(),"x"|"y"|"width"|"height"|"viewBox") && a.namespace().is_none()) { return None; }
    let w = svg.attribute("width")?.parse::<f64>().ok()?;
    let h = svg.attribute("height")?.parse::<f64>().ok()?;
    if w <= 0. || h <= 0. || !coordinates.contains(w,h)
        || projection.attribute("data-merman-prepared-math-width") != svg.attribute("width")
        || projection.attribute("data-merman-prepared-math-height") != svg.attribute("height") { return None; }
    let values = svg.attribute("viewBox")?.split_ascii_whitespace().map(str::parse::<f64>)
        .collect::<Result<Vec<_>,_>>().ok()?;
    let [vx,vy,vw,vh] = <[f64;4]>::try_from(values).ok()?;
    let source = svg.document().input_text().get(svg.range())?;
    let body = source.get(source.find('>')?+1..)?.strip_suffix("</svg>")?;
    let digest: [u8;32] = Sha256::digest(body.as_bytes()).into();
    let mut row = receipts.iter().find(|r| r.occurrence == expected && r.view_box == [vx,vy,vw,vh] && r.body_digest == digest)?.clone();
    let [dx,dy] = coordinates.translation(instance.attribute("transform")?)?;
    let (px,py) = (x+dx,y+dy);
    let scale = (w/vw).min(h/vh);
    if !coordinates.contains(px,py) || !scale.is_finite() || !(1. ..=128.).contains(&scale)
        || (w-vw*scale).abs() > 0.000_01 || (h-vh*scale).abs() > 0.000_01 { return None; }
    let (ax,ay) = (px+(w-vw*scale)/2.,py+(h-vh*scale)/2.);
    let transform = |[l,t,r,b]: [f64;4]| [ax+(l-vx)*scale,ay+(t-vy)*scale,ax+(r-vx)*scale,ay+(b-vy)*scale];
    let local_bounds = hull(row.glyphs.iter().map(|g| g.interior))?;
    for glyph in &mut row.glyphs { glyph.bounds = transform(glyph.bounds); }
    let ink = hull(row.glyphs.iter().map(|g| g.bounds))?;
    let interior = transform(local_bounds);
    let [rx,ry,rw,rh] = view_box;
    let normalized = |[l,t,r,b]:[f64;4]| [(l-rx)/rw,(t-ry)/rh,(r-rx)/rw,(b-ry)/rh];
    if !contained(root_rect(view_box),ink,rw.max(rh)/16_384.) { return None; }
    let origin = [(px-rx)/rw,(py-ry)/rh];
    if origin.iter().any(|v| !(0. ..=1.).contains(v)) { return None; }
    let clip = InlineMathClip { owner:owner.into(), origin, bounds:normalized(interior), local_bounds };
    let paint = LabelPaintLayer { bounds:Some(ink), row:Some((instance.range().start,ink)), shadow_owner:None };
    Some(SelectedFormula { paint, row, clip })
}

fn emitted_rect(value: &str) -> Option<[f64; 4]> {
    let (start, rest) = value.strip_prefix('M')?.split_once('H')?;
    let (x,y) = start.split_once(' ')?;
    let (right, rest) = rest.split_once('V')?;
    let (bottom, left) = rest.split_once('H')?;
    if left.strip_suffix('Z')? != x { return None; }
    let [l,t,r,b] = [x,y,right,bottom].map(|v| v.parse::<f64>().unwrap_or(f64::NAN));
    ([l,t,r,b].iter().all(|v| v.is_finite()) && l<r && t<b).then_some([l,t,r,b])
}

fn edge_clearance(path: Node<'_, '_>, definitions: Node<'_, '_>, label: &SelectedFormula<'_>,
    root: [f64; 4], used: &mut HashSet<String>) -> Option<f64> {
    if !plain_edge(path,true) { return None; }
    let id = local_reference(path.attribute("clip-path")?)?;
    if id.strip_suffix("-edge-clip") != Some(label.clip.owner.as_str()) || !used.insert(id.into()) { return None; }
    let clip = definitions.children().find(|n| n.attribute("id") == Some(id))?;
    let rings = only_child(clip,"path")?;
    if !clip.has_tag_name("clipPath") || clip.attributes().len() != 1
        || rings.attributes().len() != 2 || rings.attribute("clip-rule") != Some("evenodd")
        || rings.first_element_child().is_some() { return None; }
    let (outer,hole) = rings.attribute("d")?.split_once("Z M")?;
    let outer = emitted_rect(&format!("{outer}Z"))?;
    let [l,t,r,b] = emitted_rect(&format!("M{hole}"))?;
    let margin = root[2].max(root[3])/16_384.;
    if outer != root_rect(root) || !contained(outer,[l,t,r,b],margin) { return None; }
    let [x,y,right] = horizontal_edge(path)?;
    let [a,c,u,v] = label.paint.bounds?;
    // This horizontal one-pixel stroke is wholly within the vertical band of
    // the rectangular cutout. Its only paint near glyphs is beyond either side.
    // The pinned 10.5-unit end marker is also wholly to the right of the hole.
    if !(x < l && r+12. < right && t+1. < y && y < b-1.
        && l < a && u < r && t < c && v < b) { return None; }
    let gap = (a-l).min(r-u)-margin;
    (gap>0.).then_some(gap)
}

fn horizontal_edge(path: Node<'_, '_>) -> Option<[f64;3]> {
    let (start,end) = path.attribute("d")?.strip_prefix('M')?.split_once('L')?;
    let (x,y) = start.split_once(',')?;
    let (right,other_y) = end.split_once(',')?;
    let [x,y,right,other_y] = [x,y,right,other_y].map(|v| v.parse::<f64>().unwrap_or(f64::NAN));
    (x.is_finite() && right.is_finite() && y.is_finite() && y == other_y && x < right).then_some([x,y,right])
}

pub(super) fn inventory<'doc,'xml>(doc: &'doc Document<'xml>, model: &FlowchartModel,
    captured: &[CapturedPaintReceipt], frames: &[CapturedFrame], occurrences: &HashMap<usize,usize>,
    prepared: &InlineMathReceipts, view_box: [f64;4], control: &OperationControl)
    -> Result<Option<InlineMathFlowSelection>, Failure> {
    checkpoint(control)?;
    let proof = (|| {
        let receipts = prepared.entries.as_ref()?.as_slice();
        let count = model.nodes.len();
        if !(2..=8).contains(&count) || model.direction.as_deref() != Some("LR") || model.edges.len()+1 != count
            || !model.subgraphs.is_empty() || !model.class_defs.is_empty()
            || model.edge_defaults.as_ref().is_some_and(|d| !d.style.is_empty() || d.interpolate.is_some())
            || receipts.is_empty() || captured.is_empty() || captured.len() != frames.len() || frames.len() != occurrences.len() { return None; }
        let nodes = projected_label_nodes(doc,"flowchart",4194,STYLESHEET)?;
        let root = doc.root_element();
        let defs = root.first_element_child()?;
        if !defs.has_tag_name("defs") || defs.attributes().len() != 0 { return None; }
        let (edges,captions) = flow_layers(nodes,Some(defs))?;
        let coordinates = ProjectedCoordinates::new(view_box)?;
        Some((receipts,nodes,defs,edges,captions,coordinates))
    })();
    let Some((receipts,nodes,defs,edges,captions,coordinates)) = proof else { return Ok(None) };
    let Some(index) = ProjectedFrameIndex::new(doc,frames,control)? else { return Ok(None) };
    let context = Scene { captured, frames, occurrences, receipts, nodes, defs, edges, captions, coordinates, view_box, index };
    let Some((rows,clips,layers,edge_gap)) = context.join(model) else { return Ok(None) };
    let Some(mut viewport) = label_viewport_proof(&layers,rows.len(),view_box,control)? else { return Ok(None) };
    viewport.min_vector_gap = viewport.min_vector_gap.min(edge_gap);
    Ok(Some(InlineMathFlowSelection { view_box,viewport,rows,clips,plain_count:captured.len() }))
}

struct Scene<'work,'doc,'xml> {
    captured: &'work [CapturedPaintReceipt], frames: &'work [CapturedFrame], occurrences: &'work HashMap<usize,usize>,
    receipts: &'work [InlineMathReceipt], nodes: Node<'doc,'xml>, defs: Node<'doc,'xml>, edges: Node<'doc,'xml>,
    captions: Node<'doc,'xml>, coordinates: ProjectedCoordinates, view_box: [f64;4], index: ProjectedFrameIndex<'work,'doc,'xml>,
}

impl<'doc> Scene<'_,'doc,'_> {
    fn join(self, model: &FlowchartModel) -> Option<(Vec<InlineMathRow>,Vec<InlineMathClip>,Vec<LabelPaintLayer<'doc>>,f64)> {
        let mut used = HashSet::new();
        let model_nodes: HashMap<_,_> = model.nodes.iter().enumerate().map(|(i,n)| (n.id.as_str(),(i,n))).collect();
        let mut paths = HashMap::new();
        let mut edge_paint = Vec::new();
        for path in self.edges.children().filter(Node::is_element) {
            let id = path.attribute("data-id")?;
            let [x,y,end] = horizontal_edge(path)?;
            if !self.coordinates.contains(x,y) || !self.coordinates.contains(end,y)
                || paths.insert(id,path).is_some() { return None; }
            edge_paint.push((id,[x-2.,y-9.,end+2.,y+9.]));
            if edge_paint.len() > model.edges.len() { return None; }
        }
        let mut captions = HashMap::new();
        for outer in self.captions.children().filter(Node::is_element) {
            let label = only_child(outer,"g")?;
            if !outer.has_tag_name("g") || outer.attributes().len() != 2 || outer.attribute("class") != Some("edgeLabel")
                || label.attributes().len() != 3 || label.attribute("class") != Some("label")
                || captions.insert(label.attribute("data-id")?,(outer,label)).is_some() { return None; }
        }
        let mut edge_map = HashMap::new();
        for (i, edge) in model.edges.iter().enumerate() {
            if !edge.classes.is_empty() || !edge.style.is_empty() || edge.animate == Some(true)
                || edge.stroke_kind != FlowEdgeStroke::Normal || edge.visibility != FlowEdgeVisibility::Visible
                || edge.start_marker != FlowEdgeMarker::None || edge.end_marker != FlowEdgeMarker::Point
                || edge_map.insert((edge.from.as_str(),edge.to.as_str()),(i,edge)).is_some() { return None; }
        }
        let mut nodes = HashSet::new();
        let mut layers = Vec::new();
        let mut caption_layers = Vec::new();
        let mut clips = Vec::new();
        let mut rows = Vec::new();
        let mut previous = None;
        let mut painted = self.frames.iter().enumerate();
        let mut right = f64::NEG_INFINITY;
        let mut edge_gap = f64::INFINITY;
        let margin = self.view_box[2].max(self.view_box[3])/16_384.;
        for owner in self.nodes.children().filter(Node::is_element) {
            let (id,label,shell) = plain_node(owner,self.coordinates)?;
            let (ordinal,node) = model_nodes.get(id)?;
            if !nodes.insert(id) || node.is_subgraph_anchor() || node.icon.is_some() || node.img.is_some()
                || !node.classes.is_empty() || !node.styles.is_empty() { return None; }
            if let Some(prior) = previous {
                let (i,edge) = edge_map.remove(&(prior,id))?;
                let path = paths.remove(edge.id.as_str())?;
                if edge.label.as_ref().is_some_and(|v| !v.is_empty()) {
                    let (outer,caption) = captions.remove(edge.id.as_str())?;
                    let [x,y] = self.coordinates.translation(outer.attribute("transform")?)?;
                    let [dx,dy] = self.coordinates.translation(caption.attribute("transform")?)?;
                    let f = formula(caption,self.defs,&format!("flowchart/edge-label/{i}"),[x+dx,y+dy],
                        self.view_box,self.coordinates,self.receipts,&mut used)?;
                    if f.paint.bounds?[0] <= right+margin { return None; }
                    right = f.paint.bounds?[2];
                    edge_gap = edge_gap.min(edge_clearance(path,self.defs,&f,self.view_box,&mut used)?);
                    for (_,bounds) in edge_paint.iter().filter(|(id,_)| *id != edge.id.as_str()) {
                        edge_gap = edge_gap.min(super::class_vector_gap(f.paint.bounds?,*bounds)? - margin);
                    }
                    rows.push(InlineMathRow::Formula(f.row)); clips.push(f.clip); caption_layers.push(f.paint);
                } else if !plain_edge(path,false) { return None; }
            }
            let (paint,row) = if label.first_element_child()?.attribute(OCCURRENCE).is_some() {
                let [x,y] = self.coordinates.translation(owner.attribute("transform")?)?;
                let [dx,dy] = self.coordinates.translation(label.attribute("transform")?)?;
                let f = formula(label,self.defs,&format!("flowchart/node-label/{ordinal}"),[x+dx,y+dy],
                    self.view_box,self.coordinates,self.receipts,&mut used)?;
                let [l,t,r,b] = shell.bounds?;
                if !contained([l+4.,t+4.,r-4.,b-4.],f.paint.bounds?,margin) { return None; }
                clips.push(f.clip);
                (f.paint,InlineMathRow::Formula(f.row))
            } else {
                let (order,frame) = painted.next()?;
                let expected = node.label.as_deref().unwrap_or(id);
                if expected.contains(['\r','\n']) { return None; }
                let (paint,_,_) = label_layer(label,frame,&self.index,self.captured,self.occurrences,expected,self.view_box,self.coordinates)?;
                (paint,InlineMathRow::Plain(order,expected.into()))
            };
            if paint.bounds?[0] <= right+margin { return None; }
            right = paint.bounds?[2];
            rows.push(row); layers.extend([shell,paint]);
            previous = Some(id);
        }
        if nodes.len() != model_nodes.len() || !edge_map.is_empty() || !paths.is_empty() || !captions.is_empty()
            || painted.next().is_some() || clips.len() != self.receipts.len()
            || self.defs.children().filter(Node::is_element).count() != used.len() { return None; }
        // Captions render as a layer before every node shell. The qualified
        // reading-order envelopes are disjoint, so inversions do not change hit order.
        caption_layers.extend(layers);
        (edge_gap > 0.).then_some((rows,clips,caption_layers,edge_gap))
    }
}

#[cfg(test)]
#[test]
fn only_generated_axis_aligned_clip_subpaths_are_admitted() {
    assert_eq!(emitted_rect("M4 5H10V11H4Z"),Some([4.,5.,10.,11.]));
    assert!(emitted_rect("M4 5H10V11H5Z").is_none());
    assert!(emitted_rect("M4 5H10VNaNH4Z").is_none());
    assert!(emitted_rect("M4 5H10V11H4Z M7 8H9V10H7Z").is_none());
}
