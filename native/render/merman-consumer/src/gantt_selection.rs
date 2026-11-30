//! Stock Gantt inventory, from the actual row paint and generated tick occurrences.
use super::{CapturedFrame, CapturedPaintReceipt, Document, Failure, HashMap, HashSet, Node,
    OperationControl, ProjectedCoordinates, checkpoint, class_vector_gap, projected_label_root};
use merman::model::families::gantt::GanttDiagramRenderModel;

pub(super) const MAX_LABELS: usize = 128;
const SVG: &str = "http://www.w3.org/2000/svg";
const CSS: [u8; 32] = [
    0x6b,0x1c,0x59,0xa4,0xe6,0x4c,0xc0,0xf6,0x01,0x1f,0xfd,0xc0,0x04,0x2e,0xa7,0x7b,
    0xa2,0x88,0x80,0x25,0x8f,0x8c,0x5d,0x3c,0xb7,0x2a,0x5c,0x14,0x00,0x14,0x4c,0x2d,
];
const LABEL_STYLE: &str = "opacity:1!important;display:inline!important;visibility:inherit!important;clip-path:none!important;mask:none!important;filter:none!important;overflow:visible!important;transform:none!important;transform-origin:0 0!important;fill-opacity:1!important;";
type Bounds = [f64; 4];

#[derive(Clone, Copy)]
struct Label { order: usize, ink: Bounds }

fn element(node: Node<'_, '_>, tag: &str, attrs: &[&str]) -> bool {
    node.tag_name().namespace() == Some(SVG) && node.has_tag_name(tag)
        && node.attributes().len() == attrs.len()
        && node.attributes().all(|a| a.namespace().is_none() && attrs.contains(&a.name()))
}

fn children<'doc,'xml>(node: Node<'doc,'xml>, limit: usize) -> Option<Vec<Node<'doc,'xml>>> {
    let children: Vec<_> = node.children().filter(Node::is_element).take(limit+1).collect();
    (children.len() <= limit).then_some(children)
}

fn sole_child<'doc,'xml>(node: Node<'doc,'xml>) -> Option<Node<'doc,'xml>> {
    let child = node.first_element_child()?;
    child.next_sibling_element().is_none().then_some(child)
}

fn finite(value: &str) -> Option<f64> { value.parse::<f64>().ok().filter(|n| n.is_finite()) }

fn measured_attr(node: Node<'_, '_>, name: &str) -> Option<f64> { finite(node.attribute(name)?) }

fn inside(outer: Bounds, inner: Bounds) -> f64 {
    (inner[0]-outer[0]).min(inner[1]-outer[1]).min(outer[2]-inner[2]).min(outer[3]-inner[3])
}

fn expand([l,t,r,b]: Bounds, amount: f64) -> Bounds { [l-amount,t-amount,r+amount,b+amount] }

fn rectangle(rect: Node<'_, '_>, coords: ProjectedCoordinates) -> Option<Bounds> {
    let [x,y,w,h] = ["x","y","width","height"].map(|key| measured_attr(rect,key));
    let (x,y,w,h) = (x?,y?,w?,h?);
    (rect.first_element_child().is_none() && w>0. && h>0.
        && coords.contains(x,y) && coords.contains(x+w,y+h)).then_some([x,y,x+w,y+h])
}

fn section_slot(class: &str, prefix: &str) -> Option<usize> {
    let slot = class.strip_prefix(prefix)?.parse::<usize>().ok()?;
    (slot < 4).then_some(slot)
}

// Matches the default SVG text lowerer: only ASCII space/CR/LF/TAB collapse.
// A Unicode trim would drop authored NBSP and change the receipt's logical text.
fn displayed_text(text: &str) -> String {
    text.split([' ', '\r', '\n', '\t']).filter(|word| !word.is_empty()).collect::<Vec<_>>().join(" ")
}

fn axis_paint(domain: Node<'_, '_>, [dx,dy]: [f64;2], coords: ProjectedCoordinates) -> Option<[Bounds; 3]> {
    if !element(domain,"path",&["class","stroke","d"]) || domain.attribute("class") != Some("domain")
        || domain.attribute("stroke") != Some("currentColor") || domain.first_element_child().is_some() { return None; }
    let (start,d) = domain.attribute("d")?.strip_prefix('M')?.split_once('V')?;
    let (x,y) = start.split_once(',')?;
    let (baseline,d) = d.split_once('H')?;
    let (end,other_y) = d.split_once('V')?;
    let (l,t,r,b) = (dx+finite(x)?,dy+finite(y)?,dx+finite(end)?,dy+finite(baseline)?);
    if y!=other_y || l>=r || t>=b || !coords.contains(l,t) || !coords.contains(r,b) { return None; }
    // CSS stroke width zero can become a device hairline. Small nonempty vector
    // bounds feed the fitted >2-device-pixel guard, which covers that hairline.
    Some([[l,t,l,b],[l,b,r,b],[r,t,r,b]].map(|shape| expand(shape,0.001)))
}

fn today_paint(line: Node<'_, '_>, canvas: Bounds, coords: ProjectedCoordinates) -> Option<Option<Bounds>> {
    if !element(line,"line",&["x1","x2","y1","y2","class"]) || line.attribute("class")!=Some("today")
        || line.first_element_child().is_some() { return None; }
    let x = measured_attr(line,"x1")?;
    let [top,bottom] = [measured_attr(line,"y1")?,measured_attr(line,"y2")?];
    if x!=measured_attr(line,"x2")? || top>=bottom || !coords.contains(0.,top) || !coords.contains(0.,bottom) { return None; }
    let parsed = f64::from(x as f32);
    if !parsed.is_finite() || x.abs()>16_777_216. || x!=parsed { return None; }
    // Time-scale extrapolation can place the stock finite vertical line far
    // outside the viewBox. Certify it before the ordinary coordinate budget.
    if x.max(parsed)+1. < canvas[0] || x.min(parsed)-1. > canvas[2] { return Some(None); }
    coords.contains(x,top).then_some(Some(expand([x,top,x,bottom],1.)))
}

struct Captures<'a> {
    frames: &'a [CapturedFrame], indices: HashMap<usize,usize>,
    receipts: &'a [CapturedPaintReceipt], occurrences: &'a HashMap<usize,usize>,
    visible: &'a HashMap<usize,String>, certified: Vec<CapturedFrame>, coords: ProjectedCoordinates,
}

impl Captures<'_> {
    fn bind(&mut self, wrapper: Node<'_, '_>, expected: Option<&str>, fill: &str,
        [dx,dy]: [f64;2], stock_tick: bool) -> Option<Label> {
        if wrapper.attribute("style") != Some(LABEL_STYLE) { return None; }
        let glyphs = sole_child(wrapper)?;
        if !element(glyphs,"g",&["data-merman-prepared-paint","style"])
            || glyphs.first_element_child().is_none()
            || !glyphs.children().filter(Node::is_element).all(|p| p.tag_name().namespace()==Some(SVG) && p.attribute("fill")==Some(fill)) { return None; }
        let offset = glyphs.range().start;
        let matrix = [1.,0.,0.,1.,dx,dy];
        let existing = self.indices.get(&offset).map(|&i| self.frames[i]);
        if !self.visible.contains_key(&offset) || self.certified.last().is_some_and(|f| f.group_offset>=offset) { return None; }
        // The shared frame gate is conservative about any matched CSS opacity.
        // The known stock direct tick has only its pinned 0.8 group opacity and
        // two verified translations. No change to generic selection admission.
        let frame = match existing {
            Some(frame) if frame.occurrence_offset==offset && frame.matrix==matrix => frame,
            None if stock_tick => CapturedFrame { group_offset:offset,occurrence_offset:offset,matrix },
            _ => return None,
        };
        let receipt = self.receipts.get(*self.occurrences.get(&offset)?)?;
        let text = &receipt.paint.logical_text;
        if text.is_empty() || text.contains(['\r','\n']) || expected.is_some_and(|value| displayed_text(value)!=*text)
            || !self.coords.contains(receipt.left,receipt.baseline)
            || receipt.paint.glyphs.iter().any(|g| !(1e-7..=16.).contains(&g.scale) || !self.coords.contains(g.x,g.y))
            || !receipt.paint.every_positioned_point(|x,y| self.coords.contains(x,y)) { return None; }
        let (x,y) = (dx+receipt.left,dy+receipt.baseline);
        let ink = [x+receipt.paint.ink_left,y+receipt.paint.ink_top,x+receipt.paint.ink_right,y+receipt.paint.ink_bottom];
        if ink[0]>=ink[2] || ink[1]>=ink[3] || !self.coords.contains(ink[0],ink[1]) || !self.coords.contains(ink[2],ink[3]) { return None; }
        let order = self.certified.len();
        self.certified.push(frame);
        Some(Label { order,ink })
    }
}

pub(super) fn inventory(doc: &Document<'_>, model: &GanttDiagramRenderModel,
    receipts: &[CapturedPaintReceipt], frames: &[CapturedFrame], occurrences: &HashMap<usize,usize>,
    visible: &HashMap<usize,String>, view: Bounds, control: &OperationControl)
    -> Result<Option<(Vec<usize>,f64,Vec<CapturedFrame>)>, Failure> {
    checkpoint(control)?;
    let proved = prove(doc,model,receipts,frames,occurrences,visible,view,control);
    checkpoint(control)?;
    Ok(proved)
}

fn prove(doc: &Document<'_>, model: &GanttDiagramRenderModel,
    receipts: &[CapturedPaintReceipt], frames: &[CapturedFrame], occurrences: &HashMap<usize,usize>,
    visible: &HashMap<usize,String>, view: Bounds, control: &OperationControl)
    -> Option<(Vec<usize>,f64,Vec<CapturedFrame>)> {
    let n = model.tasks.len();
    let count = receipts.len();
    if !(1..=MAX_LABELS).contains(&count) || occurrences.len()!=count || visible.len()!=count
        || n==0 || n>count || model.sections.is_empty() || model.sections.len()>n
        || model.top_axis || model.display_mode=="compact" || !model.excludes.is_empty()
        || !model.links.is_empty() || !model.click_events.is_empty() || !matches!(model.today_marker.trim(),""|"off") { return None; }
    let root = projected_label_root(doc,None,5317,CSS)?;
    if root.tag_name().namespace()!=Some(SVG) || root.attribute("aria-roledescription")!=Some("gantt") { return None; }
    let coords = ProjectedCoordinates::new(view)?;
    let [x,y,w,h] = view;
    let canvas = [x,y,x+w,y+h];
    let indices: HashMap<_,_> = frames.iter().enumerate().map(|(i,f)| (f.group_offset,i)).collect();
    if indices.len()!=frames.len() { return None; }
    let mut captures = Captures { frames,indices,receipts,occurrences,visible,certified:Vec::with_capacity(count),coords };
    let body = children(root,8)?;
    let [style,empty,grid,backgrounds,task_layer,section_layer,tail @ ..] = body.as_slice() else { return None };
    if !element(*style,"style",&[]) || !element(*empty,"g",&[]) || empty.first_element_child().is_some()
        || [backgrounds,task_layer,section_layer].iter().any(|node| !element(**node,"g",&[])) { return None; }
    let mut fixed_paint = Vec::new();
    let title = match tail {
        [title] if model.today_marker.trim()=="off" => *title,
        [today,title] if model.today_marker.trim().is_empty() && element(*today,"g",&["class"])
            && today.attribute("class")==Some("today") => {
            if let Some(bounds) = today_paint(sole_child(*today)?,canvas,coords)? { fixed_paint.push(bounds); }
            *title
        }
        _ => return None,
    };
    let today_count = fixed_paint.len();
    let ticks = bottom_ticks(*grid, &mut captures, &mut fixed_paint, control)?;
    let row_nodes = children(*backgrounds,n)?;
    let task_nodes = children(*task_layer,2*n)?;
    let section_nodes = children(*section_layer,model.sections.len())?;
    if row_nodes.len()!=n || task_nodes.len()!=2*n || section_nodes.len()!=model.sections.len() { return None; }
    let mut bands = Vec::new();
    for node in row_nodes {
        if !element(node,"rect",&["class","x","y","width","height"]) { return None; }
        bands.push((rectangle(node,coords)?,section_slot(node.attribute("class")?,"section section")?));
    }
    bands.sort_by(|a,b| a.0[1].total_cmp(&b.0[1]));
    if bands.windows(2).any(|pair| pair[0].0[3]>pair[1].0[1]) { return None; }
    let mut typed = HashMap::new();
    let mut indices = HashMap::new();
    for task in &model.tasks {
        control.checkpoint().ok()?;
        if task.active || task.done || task.crit || task.vert || task.milestone || !task.classes.is_empty()
            || task.task_type != task.section || !model.sections.contains(&task.section)
            || typed.insert(task.id.as_str(),task).is_some() { return None; }
        let index = indices.len();
        indices.entry(task.section.as_str()).or_insert(index);
    }
    if indices.len()!=model.sections.len() { return None; }
    let mut bars = HashMap::new();
    let mut ids = HashSet::new();
    for &node in &task_nodes[..n] {
        if !element(node,"rect",&["id","class","x","y","width","height","rx","ry","transform-origin"]) { return None; }
        let full_id = node.attribute("id")?;
        if !ids.insert(full_id) { return None; }
        let id = full_id.strip_prefix("merman-")?;
        let task = typed.get(id)?;
        if section_slot(node.attribute("class")?,"task task")? != indices[task.section.as_str()]%4 { return None; }
        let bounds = rectangle(node,coords)?;
        let radius = measured_attr(node,"rx")?;
        if measured_attr(node,"ry")? != radius || radius<0. || 2.*radius>(bounds[2]-bounds[0]).min(bounds[3]-bounds[1])
            || bars.insert(id,(bounds,radius)).is_some() { return None; }
    }
    let mut tasks = Vec::new();
    let mut min_gap = f64::INFINITY;
    for &label in &task_nodes[n..] {
        control.checkpoint().ok()?;
        if !element(label,"g",&["id","class","x","y","font-size","style"]) || label.attribute("font-size")!=Some("11") { return None; }
        let full_id = label.attribute("id")?;
        if !ids.insert(full_id) { return None; }
        let id = full_id.strip_prefix("merman-")?.strip_suffix("-text")?;
        let task = typed.remove(id)?;
        let slot = indices[task.section.as_str()]%4;
        let width = label.attribute("class")?.strip_prefix(&format!("taskText taskText{slot} width-"))?;
        if finite(width)?<=0. { return None; }
        let (bar,radius) = *bars.get(id)?;
        let fill = sole_child(label)?.first_element_child()?.attribute("fill")?;
        if !matches!(fill, "white" | "#202020") { return None; }
        let label = captures.bind(label,Some(&task.task),fill,[0.,0.],false)?;
        let [l,t,r,b] = bar;
        // For dark ink, prove the solid stock backdrop inside its own earlier
        // 2-unit rounded stroke. Later paint and clip gaps keep the same guard.
        if fill == "#202020"
            && inside([l+radius+1.,t+1.,r-radius-1.,b-1.],label.ink) <= w.max(h)/16_384. {
            return None;
        }
        min_gap = min_gap.min(inside([l+radius,t,r-radius,b],label.ink));
        for (&other,(paint,_)) in &bars {
            if other!=id { min_gap = min_gap.min(class_vector_gap(label.ink,expand(*paint,1.))?); }
        }
        let &(band,section) = bands.iter().find(|(band,_)| inside(*band,bar)>=0.)?;
        if section!=slot { return None; }
        tasks.push((task.order,task.section.as_str(),band,label));
    }
    tasks.sort_by_key(|task| task.0);
    if !typed.is_empty() || tasks.windows(2).any(|pair| pair[0].0>=pair[1].0 || pair[0].2[3]>pair[1].2[1]) { return None; }
    let mut sections = HashMap::new();
    for &label in &section_nodes {
        if !element(label,"g",&["class","x","y","dy","font-size","style"])
            || label.attribute("dy")!=Some("0em") || label.attribute("font-size")!=Some("11")
            || label.attribute("style")!=Some(LABEL_STYLE) { return None; }
        let slot = section_slot(label.attribute("class")?,"sectionTitle sectionTitle")?;
        let line = sole_child(label)?;
        if !element(line,"g",&["alignment-baseline","x","style"]) || line.attribute("alignment-baseline")!=Some("central") { return None; }
        let row = captures.bind(line,None,"#333",[0.,0.],false)?;
        let text = &receipts[*occurrences.get(&captures.certified[row.order].group_offset)?].paint.logical_text;
        let mut owners = model.sections.iter().filter(|name| indices[name.as_str()]%4==slot && displayed_text(name)==*text);
        let name = owners.next()?.as_str();
        if owners.next().is_some() || sections.insert(name,row).is_some() { return None; }
    }
    if !element(title,"g",&["class","x","y","style"]) || title.attribute("class")!=Some("titleText") { return None; }
    let heading = captures.bind(title,Some(model.title.as_deref()?),"#333",[0.,0.],false)?;
    let mut reading = vec![heading];
    let first_band = tasks.first()?.2;
    min_gap = min_gap.min(first_band[1]-heading.ink[3]);
    for (i,(_,name,band,label)) in tasks.iter().enumerate() {
        if i==0 || tasks[i-1].1!=*name {
            let section = sections.remove(name)?;
            let end = tasks[i..].iter().take_while(|task| task.1==*name).last()?.2[3];
            min_gap = min_gap.min(section.ink[1]-band[1]).min(end-section.ink[3]);
            reading.push(section);
        }
        reading.push(*label);
    }
    if !sections.is_empty() { return None; }
    reading.extend_from_slice(&ticks);
    if reading.len()!=count || captures.certified.len()!=count
        || frames.iter().any(|f| captures.certified.binary_search_by_key(&f.group_offset,|c| c.group_offset).is_err()) { return None; }
    // Grid paint is beneath the opaque task bars. Every other label has a white
    // or pale section backdrop and must be clear of those strokes and all bars.
    // All labels must also clear the later today line and every other ink row.
    for (i,label) in reading.iter().enumerate() {
        control.checkpoint().ok()?;
        let is_task = tasks.iter().any(|task| task.3.order==label.order);
        let known = if is_task { &fixed_paint[..today_count] } else { fixed_paint.as_slice() };
        min_gap = min_gap.min(inside(canvas,label.ink));
        for &paint in known { min_gap = min_gap.min(class_vector_gap(label.ink,paint)?); }
        if !is_task {
            for (bar,_) in bars.values() { min_gap = min_gap.min(class_vector_gap(label.ink,expand(*bar,1.))?); }
        }
        // The pinned 0.8 tick-group opacity applies to its line and glyphs.
        // The line clears the glyphs and later row/bar paint cannot cover them.
        // On opaque white, #333 composites to approximately #5c5c5c, so even
        // color-channel rounding cannot collapse the text into its backdrop.
        if ticks.iter().any(|tick| tick.order==label.order) {
            for &(band,_) in &bands { min_gap = min_gap.min(class_vector_gap(label.ink,band)?); }
        }
        for other in &reading[i+1..] { min_gap = min_gap.min(class_vector_gap(label.ink,other.ink)?); }
    }
    let gap = min_gap-w.max(h)/16_384.;
    (gap.is_finite() && gap>0.).then(|| (reading.into_iter().map(|label| label.order).collect(),gap,captures.certified))
}

fn bottom_ticks(grid: Node<'_, '_>, captures: &mut Captures<'_>, paint: &mut Vec<Bounds>,
    control: &OperationControl) -> Option<Vec<Label>> {
    if !element(grid,"g",&["class","transform","fill","font-size","font-family","text-anchor"])
        || grid.attribute("class")!=Some("grid") || grid.attribute("fill")!=Some("none")
        || grid.attribute("font-size")!=Some("10") || grid.attribute("font-family")!=Some("sans-serif")
        || grid.attribute("text-anchor")!=Some("middle") { return None; }
    let [dx,dy] = captures.coords.translation(grid.attribute("transform")?)?;
    let parts = children(grid,MAX_LABELS+1)?;
    let [domain,ticks @ ..] = parts.as_slice() else { return None };
    if ticks.is_empty() { return None; }
    paint.extend(axis_paint(*domain,[dx,dy],captures.coords)?);
    let mut labels = Vec::new();
    let mut right = f64::NEG_INFINITY;
    for &tick in ticks {
        control.checkpoint().ok()?;
        if !element(tick,"g",&["class","opacity","transform"]) || tick.attribute("class")!=Some("tick")
            || tick.attribute("opacity")!=Some("1") { return None; }
        let [x,y] = captures.coords.translation(tick.attribute("transform")?)?;
        let parts = children(tick,2)?;
        let [line,label] = parts.as_slice() else { return None };
        if y!=0. || !element(*line,"line",&["stroke","y2"]) || line.attribute("stroke")!=Some("currentColor")
            || line.first_element_child().is_some()
            || !element(*label,"g",&["fill","y","dy","stroke","font-size","style"])
            || label.attribute("fill")!=Some("#000") || label.attribute("stroke")!=Some("none")
            || label.attribute("dy")!=Some("1em") || label.attribute("font-size")!=Some("10") { return None; }
        let [x,top] = [dx+x,dy+measured_attr(*line,"y2")?];
        if top>=dy || !captures.coords.contains(x,top) || !captures.coords.contains(x,dy) { return None; }
        paint.push(expand([x,top,x,dy],0.5));
        let row = captures.bind(*label,None,"#333",[x,dy],true)?;
        if row.ink[0]<=right || row.ink[1]<=dy { return None; }
        right = row.ink[2];
        labels.push(row);
    }
    Some(labels)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uses_the_svg_lowerers_whitespace_not_unicode_trim() {
        assert_eq!(displayed_text(" Task1 \r\n\t"),"Task1");
        assert_eq!(displayed_text("\u{a0}  Task  1\u{a0}"),"\u{a0} Task 1\u{a0}");
    }

    #[test]
    fn only_owned_finite_today_stroke_can_be_classified_outside() {
        let bounds = [0.,0.,800.,124.];
        let coords = ProjectedCoordinates::new(bounds).unwrap();
        let line = |x: &str, y: &str, style: &str| {
            let svg = format!(r#"<line xmlns="{SVG}" class="today" x1="{x}" x2="{x}" y1="25" y2="{y}" {style}/>"#);
            let doc = Document::parse(&svg).unwrap();
            today_paint(doc.root_element(),bounds,coords)
        };
        assert_eq!(line("-12819875","99",""),Some(None));
        assert_eq!(line("400","99",""),Some(Some([399.,24.,401.,100.])));
        assert_eq!(line("NaN","99",""),None);
        assert_eq!(line("-12819875","99","style='filter:none'"),None);
    }
}
