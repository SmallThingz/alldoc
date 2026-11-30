// Included by the consumer; receipts never cross the app JSON boundary.
use std::sync::Arc;
use std::fmt::Write;
use merman_render::text::PreparedSvgText;

const PREPARED_GROUP_STYLE:&str="opacity:1!important;display:inline!important;visibility:inherit!important;clip-path:none!important;mask:none!important;filter:none!important;transform:none!important;overflow:visible!important;fill-opacity:1!important";

pub struct CapturedPaintReceipt {pub paint:Arc<PreparedSvgText>,pub left:f64,pub baseline:f64}
/// A complete ordered batch from one actual normalized HTML label's line planner.
pub struct WrappedPaintSource {
    pub first_receipt: usize,
    pub logical: String,
    pub spans: Vec<std::ops::Range<usize>>,
}
pub trait CapturedPaintVerifier {
    fn collect_usecase_wrap_sources(&self) {}
    fn take_wrap_sources(&self) -> Vec<WrappedPaintSource> { Vec::new() }
    fn emitted_paint(&self)->Result<Vec<CapturedPaintReceipt>,Failure>;
    fn accept_paint(&self,bindings:&[String])->Result<(),Failure>;
}
fn validate_captured_paint(doc:&merman_render::svg::CapturedPaintDocument<'_>,receipts:&[CapturedPaintReceipt],control:&OperationControl)
    ->Result<HashMap<usize,String>,Failure>{
    validate_paint_occurrences(doc, receipts, control, true, None)
}
fn validate_paint_occurrences(doc:&merman_render::svg::CapturedPaintDocument<'_>,receipts:&[CapturedPaintReceipt],control:&OperationControl,
    publish_labels:bool, occurrences:Option<&mut HashMap<usize,usize>>) ->Result<HashMap<usize,String>,Failure>{
    let request = if publish_labels { PaintLabels::Semantic } else { PaintLabels::ValidateOnly };
    inspect_paint_occurrences(doc, receipts, control, request, occurrences).map(|(labels, _)| labels)
}

enum PaintLabels { ValidateOnly, Semantic, ConfiguredFlow }

fn inspect_paint_occurrences(doc: &merman_render::svg::CapturedPaintDocument<'_>, receipts: &[CapturedPaintReceipt],
    control: &OperationControl, request: PaintLabels, mut occurrences: Option<&mut HashMap<usize,usize>>)
    -> Result<(HashMap<usize,String>, bool), Failure> {
    let rejected=||failed(FailureKind::Renderer,"Captured label paint does not match its owned layout.");
    let groups:Vec<_>=doc.descendants().filter(|n|n.attribute("data-merman-prepared-paint").is_some()).collect();
    if groups.len()!=receipts.len(){return Err(rejected());}
    checkpoint(control)?;
    let session = paint_session(control)?;
    let (ranges, no_direct_frames) = match request {
        PaintLabels::ConfiguredFlow => doc.visible_ranges_for_configured_flow(&session).map_err(paint_error)?,
        PaintLabels::Semantic => (doc.visible_ranges(&session).map_err(paint_error)?, false),
        PaintLabels::ValidateOnly => {
            doc.validate_without_labels(&session).map_err(paint_error)?;
            (Vec::new(), false)
        }
    };
    let visible: HashSet<usize> = ranges.into_iter().collect();
    let mut result=HashMap::new();
    let references = paint_definition_references(doc, &groups, control)?;
    // The lowerer may place owned definitions ahead of the original occurrence.
    // Match exact binding plus geometry; duplicate equal labels are consumed once each.
    let mut remaining:Vec<_>=(0..receipts.len()).collect();
    let mut expected = String::new();
    for group in groups{
        if !group.has_tag_name("g")||group.attributes().len()!=2||group.attribute("style")!=Some(PREPARED_GROUP_STYLE){return Err(rejected());}
        let id=group.attribute("data-merman-prepared-paint").unwrap();
        let mut matched=None;
        for (index,&candidate) in remaining.iter().enumerate(){
            let receipt=&receipts[candidate];
            if receipt.paint.binding_id==id&&paint_group_matches(group,receipt,&mut expected){matched=Some(index);break;}
        }
        let index=remaining.remove(matched.ok_or_else(rejected)?);
        let receipt=&receipts[index];
        if !reachable_paint_group(group, &references){return Err(rejected());}
        // Structural identity alone is insufficient. The maintained final-output
        // cascade resolves supported actual paint/use ancestry before label credit.
        if receipt.paint.ink_right>receipt.paint.ink_left && receipt.paint.ink_bottom>receipt.paint.ink_top
            && let Some(map)=occurrences.as_deref_mut(){map.insert(group.range().start,index);}
        if visible.contains(&group.range().start)&&receipt.paint.ink_right>receipt.paint.ink_left
            &&receipt.paint.ink_bottom>receipt.paint.ink_top{
            result.insert(group.range().start,receipt.paint.logical_text.clone());
        }
    }
    Ok((result, no_direct_frames))
}
// Verify an actual visible instance against its owning class node. The caller
// supplies the occurrence, never the definition of a shadow-instanced label.
fn class_occurrence_matches(
    model: &merman::model::families::class::ClassDiagram,
    nodes: Node<'_, '_>,
    occurrence: Node<'_, '_>,
    measured: &str,
) -> bool {
    if measured.is_empty() || nodes.attribute("class") != Some("nodes") {
        return false;
    }
    let Some(owner) = occurrence
        .ancestors()
        .find(|n| n.parent_element() == Some(nodes))
    else {
        return false;
    };
    let Some(id) = owner
        .attribute("id")
        .and_then(|s| s.strip_prefix("merman-"))
    else {
        return false;
    };
    let mut matches = model.classes().filter(|(_, view)| view.dom_id == id);
    let Some((_, view)) = matches.next() else {
        return false;
    };
    if matches.next().is_some() {
        return false;
    }
    let Some(group) = occurrence
        .ancestors()
        .find(|n| n.parent_element() == Some(owner))
    else {
        return false;
    };
    let Some(label) = occurrence
        .ancestors()
        .find(|n| n.parent_element() == Some(group))
    else {
        return false;
    };
    if label.attribute("class") != Some("label") {
        return false;
    }
    let mut siblings = group.children().filter(Node::is_element);
    let Some(index) = siblings.position(|n| n == label) else {
        return false;
    };
    match group.attribute("class") {
        Some("label-group text") => index == 0 && view.node.title_text_for_render() == measured,
        Some("methods-group text") => view
            .node
            .methods
            .get(index)
            .is_some_and(|row| row.display_text_for_render() == measured),
        Some("members-group text") => view
            .node
            .members
            .get(index)
            .is_some_and(|row| row.display_text_for_render() == measured),
        _ => false,
    }
}

// All four coordinates must be in final SVG user space. None represents a
// later paint operation whose actual extent (including stroke/effects) is unknown.
fn class_row_unobscured(row: [f64; 4], later: &[Option<[f64; 4]>]) -> bool {
    let valid = |b: [f64; 4]| b.iter().all(|n| n.is_finite()) && b[0] < b[2] && b[1] < b[3];
    valid(row)
        && later.iter().all(|bounds| {
            bounds.is_some_and(|b| {
                valid(b) && (row[2] < b[0] || b[2] < row[0] || row[3] < b[1] || b[3] < row[1])
            })
        })
}

#[cfg(test)]
#[test]
fn class_row_rejects_overlapping_divider_later_shell_and_unbounded_paint() {
    let row = [24., 100., 91., 121.];
    assert!(class_row_unobscured(
        row,
        &[Some([12., 79., 133., 81.]), Some([44., 178., 100., 262.])]
    ));
    for later in [
        None,
        Some([44., 78., 100., 162.]),
        Some([12., 120., 133., 122.]),
        Some([12., 121., 133., 123.]),
        Some([0., 0., f64::NAN, 9.]),
    ] {
        assert!(!class_row_unobscured(row, &[later]));
    }
}

#[cfg(test)]
#[test]
fn duplicate_class_titles_still_bind_methods_to_their_actual_node() {
    let source = "classDiagram\nclass A[\"Same\"]\nclass B[\"Same\"]\nA : +bark()\nB : +run()\n";
    let artifact = presentation_renderer()
        .prepare_presentation(source, OperationControl::new())
        .unwrap()
        .unwrap();
    let prepared = artifact.prepared_source();
    let model = prepared.class_model().unwrap();
    let mut svg = String::from("<g class='nodes'>");
    for id in ["A", "B"] {
        let owner = model.class(id).unwrap();
        assert_eq!(owner.node.title_text_for_render(), "Same");
        write!(svg, "<g id='merman-{}'><g class='label-group text'><g class='label'><use/></g></g><g class='methods-group text'><g class='label'><use/></g></g></g>", owner.dom_id).unwrap();
    }
    svg.push_str("</g>");
    let doc = Document::parse(&svg).unwrap();
    let nodes = doc.root_element();
    let rows: Vec<_> = nodes
        .descendants()
        .filter(|n| n.has_tag_name("use"))
        .collect();
    assert_eq!(rows.len(), 4);
    assert!(class_occurrence_matches(model, nodes, rows[0], "Same"));
    assert!(class_occurrence_matches(model, nodes, rows[2], "Same"));
    assert!(class_occurrence_matches(model, nodes, rows[1], "+bark()"));
    assert!(class_occurrence_matches(model, nodes, rows[3], "+run()"));
    assert!(!class_occurrence_matches(model, nodes, rows[3], "+bark()"));
    assert!(!class_occurrence_matches(model, nodes, rows[1], ""));
}

fn paint_group_matches(group:Node<'_,'_>,receipt:&CapturedPaintReceipt,expected:&mut String)->bool{
    if !receipt.left.is_finite()||!receipt.baseline.is_finite()
        ||!receipt.paint.valid_for(&receipt.paint.logical_text){return false;}
    if group.children().any(|n|n.is_text()&&n.text().is_some_and(|s|!s.trim().is_empty())){return false;}
    let paths = group.children().filter(Node::is_element);
    let painted_glyphs = receipt.paint.glyphs.iter().filter(|glyph| !glyph.path.is_empty());
    if paths.clone().count() != painted_glyphs.clone().count() { return false; }
    for (path,glyph) in paths.zip(painted_glyphs){
        if !path.has_tag_name("path")||path.children().any(|node|node.is_element()){return false;}
        expected.clear();
        for element in &glyph.path{if element.write_svg(expected).is_err(){return false;}}
        if path.attribute("d")!=Some(expected.as_str()){return false;}
        let tx=receipt.left+glyph.x;let ty=receipt.baseline+glyph.y;
        if !tx.is_finite()||!ty.is_finite(){return false;}
        expected.clear();
        if write!(expected,"translate({tx} {ty}) scale({})",glyph.scale).is_err(){return false;}
        if path.attribute("transform")!=Some(expected.as_str()){return false;}
        // These are the actual isolated paint declarations selected by the lowerer.
        let Some(fill)=path.attribute("fill") else{return false};
        if fill.is_empty()||fill.eq_ignore_ascii_case("none")||path.attribute("stroke")!=Some("none"){return false;}
        expected.clear();
        if write!(expected,"fill:{fill}!important;fill-opacity:1!important;stroke:none!important;opacity:1!important;display:inline!important;visibility:inherit!important;clip-path:none!important;mask:none!important;filter:none!important;fill-rule:nonzero!important;transform:matrix({},0,0,{},{tx},{ty})!important;transform-origin:0 0!important",glyph.scale,glyph.scale).is_err(){return false;}
        if path.attribute("style")!=Some(expected.as_str())||path.attributes().len()!=5{return false;}
    }
    true
}
#[derive(Default)]
struct PaintDefinitionReference<'a, 'input> {
    id_count: usize,
    use_count: usize,
    usage: Option<Node<'a, 'input>>,
}

fn definition_owner<'a, 'input>(group: Node<'a, 'input>) -> Option<Node<'a, 'input>> {
    group.ancestors().find(|node| node.parent_element().is_some_and(|parent| parent.has_tag_name("defs")))
}

fn paint_definition_references<'a, 'input>(
    doc: &'a Document<'input>, groups: &[Node<'a, 'input>], control: &OperationControl,
) -> Result<HashMap<&'a str, PaintDefinitionReference<'a, 'input>>, Failure> {
    let mut references: HashMap<_, PaintDefinitionReference> = HashMap::new();
    for group in groups {
        checkpoint(control)?;
        if let Some(id) = definition_owner(*group).and_then(|owner| owner.attribute("id")) {
            references.entry(id).or_default();
        }
    }
    if !references.is_empty() {
        // Count all definitions and uses, including duplicates outside painted groups.
        for node in doc.descendants().filter(Node::is_element) {
            checkpoint(control)?;
            if let Some(reference) = node.attribute("id").and_then(|id| references.get_mut(id)) {
                reference.id_count += 1;
            }
            if node.has_tag_name("use") {
                let href = node.attribute("href").or_else(|| node.attribute(("http://www.w3.org/1999/xlink", "href")));
                if let Some(reference) = href.and_then(|href| href.strip_prefix('#')).and_then(|id| references.get_mut(id)) {
                    reference.use_count += 1;
                    reference.usage = Some(node);
                }
            }
        }
    }
    Ok(references)
}

fn reachable_paint_group<'a, 'input>(group: Node<'a, 'input>, references: &HashMap<&str, PaintDefinitionReference<'a, 'input>>) -> bool {
    if group.ancestors().any(|n|matches!(n.tag_name().name(),"symbol"|"marker"|"clipPath"|"mask"|"pattern")){return false;}
    let Some(owner) = definition_owner(group) else {return true};
    if owner.parent_element().and_then(|defs| defs.parent_element()) != Some(group.document().root_element()) {return false;}
    if !owner.has_tag_name("g"){return false;}
    let Some(reference) = owner.attribute("id").and_then(|id| references.get(id)) else {return false};
    let Some(usage) = reference.usage else {return false};
    reference.id_count == 1 && reference.use_count == 1 && usage.ancestors().all(|n|!matches!(n.tag_name().name(),"defs"|"symbol"|"marker"|"clipPath"|"mask"|"pattern"))
        &&usage.parent_element().is_some_and(|p|p.attribute("data-merman-foreignobject")==Some("fallback")
            &&p.children().filter(Node::is_element).count()==1)
}


#[cfg(test)]
mod paint_receipt_tests {
    use super::*;
    use merman_render::svg::CapturedPaintDocument as Document;
    use merman_render::text::{PreparedSvgGlyph,SvgGlyphElement};
    pub(super) fn receipt()->CapturedPaintReceipt{
        CapturedPaintReceipt{left:2.0,baseline:7.0,paint:Arc::new(PreparedSvgText{
            logical_text:"Owned".into(),binding_id:"captured-1".into(),advance:3.0,
            ink_left:0.0,ink_top:-2.0,ink_right:3.0,ink_bottom:0.0,baseline_from_middle:1.0,font_ascent:None,font_x_height:None,
            glyphs:vec![PreparedSvgGlyph{x:0.0,y:0.0,scale:1.0,path:vec![SvgGlyphElement::Move(0.0,0.0),
                SvgGlyphElement::Line(3.0,0.0),SvgGlyphElement::Line(3.0,-2.0),SvgGlyphElement::Close]}]})}
    }
    pub(super) fn group()->String{
        let receipt=receipt();let mut d=String::new();for element in &receipt.paint.glyphs[0].path{element.write_svg(&mut d).unwrap();}
        format!(r##"<g data-merman-prepared-paint="captured-1" style="opacity:1!important;display:inline!important;visibility:inherit!important;clip-path:none!important;mask:none!important;filter:none!important;transform:none!important;overflow:visible!important;fill-opacity:1!important"><path d="{d}" transform="translate(2 7) scale(1)" fill="#000" stroke="none" style="fill:#000!important;fill-opacity:1!important;stroke:none!important;opacity:1!important;display:inline!important;visibility:inherit!important;clip-path:none!important;mask:none!important;filter:none!important;fill-rule:nonzero!important;transform:matrix(1,0,0,1,2,7)!important;transform-origin:0 0!important"/></g>"##)
    }
    #[test]
    fn sequence_selection_requires_one_direct_visible_frame_per_painted_occurrence() {
        // Reuse one captured shape for two actual paint emissions. Boundary
        // decisions must be tied to the occurrence, not the logical string.
        let actor = |y| format!("<g><rect class='actor actor-top' x='0' y='{y}' width='24' height='16'/><g class='actor actor-box'><g>{}</g></g></g>", group());
        let plain = format!("{}{}", actor(0), actor(30));
        let render = |body: &str, later: &str, frames_to_use: usize, shifted: bool| {
            let svg = format!("<svg>{body}{later}</svg>");
            let doc = Document::parse(&svg).unwrap();
            let groups: Vec<_> = doc.descendants().filter(|n| n.has_attribute("data-merman-prepared-paint")).collect();
            let mut occurrences = HashMap::from([(groups[0].range().start, 0), (groups[1].range().start, 1)]);
            let frames: Vec<_> = groups.iter().take(frames_to_use).enumerate().map(|(i, node)| {
                let offset = node.range().start;
                merman_render::svg::CapturedPaintFrame { group_offset: offset, occurrence_offset: offset,
                    matrix: [1.0,0.0,0.0,1.0,if shifted && i == 1 { 5.0 } else { 0.0 },0.0] }
            }).collect();
            let mut receipts = [receipt(), receipt()];
            receipts[1].baseline += 30.0;
            let description = |id: &str| match id {
                "hard" => Some("Owned<br/>Owned"),
                "soft" => Some("Owned Owned"),
                "extra-space" => Some("Owned  Owned"),
                "hyphenated" => Some("Own-ed Owned"),
                _ => None,
            };
            retain_plain_sequence_labels(&doc, &receipts, &frames, &mut occurrences, &mut HashMap::new(), None,
                |id| description(id).map(|text| (0,text)), |id,from,to| {
                    if (from,to) != ("A","B") { return None; }
                    let i = id.parse::<usize>().ok()?;
                    Some((i,*["Owned<br/>Owned","Owned Owned","Own-ed Owned","Owned  Owned"].get(i)?))
                }, &OperationControl::new()).unwrap();
            [0,1].map(|i| occurrences.get(&groups[i].range().start).copied())
        };
        assert_eq!(render(&plain,"", 2,false), [Some(0),Some(1)]);
        assert_eq!(render(&plain,"<line data-et='message' x1='0' x2='20' y1='6' y2='6'/>",2,false), [None,Some(1)]);
        assert_eq!(render(&plain,"<path d='M0 0h20v20z'/>",2,false), [None,None]);
        assert_eq!(render(&plain,"",1,false), [None,None]);
        assert_eq!(render(&plain,"",2,true), [None,None]);
        let actor_row = format!("<g class='actor actor-box'><g>{}</g></g>", group());
        let wrapped = format!("<g><rect class='actor actor-top' x='0' y='0' width='24' height='60'/>{actor_row}{actor_row}</g>");
        assert_eq!(render(&wrapped, "", 2, false), [None, None]);
        for id in ["hard", "soft", "extra-space", "hyphenated"] {
            let named = wrapped.replace("class='actor actor-top'", &format!("name='{id}' class='actor actor-top'"));
            let expected = if matches!(id, "hard" | "soft") { [Some(0), Some(1)] } else { [None, None] };
            assert_eq!(render(&named, "", 2, false), expected);
            assert_eq!(render(&named, "<line data-et='message' x1='0' x2='20' y1='36' y2='36'/>", 2, false), [None, None]);
            assert_eq!(render(&named, "", 1, false), [None, None]);
            assert_eq!(render(&named, "", 2, true), [None, None]);
            assert_eq!(render(&named.replace("height='60'", "height='24'"), "", 2, false), [None, None]);
        }
        let message_row = format!("<g class='messageText'>{}</g>",group());
        let message = format!("{message_row}{message_row}<line data-et='message' data-id='i0' data-from='A' data-to='B' x1='0' x2='30' y1='70' y2='70'/>");
        assert_eq!(render(&message,"",2,false),[Some(0),Some(1)]);
        assert_eq!(render(&message.replace("i0","i1"),"",2,false),[Some(0),Some(1)]);
        for wrong in [message.replace("i0","i2"),message.replace("i0","i3"),message.replace("i0","i4"),
            message.replace("data-from='A'","data-from='B'"),message.replace("y1='70'","y1='36'"),
            message.replace("y2='70'","y2='36'"),message.replace("x2='30'","x2='30' transform='translate(2)'"),
            format!("{message}<line data-et='message' x1='0' x2='30' y1='36' y2='36'/>"),
            format!("{message}<line data-et='message' data-id='i0' data-from='A' data-to='B' x1='0' x2='30' y1='80' y2='80'/>"),
        ] { assert_eq!(render(&wrong,"",2,false),[None,None]); }
        assert_eq!(render(&message,"",1,false),[None,None]);
        assert_eq!(render(&message,"",2,true),[None,None]);
        let many = "<line data-et='message' x1='0' x2='10' y1='80' y2='80'/>".repeat(MAX_SEQUENCE_SELECTION_LAYERS);
        assert_eq!(render(&plain, &many, 2, false), [None, None]);
        let stopped = OperationControl::new();
        stopped.cancel();
        assert!(matches!(paint_session(&stopped), Err(Failure { kind: FailureKind::Cancelled, .. })));
        let error = merman_render::Error::Cancelled(stopped.checkpoint().unwrap_err());
        assert_eq!(paint_error(error).kind, FailureKind::Cancelled);
    }

    #[test]
    fn sequence_inventory_requires_all_ranked_visible_occurrences() {
        let paint_row = |y: usize| group().replace("translate(2 7)", &format!("translate(2 {})", y+7))
            .replace(",2,7)!important", &format!(",2,{})!important", y+7));
        let style = SEQUENCE_LABEL_WRAPPER_STYLE;
        let actor = |id: &str, side: &str, y| format!(r##"<g><rect name="{id}" class="actor actor-{side}" x="0" y="{y}" width="24" height="16" filter="url(#merman-drop-shadow)"/><g class="actor actor-box" style="{style}"><g style="{style}">{}</g></g></g>"##,paint_row(y));
        let message = |id, y| format!(r##"<g class="messageText" style="{style}">{}</g><line class="messageLine0" data-et="message" data-id="i{id}" data-from="Z" data-to="A" x1="0" x2="30" y1="{}" y2="{}" stroke-width="2" style="fill:none" marker-end="url(#merman-filled-head)"/>"##,
            paint_row(y),y+15,y+15);
        let definitions = r##"<defs><marker id="merman-filled-head" refX="15.5" refY="7" markerWidth="20" markerHeight="28" orient="auto"><path d="M 18,7 L9,13 L14,7 L9,1 Z"/></marker><filter id="merman-drop-shadow"><feDropShadow dx="4" dy="4" stdDeviation="0"/></filter></defs>"##;
        let svg = format!(r#"<svg xmlns="http://www.w3.org/2000/svg" id="merman" viewBox="-20 -20 100 230">{definitions}<style>#merman .messageLine0{{stroke-width:1.5;}}</style>{}{}{}{}{}</svg>"#,
            actor("A","bottom",0),actor("Z","bottom",30),actor("A","top",60),actor("Z","top",90),
            format_args!("{}{}",message(1,120),message(7,150)));
        let receipts: Vec<_> = (0..6).map(|i| { let mut r=receipt(); r.baseline+=30.*i as f64; r }).collect();
        let render = |svg: &str, owners, view_box, check_inventory: bool| {
            let control = OperationControl::new();
            let doc = Document::parse(svg).unwrap();
            let mut occurrences = HashMap::new();
            validate_paint_occurrences(&doc, &receipts, &control, false, Some(&mut occurrences)).unwrap();
            let offsets: Vec<_> = doc.descendants().filter(|n| n.has_attribute("data-merman-prepared-paint"))
                .map(|n| n.range().start).collect();
            let frames = merman_render::svg::captured_paint_frames(svg, &paint_session(&control).unwrap()).unwrap();
            let mut order = HashMap::new();
            let inventory = retain_plain_sequence_labels(&doc, &receipts, &frames, &mut occurrences, &mut order,
                check_inventory.then_some(SequenceInventory { owners, view_box }),
                |id| match id { "Z" => Some((0,"Owned")), "A" => Some((1,"Owned")), _ => None },
                |id, from, to| {
                    if from != "Z" || to != "A" { return None; }
                    Some((id.parse().ok()?, "Owned"))
                },
                &control).unwrap();
            let count = inventory.map(|proof| {
                assert_eq!(&svg[proof.stylesheet], "<style>#merman .messageLine0{stroke-width:1.5;}</style>");
                proof.labels
            });
            (count, offsets.iter().filter_map(|offset| order.get(offset).copied()).collect::<Vec<_>>())
        };
        let view = [-20.,-20.,100.,230.];
        let (inventory, ranks) = render(&svg, 6, view, true);
        assert_eq!(inventory, Some(6));
        assert_eq!(ranks,[(2,1,0),(2,0,0),(0,1,0),(0,0,0),(1,1,0),(1,7,0)]);
        assert_eq!(render(&svg, 7, view, true).0, None);
        assert_eq!(render(&svg, 6, [3.,-20.,100.,230.], true).0, None);
        for unqualified in [
            svg.replacen("id=\"merman\"", "id=\"other\"", 1),
            svg.replacen("<g><rect", "<g stroke-width='100'><rect", 1),
            svg.replacen("<g><rect", "<g stroke-miterlimit='100'><rect", 1),
            svg.replacen("<g><rect", "<g marker-start='url(#merman-filled-head)'><rect", 1),
            svg.replacen("<g><rect", "<g marker-end='url(#merman-filled-head)'><rect", 1),
            svg.replacen("<g><rect", "<g opacity='0.000001'><rect", 1),
            svg.replacen("opacity:1!important;", "opacity:0.99!important;", 1),
        ] {
            let partial = render(&unqualified, 6, view, false);
            assert_eq!(partial.0, None);
            assert_eq!(render(&unqualified, 6, view, true), partial);
        }
        for changed in [svg.replace("data-id=\"i7\"", "data-id=\"i1\""),
            svg.replace("dx=\"4\"", "dx=\"8\""),
            svg.replace("refX=\"15.5\"", "refX=\"24\""),
            svg.replace("</svg>", "<path d='M0 0h20v20z'/></svg>")]
        {
            assert_eq!(render(&changed, 6, view, true).0, None);
        }
    }

    #[test]
    fn exact_paint_can_supply_logical_label_but_changed_paths_positions_and_counts_cannot(){
        let svg=format!(r#"<svg xmlns="http://www.w3.org/2000/svg">{}</svg>"#,group());
        let doc=Document::parse(&svg).unwrap();let labels=validate_captured_paint(&doc,&[receipt()],&OperationControl::new()).unwrap();
        assert_eq!(labels.values().collect::<Vec<_>>(),vec!["Owned"]);
        assert!(validate_paint_occurrences(&doc,&[receipt()],&OperationControl::new(),false,None).unwrap().is_empty());
        for changed in [svg.replace("translate(2 7)","translate(3 7)"),svg.replace("L3 -2","L3 -3"),
            svg.replace("captured-1","foreign"),svg.replace("</g>","<path/></g>")]{
            let changed = Document::parse(&changed).unwrap();
            for publish in [false, true] {
                assert!(validate_paint_occurrences(&changed,&[receipt()],&OperationControl::new(),publish,None).is_err());
            }
        }
    }
    #[test]
    fn repeated_binding_matches_each_placement_after_an_unsuccessful_candidate() {
        let single = group();
        let path = &single[single.find("<path").unwrap()..single.find("</g>").unwrap()];
        let ordinary = single.replace("</g>", &format!("{path}</g>"));
        let shifted = ordinary.replace("translate(2 7)", "translate(12 7)")
            .replace("matrix(1,0,0,1,2,7)", "matrix(1,0,0,1,12,7)");
        let svg = format!("<svg xmlns='http://www.w3.org/2000/svg'>{shifted}{ordinary}</svg>");
        let mut receipts = [receipt(), receipt()];
        receipts[1].left = 12.0;
        for receipt in &mut receipts {
            let glyphs = &mut Arc::make_mut(&mut receipt.paint).glyphs;
            glyphs.push(PreparedSvgGlyph { x: 0.0, y: 0.0, scale: 1.0, path: Vec::new() });
            glyphs.push(glyphs[0].clone());
        }
        let doc = Document::parse(&svg).unwrap();
        let mut occurrences = HashMap::new();
        validate_paint_occurrences(&doc, &receipts, &OperationControl::new(), false, Some(&mut occurrences)).unwrap();
        let matched: Vec<_> = doc.root_element().children().filter(Node::is_element)
            .map(|group| occurrences[&group.range().start]).collect();
        assert_eq!(matched, [1, 0]);
        let changed = svg.replacen("transform-origin:0 0!important", "transform-origin:1 0!important", 1);
        let doc = Document::parse(&changed).unwrap();
        assert!(validate_paint_occurrences(&doc, &receipts, &OperationControl::new(), false, None).is_err());
    }
    #[test]
    fn hidden_or_unresolved_css_never_becomes_visible_semantic_label(){
        for body in [format!(r#"<g opacity="0">{}</g>"#,group()),
            format!(r#"<style>.hidden{{display:none}}</style><g class="hidden">{}</g>"#,group())]{
            let svg=format!(r#"<svg xmlns="http://www.w3.org/2000/svg">{body}</svg>"#);
            assert!(validate_captured_paint(&Document::parse(&svg).unwrap(),&[receipt()],&OperationControl::new()).unwrap().is_empty());
        }
    }
    #[test]
    fn supported_final_css_keeps_label_credit_and_visibility_override_is_not_display_override(){
        for body in [format!(r#"<style>.owner{{opacity:.5;visibility:hidden}} .shown{{visibility:visible}}</style><g class="owner"><g class="shown">{}</g></g>"#,group()),
            format!(r#"<style>path{{fill:red}} .unused{{display:none}}</style>{}"#,group())]{
            let svg=format!(r#"<svg xmlns="http://www.w3.org/2000/svg">{body}</svg>"#);
            let labels=validate_captured_paint(&Document::parse(&svg).unwrap(),&[receipt()],&OperationControl::new()).unwrap();
            assert_eq!(labels.values().collect::<Vec<_>>(),vec!["Owned"]);
        }
        let svg=format!(r#"<svg xmlns="http://www.w3.org/2000/svg"><style>.owner{{display:none}} .shown{{display:inline;visibility:visible}}</style><g class="owner"><g class="shown">{}</g></g></svg>"#,group());
        assert!(validate_captured_paint(&Document::parse(&svg).unwrap(),&[receipt()],&OperationControl::new()).unwrap().is_empty());
    }
    #[test]
    fn actual_single_use_context_controls_definition_visibility(){
        for (style,expected) in [("opacity:.5",true),("opacity:0",false),("clip-path:url(#unknown)",false)]{
            let svg=format!(r##"<svg xmlns="http://www.w3.org/2000/svg"><defs><g id="owned">{}</g></defs><g data-merman-foreignobject="fallback" style="{style}"><use href="#owned"/></g></svg>"##,group());
            let labels=validate_captured_paint(&Document::parse(&svg).unwrap(),&[receipt()],&OperationControl::new()).unwrap();
            assert_eq!(!labels.is_empty(),expected);
        }
    }
    #[test]
    fn styled_single_use_with_a_binding_and_later_cover_does_not_grant_direct_selection() {
        let svg = format!("<svg xmlns='http://www.w3.org/2000/svg'><style>[data-color-id].cluster:not(.swimlane) path{{fill:red}}</style>\
            <defs><g id='owned'>{}</g></defs><g data-merman-foreignobject='fallback'><use href='#owned'/></g>\
            <rect width='30' height='30' fill='black'/></svg>", group());
        let doc = Document::parse(&svg).unwrap();
        let control = OperationControl::new();
        let mut occurrences = HashMap::new();
        let labels = validate_paint_occurrences(&doc, &[receipt()], &control, true, Some(&mut occurrences)).unwrap();
        assert_eq!(occurrences.len(), 1);
        assert!(labels.is_empty());
        assert!(doc.frames(&paint_session(&control).unwrap()).unwrap().is_empty());
    }

    #[test]
    fn configured_frame_witness_requires_every_owned_group_and_the_original_leaf_predicate() {
        let shadow = |id: &str| format!("<defs><g id='{id}'>{}</g></defs><g data-merman-foreignobject='fallback'><use href='#{id}'/></g>", group());
        let run = |leaf: &str, second: &str| {
            let svg = format!("<svg xmlns='http://www.w3.org/2000/svg' aria-roledescription='flowchart-v2'>\
                <style>[data-color-id].cluster:not(.swimlane) {leaf}{{fill:red}}</style>{}{second}</svg>", shadow("a"));
            let doc = Document::parse(&svg).unwrap();
            let control = OperationControl::new();
            let mut bindings = HashMap::new();
            let receipts = [receipt(), receipt()];
            let (labels, witness) = inspect_paint_occurrences(&doc, &receipts, &control, PaintLabels::ConfiguredFlow, Some(&mut bindings)).unwrap();
            assert_eq!(bindings.len(), 2);
            assert_eq!(labels, validate_paint_occurrences(&doc, &receipts, &control, true, None).unwrap());
            let frames = doc.frames(&paint_session(&control).unwrap()).unwrap();
            control.cancel();
            let mut cancelled = HashMap::new();
            assert!(matches!(inspect_paint_occurrences(&doc, &receipts, &control, PaintLabels::ConfiguredFlow, Some(&mut cancelled)),
                Err(Failure { kind: FailureKind::Cancelled, .. })));
            assert!(cancelled.is_empty());
            (witness, frames.len())
        };
        assert_eq!(run("path", &shadow("b")), (true, 0));
        assert_eq!(run("path", &group()), (false, 1));
        assert_eq!(run("path.unused", &shadow("b")), (false, 2));
        // A successful empty generic result alone cannot select the configured traversal.
        assert_eq!(run("g", &shadow("b")), (false, 0));
    }

    #[test]
    fn unused_owned_paths_in_definitions_do_not_satisfy_paint_receipt(){
        let svg=format!(r#"<svg xmlns="http://www.w3.org/2000/svg"><defs><g id="owned">{}</g></defs></svg>"#,group());
        let doc=Document::parse(&svg).unwrap();
        for publish in [false, true] {
            assert!(validate_paint_occurrences(&doc,&[receipt()],&OperationControl::new(),publish,None).is_err());
        }
    }

    #[test]
    fn indexed_paint_references_preserve_unique_ids_and_use_ownership() {
        let owner = "<defs><g id='label'><g data-merman-prepared-paint='1'/></g></defs>";
        let before = "<g data-merman-foreignobject='fallback'>";
        let cases = [
            ("<use href='#label'/>", "", true),
            ("<use xlink:href='#label'/>", "", true),
            ("<use href='' xlink:href='#label'/>", "", false),
            ("<use href='#other' xlink:href='#label'/>", "", false),
            ("<use href='#label'/>", "<rect id='label'/>", false),
            ("<use href='#label'/>", "<use xlink:href='#label'/>", false),
            ("<use href='#label'/><path/>", "", false),
        ];
        for (usage, extra, reachable) in cases {
            for body in [format!("{before}{usage}</g>{extra}{owner}"), format!("{owner}{extra}{before}{usage}</g>")] {
                let svg = format!("<svg xmlns='http://www.w3.org/2000/svg' xmlns:xlink='http://www.w3.org/1999/xlink'>{body}</svg>");
                let doc = Document::parse(&svg).unwrap();
                let group = doc.descendants().find(|n| n.has_attribute("data-merman-prepared-paint")).unwrap();
                let references = paint_definition_references(&doc, &[group], &OperationControl::new()).unwrap();
                let expected_ids = doc.descendants().filter(|n| n.attribute("id") == Some("label")).count();
                let expected_uses = doc.descendants().filter(|n| n.has_tag_name("use") &&
                    n.attribute("href").or_else(|| n.attribute(("http://www.w3.org/1999/xlink", "href"))) == Some("#label")).count();
                assert_eq!((references["label"].id_count, references["label"].use_count), (expected_ids, expected_uses));
                assert_eq!(reachable_paint_group(group, &references), reachable, "{body}");
            }
        }
        let plain = Document::parse("<svg><g/></svg>").unwrap();
        let group = plain.root_element().first_element_child().unwrap();
        let references = paint_definition_references(&plain, &[group], &OperationControl::new()).unwrap();
        assert!(references.is_empty() && reachable_paint_group(group, &references));
    }
    #[test]
    fn successful_zero_ink_paint_never_claims_a_visible_label(){
        let mut receipt=receipt();let paint=Arc::make_mut(&mut receipt.paint);
        paint.logical_text=" ".into();paint.ink_left=0.0;paint.ink_top=0.0;paint.ink_right=0.0;paint.ink_bottom=0.0;
        paint.glyphs[0].path.clear();
        let svg=format!(r#"<svg xmlns="http://www.w3.org/2000/svg"><g data-merman-prepared-paint="captured-1" style="{PREPARED_GROUP_STYLE}"></g></svg>"#);
        assert!(validate_captured_paint(&Document::parse(&svg).unwrap(),&[receipt],&OperationControl::new()).unwrap().is_empty());
    }
    #[test]
    fn unpainted_spacing_keeps_logical_receipt_without_an_empty_path_element(){
        let mut receipt=receipt();let paint=Arc::make_mut(&mut receipt.paint);
        paint.logical_text.push(' ');paint.advance+=1.0;
        paint.glyphs.push(PreparedSvgGlyph{x:3.0,y:0.0,scale:1.0,path:Vec::new()});
        let svg=format!(r#"<svg xmlns="http://www.w3.org/2000/svg">{}</svg>"#,group());
        let labels=validate_captured_paint(&Document::parse(&svg).unwrap(),std::slice::from_ref(&receipt),&OperationControl::new()).unwrap();
        assert_eq!(labels.values().collect::<Vec<_>>(),vec!["Owned "]);
        let altered=svg.replace("</g>",r#"<path d=""/></g>"#);
        assert!(validate_captured_paint(&Document::parse(&altered).unwrap(),&[receipt],&OperationControl::new()).is_err());
    }
}
