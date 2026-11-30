use super::*;
use std::collections::{BTreeMap, BTreeSet};
use merman::model::presentation::PalettePaintAuthority;
use sha2::{Digest, Sha256};

/// Only the unstyled two-level model has one visible section under every leaf.
/// Source ownership survives a declaration whose value equals the generated RGB.
pub(super) fn stock_counts(prepared: &merman::PreparedSource, control: &OperationControl)
    -> Result<Option<(usize, usize)>, Failure>
{
    let Some(model) = prepared.treemap_model() else { return Ok(None) };
    let config = &prepared.metadata().effective_config;
    if config.palette_paint_authority() != PalettePaintAuthority::PropertyInputs
        || !config.get_str("theme").is_none_or(|name| name == "default")
        || config.has_theme_variable_overrides_except_site_font()
        || ["themeCSS", "look", "darkMode", "treemap"].iter().any(|p| config.config_path_overrides_typed_default(p))
        || !model.classes.is_empty() || model.root.class_selector.is_some() || model.visuals.root_styles.is_some()
        || !model.visuals.node_styles.is_empty() || model.title.is_some()
    { return Ok(None) }
    let Some(sections) = &model.root.children else { return Ok(None) };
    let mut leaves = 0;
    for &id in sections {
        checkpoint(control)?;
        let Some(section) = model.nodes.get(id) else { return Ok(None) };
        let Some(children) = &section.children else { return Ok(None) };
        if children.is_empty() || section.class_selector.is_some() { return Ok(None) }
        for &child in children {
            checkpoint(control)?;
            let Some(leaf) = model.nodes.get(child) else { return Ok(None) };
            if leaf.children.is_some() || leaf.class_selector.is_some()
                || !leaf.value.as_ref().and_then(|v| v.as_value().as_f64()).is_some_and(|n| n > 0.0 && n.is_finite())
            { return Ok(None) }
            leaves += 1;
        }
    }
    Ok((leaves > 0 && sections.len() + leaves == model.nodes.len()).then_some((sections.len(), leaves)))
}

const SVG: &str = "http://www.w3.org/2000/svg";
fn is(n: Node<'_, '_>, tag: &str) -> bool { n.has_tag_name((SVG,tag)) }
fn classes(n: Node<'_, '_>, name: &str) -> bool { n.attribute("class") == Some(name) }

#[derive(Clone, Copy)]
struct Body<'a> { x: f64, y: f64, width: f64, height: f64, fill: &'a str }

/// Final paint extents in half layout units. The stock squarifier rounds all four sides.
/// Inserting events as the DOM is visited makes both ordering and validation interruptible.
type SiblingEvents = BTreeSet<(i32, bool, i32, i32)>;

fn disjoint(events: &SiblingEvents, control: &OperationControl) -> Result<bool, Failure> {
    let mut active = BTreeMap::new();
    for &(_, end, top, bottom) in events {
        checkpoint(control)?;
        if end {
            if active.remove(&top) != Some(bottom) {return Ok(false)}
        } else {
            // Starts precede ends at the same x. Two closed paint envelopes may not touch.
            if active.range(..=top).next_back().is_some_and(|(_, &end)| end >= top)
                || active.range(top..).next().is_some_and(|(&start, _)| start <= bottom) {return Ok(false)}
            active.insert(top,bottom);
        }
    }
    Ok(active.is_empty())
}

impl<'a> Body<'a> {
    fn add_bounds(self, events: &mut SiblingEvents, stroke_width: i32) -> bool {
        let sides = [self.x,self.y,self.x+self.width,self.y+self.height];
        if sides.iter().any(|n| n.fract() != 0.) {return false}
        // Body::read validated the coordinates within 16 * 1,048,576 layout units.
        let [l,t,r,b] = sides.map(|n| (n as i32)*2);
        let top=t-stroke_width;
        let bottom=b+stroke_width;
        events.insert((l-stroke_width,false,top,bottom)) && events.insert((r+stroke_width,true,top,bottom))
    }
    fn read(group: Node<'a, '_>, rect: Node<'a, '_>, coords: ProjectedCoordinates) -> Option<Self> {
        if !is(group, "g") || group.attributes().len() != 2 || !is(rect,"rect") || rect.first_element_child().is_some() {return None}
        let [x,y] = coords.translation(group.attribute("transform")?)?;
        let width = rect.attribute("width")?.parse().ok()?;
        let height = rect.attribute("height")?.parse().ok()?;
        if !(width > 3.0 && height > 3.0 && coords.contains(x+width, y+height)) {return None}
        Some(Self { x, y, width, height, fill: rect.attribute("fill")? })
    }
    fn inside_section(self, section: Self) -> bool {
        // The painter uses a 25-unit header, a 2-unit section stroke and a 3-unit leaf stroke.
        self.x >= section.x + 3. && self.y >= section.y + 28.
            && self.x+self.width <= section.x+section.width-3. && self.y+self.height <= section.y+section.height-3.
    }
}

/// The matched captured paths already include their final local glyph translations.
/// A clip may shrink ink. Decline any label that could paint over the adjoining body.
fn stock_label_style(row: Node<'_, '_>, clip_id: &str) -> bool {
    if row.attributes().any(|a| a.namespace().is_some() || !matches!(a.name(),
        "class"|"style"|"clip-path"|"x"|"y"|"dominant-baseline"|"font-weight"|"font-style"|"text-anchor")) {return false}
    // Compare the one local URL as a complete token before matching it in the inline declarations.
    let clip=match row.attribute("clip-path") {
        Some(value) if value.strip_prefix("url(#").and_then(|s|s.strip_suffix(')'))==Some(clip_id) => value,
        None => "none",
        _ => return false,
    };
    let Some(style) = row.attribute("style").and_then(|s|s.strip_prefix("opacity:1!important;display:")) else { return false };
    let Some((display,rest)) = style.split_once("!important;visibility:inherit!important;clip-path:") else {return false};
    let Some(overflow) = rest.strip_prefix(clip)
        .and_then(|s|s.strip_prefix("!important;mask:none!important;filter:none!important;overflow:"))
        .and_then(|s|s.strip_suffix("!important;transform:none!important;transform-origin:0 0!important;fill-opacity:1!important;"))
        else {return false};
    matches!(display,"none"|"inline") && matches!(overflow,"visible"|"hidden")
}

fn inside_label(row: Node<'_, '_>, name: &str, clip_id: &str, width: f64, height: f64, inset: f64,
    receipts: &[CapturedPaintReceipt], matches: &HashMap<usize,usize>) -> bool {
    if !is(row,"g") || !classes(row,name) || row.has_attribute("transform")
        || !stock_label_style(row,clip_id) {return false}
    row.children().filter(Node::is_element).all(|group| {
        if !is(group,"g") || !group.has_attribute("data-merman-prepared-paint") {return false}
        if group.first_element_child().is_none() {return true}
        let Some(receipt) = matches.get(&group.range().start).and_then(|i| receipts.get(*i)) else {return false};
        let p = &receipt.paint;
        receipt.left+p.ink_left >= inset && receipt.left+p.ink_right <= width-inset
            && receipt.baseline+p.ink_top >= inset && receipt.baseline+p.ink_bottom <= height-inset
    })
}

fn stock_clip(n: Node<'_, '_>, id: &str) -> bool {
    if !is(n,"clipPath") || n.attributes().len()!=1 || n.attribute("id")!=Some(id) {return false}
    let mut nodes=n.children().filter(Node::is_element);
    let (Some(rect),None)=(nodes.next(),nodes.next()) else {return false};
    is(rect,"rect") && rect.attributes().len()==2 && rect.first_element_child().is_none()
        && ["width","height"].iter().all(|&key|rect.attribute(key).and_then(|v|v.parse::<f64>().ok()).is_some_and(|n|n.is_finite() && n>=0.))
}

fn stock_hidden_group(hidden: Node<'_, '_>, coords: ProjectedCoordinates) -> bool {
    if !is(hidden,"g") || !classes(hidden,"treemapSection") || hidden.attributes().len()!=2
        || hidden.attribute("transform").and_then(|s|coords.translation(s))!=Some([0.,0.]) {return false}
    let mut nodes=hidden.children().filter(Node::is_element);
    let (Some(header),Some(clip),Some(rect),Some(label),value,None)=(nodes.next(),nodes.next(),nodes.next(),nodes.next(),nodes.next(),nodes.next()) else {return false};
    let hidden_rect=|n:Node<'_, '_>, class| is(n,"rect") && classes(n,class) && n.first_element_child().is_none() && n.attribute("style")==Some("display:none");
    let hidden_label=|n:Node<'_, '_>, class| is(n,"g") && classes(n,class) && stock_label_style(n,"clip-section-treemap-0")
        && n.attribute("style").is_some_and(|s|s.starts_with("opacity:1!important;display:none!important;"));
    hidden_rect(header,"treemapSectionHeader") && stock_clip(clip,"clip-section-treemap-0") && hidden_rect(rect,"treemapSection section0")
        && hidden_label(label,"treemapSectionLabel") && value.is_none_or(|n|hidden_label(n,"treemapSectionValue"))
}

/// Match the *emitted* order. The squarifier sorts by value, so source ordinals are unsuitable.
/// Sections at depth one are disjoint; the same ordered hierarchy emits all of each section's leaves together.
pub(super) fn qualifies(doc: &Document<'_>, (width,height): (f64,f64), (sections, leaves): (usize,usize), receipts: &[CapturedPaintReceipt],
    matches: &HashMap<usize,usize>, control: &OperationControl) -> Result<bool, Failure> {
    checkpoint(control)?;
    let Some((root, css)) = projected_styled_root_with_id(doc,Some("flowchart"),"treemap") else {return Ok(false)};
    if !is(root,"svg") || root.attribute("aria-roledescription") != Some("treemap") {return Ok(false)}
    let Some(coords) = ProjectedCoordinates::new([0.,0.,width,height]) else {return Ok(false)};
    let mut top = root.children().filter(Node::is_element);
    let (Some(style),Some(empty),Some(container),None) = (top.next(),top.next(),top.next(),top.next()) else {return Ok(false)};
    // The vetted stock stylesheet's .treemapNode.leaf/.section rules do not match these roles.
    // This binds generated CSS independently of the author's typed provenance check.
    const CSS: [u8;32] = [0x75,0x08,0xa0,0x7c,0x60,0x75,0xf6,0xd2,0xac,0x73,0x14,0x8f,0x84,0xc1,0xa5,0x3f,
        0x5d,0x54,0x6d,0xc2,0x7b,0x5c,0x45,0x15,0x27,0xec,0x07,0xd0,0x5c,0xfc,0xef,0x46];
    if !is(style,"style") || css.len()!=2059 || <[u8;32]>::from(Sha256::digest(css.as_bytes()))!=CSS
        || !is(empty,"g") || empty.attributes().len()!=0 || empty.first_element_child().is_some()
        || !is(container,"g") || !classes(container,"treemapContainer") || container.attributes().len()!=2
        || container.attribute("transform").and_then(|s|coords.translation(s))!=Some([0.,0.]) {return Ok(false)}
    body_inventory(container,coords,sections,leaves,receipts,matches,control)
}

fn body_inventory(container: Node<'_, '_>, coords: ProjectedCoordinates, sections: usize, leaves: usize,
    receipts: &[CapturedPaintReceipt], matches: &HashMap<usize,usize>, control: &OperationControl) -> Result<bool,Failure> {
    let mut groups = container.children().filter(Node::is_element);
    let Some(hidden) = groups.next() else {return Ok(false)};
    if !stock_hidden_group(hidden,coords) {return Ok(false)}
    let mut section_bounds=SiblingEvents::new();
    let parents=groups.clone().take(sections);
    let mut children=groups.skip(sections).peekable();
    let mut ordinal=0;
    for (i,parent) in parents.enumerate() {
        checkpoint(control)?;
        let mut nodes=parent.children().filter(Node::is_element);
        let (Some(header),Some(clip),Some(rect),Some(label),value,None)=(nodes.next(),nodes.next(),nodes.next(),nodes.next(),nodes.next(),nodes.next()) else {return Ok(false)};
        let section_clip=format!("clip-section-treemap-{}",i+1);
        let Some(section)=Body::read(parent,rect,coords) else {return Ok(false)};
        if !classes(parent,"treemapSection") || !is(header,"rect") || !classes(header,"treemapSectionHeader")
            || header.attributes().len()!=6 || header.first_element_child().is_some()
            || header.attribute("width")!=rect.attribute("width") || header.attribute("fill-opacity")!=Some("0.6")
            || header.attribute("stroke-width")!=Some("0.6") || header.attribute("height")!=Some("25") || header.attribute("fill")!=Some("none")
            || !stock_clip(clip,&section_clip) || !classes(rect,&format!("treemapSection section{}",i+1)) || rect.attributes().len()!=8
            || !rect.attribute("stroke").is_some_and(|v|v.starts_with("hsl(")) || !section.add_bounds(&mut section_bounds,2)
            || rect.attribute("fill-opacity")!=Some("0.6") || rect.attribute("stroke-width")!=Some("2") || rect.attribute("stroke-opacity")!=Some("0.4")
            || !inside_label(label,"treemapSectionLabel",&section_clip,section.width,25.,0.,receipts,matches)
            || value.is_some_and(|n| !inside_label(n,"treemapSectionValue",&section_clip,section.width,25.,0.,receipts,matches)) {return Ok(false)}
        let first=ordinal;
        let mut leaf_bounds=SiblingEvents::new();
        while let Some(group)=children.peek().copied() {
            checkpoint(control)?;
            let mut nodes=group.children().filter(Node::is_element);
            let (Some(rect),Some(clip),Some(label),value,None)=(nodes.next(),nodes.next(),nodes.next(),nodes.next(),nodes.next()) else {return Ok(false)};
            let Some(leaf)=Body::read(group,rect,coords) else {return Ok(false)};
            if !leaf.inside_section(section) {break}
            let leaf_clip=format!("clip-treemap-{ordinal}");
            if !classes(group,&format!("treemapNode treemapLeafGroup leaf{ordinal}x")) || !classes(rect,"treemapLeaf")
                || rect.attributes().len()!=7 || rect.attribute("stroke-width")!=Some("3") || rect.attribute("fill-opacity")!=Some("0.3")
                || rect.attribute("stroke")!=Some(leaf.fill) || leaf.fill!=section.fill || !leaf.fill.starts_with("hsl(")
                || !leaf.add_bounds(&mut leaf_bounds,3) || !stock_clip(clip,&leaf_clip)
                || !inside_label(label,"treemapLabel",&leaf_clip,leaf.width,leaf.height,2.,receipts,matches)
                || value.is_some_and(|n|!inside_label(n,"treemapValue",&leaf_clip,leaf.width,leaf.height,2.,receipts,matches)) {return Ok(false)}
            ordinal+=1;
            children.next();
        }
        if first==ordinal || !disjoint(&leaf_bounds,control)? {return Ok(false)}
    }
    Ok(ordinal==leaves && children.next().is_none() && disjoint(&section_bounds,control)?)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fmt::Write;

    fn counts(source: &str) -> Option<(usize,usize)> {
        let control = OperationControl::new();
        let artifact = presentation_renderer().prepare_presentation(source,control.clone()).unwrap().unwrap();
        stock_counts(&artifact.prepared_source(),&control).unwrap()
    }

    #[test]
    fn original_treemap_model_retains_same_rgb_ownership_and_nested_structure() {
        let stock = "treemap-beta\n\"Category A\"\n    \"Item A1\": 10\n    \"Item A2\": 20\n\"Category B\"\n    \"Item B1\": 15\n    \"Item B2\": 25\n";
        assert_eq!(counts(stock),Some((2,4)));
        let styled=stock.replace("\"Item A1\": 10", "\"Item A1\": 10:::explicit");
        assert_eq!(counts(&format!("{styled}classDef explicit stroke:#ffff78;\n")),None);
        let configured=format!("%%{{init: {{\"themeVariables\":{{\"cScale1\":\"hsl(60, 100%, 73.5294117647%)\"}}}}}}%%\n{stock}");
        assert_eq!(counts(&configured),None);
        assert_eq!(counts("treemap-beta\n\"Outer\"\n  \"Inner\"\n    \"Leaf\": 1\n"),None);
    }

    // Geometric controls use the actual generated body attributes and an empty captured row.
    // The normal font-plan worker separately exercises nonempty glyph paint and the final stylesheet.
    #[test]
    fn larger_stock_scene_checks_every_body_and_rejects_unproved_underlay() {
        let mut source=String::from("treemap-beta\n\"One\"\n");
        let label=|class:&str| format!(r#"<g class="{class}" style="opacity:1!important;display:inline!important;visibility:inherit!important;clip-path:none!important;mask:none!important;filter:none!important;overflow:visible!important;transform:none!important;transform-origin:0 0!important;fill-opacity:1!important;"/>"#);
        let clip=|id:&str|format!(r#"<clipPath id="{id}"><rect width="6" height="6"/></clipPath>"#);
        let mut scene=format!(r#"<g xmlns="http://www.w3.org/2000/svg"><g class="treemapSection" transform="translate(0,0)"><rect class="treemapSectionHeader" style="display:none"/>{}<rect class="treemapSection section0" style="display:none"/>{}</g>"#,clip("clip-section-treemap-0"),label("treemapSectionLabel").replace("display:inline!","display:none!"));
        let fill="hsl(60, 100%, 73.5294117647%)";
        let section_start=scene.len();
        write!(scene,r#"<g class="treemapSection" transform="translate(0,0)"><rect width="3000" height="25" class="treemapSectionHeader" fill="none" fill-opacity="0.6" stroke-width="0.6"/>{}<rect width="3000" height="100" class="treemapSection section1" fill="{fill}" fill-opacity="0.6" stroke="hsl(60, 100%, 48.5294117647%)" stroke-width="2" stroke-opacity="0.4"/>{}</g>"#,clip("clip-section-treemap-1"),label("treemapSectionLabel")).unwrap();
        let section_end=scene.len();
        for i in 0..129 {
            writeln!(source,"  \"Leaf {i}\": 1").unwrap();
            write!(scene,r#"<g class="treemapNode treemapLeafGroup leaf{i}x" transform="translate({},35)"><rect width="10" height="55" class="treemapLeaf" fill="{fill}" fill-opacity="0.3" stroke="{fill}" stroke-width="3"/>{}{}</g>"#,10+i*20,clip(&format!("clip-treemap-{i}")),label("treemapLabel")).unwrap();
        }
        scene.push_str("</g>");
        assert_eq!(counts(&source),Some((1,129)));
        let check=|svg:&str,control:&OperationControl| {
            let doc=Document::parse(svg).unwrap();
            body_inventory(doc.root_element(),ProjectedCoordinates([48000.,1600.]),1,129,&[],&HashMap::new(),control)
        };
        let control=OperationControl::new();
        assert!(check(&scene,&control).unwrap());
        let forged_clip="none!important;display:inline!important;clip-path:none";
        let hidden=label("treemapSectionLabel").replace("display:inline!","display:none!");
        let forged=hidden.replace("clip-path:none!", &format!("clip-path:{forged_clip}!"))
            .replace(" style=",&format!(" clip-path=\"{forged_clip}\" style="));
        for changed in [scene.replacen(&hidden,&forged,1),
                        scene.replacen(&hidden,&hidden.replace(" style=", " opacity=\"0.5\" style="),1),
                        scene.replace("translate(2570,35)","translate(2570,20)"),
                        scene.replacen("stroke-width=\"3\"","stroke-width=\"3\" opacity=\".5\"",1),
                        scene.replacen("<clipPath id=", "<clipPath transform=\"rotate(45)\" id=",1),
                        scene.replacen("translate(30,35)","translate(10,35)",1),
                        scene.replacen("translate(30,35)","translate(23,35)",1),
                        scene.replacen("stroke=\"hsl(60, 100%, 48.5294117647%)\"","opacity=\"0\"",1),
                        scene.replacen("style=\"display:none\"","style=\"display:none;display:inline!important\"",1)] {
            assert!(!check(&changed,&control).unwrap());
        }
        // A section overlap can change the backing even when every leaf remains disjoint.
        let section2=scene[section_start..section_end].replace("translate(0,0)","translate(3010,0)")
            .replace("section1", "section2").replace("clip-section-treemap-1","clip-section-treemap-2");
        let mut two=scene.clone();
        let leaf_end=two.len()-"</g>".len();
        let last_leaf=two[section_end..leaf_end].rfind("<g class=\"treemapNode").unwrap()+section_end;
        let extra=two[last_leaf..leaf_end].replace("leaf128x","leaf129x").replace("clip-treemap-128","clip-treemap-129")
            .replace("translate(2570,35)","translate(3220,35)");
        two.insert_str(leaf_end,&extra);
        two.insert_str(section_end,&section2);
        for (svg,expected) in [(&two,true),(&two.replace("translate(3010,0)","translate(2990,0)"),false)] {
            let doc=Document::parse(svg).unwrap();
            assert_eq!(body_inventory(doc.root_element(),ProjectedCoordinates([96000.,1600.]),2,130,&[],&HashMap::new(),&control).unwrap(),expected);
        }
        control.cancel();
        assert_eq!(check(&scene,&control).unwrap_err().kind,FailureKind::Cancelled);
    }
}
