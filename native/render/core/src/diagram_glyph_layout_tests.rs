use super::*;
use crate::diagram_fonts::content_sha256;
use serde_json::json;
use zfm_office_fonts::managed::{ManagedFont,Snapshot};

pub(crate) fn plan()->DiagramFontPlan {
    let primary=wordcraft_fonts::bundled()[0];
    // This is the already-owned normal host-test manifest input, not an added font.
    let script=wordcraft_fonts::CRAFT_FONTS.iter().find(|font|font.family=="DejaVu Sans"&&font.style=="Regular")
        .expect("selected script fixtures require the existing CRAFT_FONTS_DIR host manifest");
    assert_eq!(content_sha256(script.bytes),"6038a160b491e121c1f12c7bccb4a9c8730296e3adc1086a059404ed84b7451c");
    let mut bodies=Vec::new();let mut faces=Vec::new();
    for bytes in [primary,script.bytes] {
        let bytes=Arc::new(bytes.to_vec());let sha=content_sha256(&bytes);
        let metadata=zfm_office_fonts::managed::inspect(&bytes).unwrap();
        faces.push(json!({"alias":format!("alldoc-font-{sha}"),"sha256":sha,"collectionIndex":0,
            "family":metadata["faces"][0]["family"],"weight":400,"italic":false,"axes":[],"origins":["MANAGED"]}));
        bodies.push(ManagedFont {sha256:sha,bytes});
    }
    bodies.sort_by(|a,b|a.sha256.cmp(&b.sha256));
    let generation=content_sha256(bodies.iter().map(|f|format!("{}\n",f.sha256)).collect::<String>().as_bytes());
    let payload=serde_json::to_string(&json!({"version":1,"generation":generation,"selectionPolicy":"css-real-face-v1",
        "fallbackFamilies":["DejaVu Sans"],"familyAliases":[],"faces":faces})).unwrap();
    let envelope=serde_json::to_vec(&json!({"version":1,"fingerprint":content_sha256(payload.as_bytes()),"payload":payload})).unwrap();
    DiagramFontPlan::from_envelope(&Snapshot {generation,fonts:bodies},&envelope).unwrap()
}

#[test]
fn plain_label_retains_logical_text_and_positions_hebrew_units_visually() {
    let plan=plan();let text="Office e\u{301} \u{5d0}\u{5d1}\u{5d2} 12";
    let layout=plan.position_plain_label("Source Sans 3",400,false,text,12.0,false,usize::MAX,||false).unwrap();
    assert_eq!(layout.logical_text,text);
    let rtl:Vec<_>=layout.clusters.iter().filter(|c|c.level%2==1)
        .map(|c|&text[c.logical_range.clone()]).filter(|s|!s.trim().is_empty()).collect();
    assert_eq!(rtl,vec!["\u{5d2}","\u{5d1}","\u{5d0}"]);
    assert!(layout.clusters.iter().any(|c|&text[c.logical_range.clone()]=="e\u{301}"));
    assert!(layout.clusters.windows(2).all(|pair|pair[0].x+pair[0].advance<=pair[1].x));
    assert!(layout.glyphs.iter().any(|g|!g.path.elements().is_empty()));
    assert!(layout.glyphs.iter().all(|g|g.face<layout.faces.len()&&g.x.is_finite()&&g.y.is_finite()&&g.scale>0.0));
    let report=plan.checked_usage().unwrap();assert_eq!(report["usedAliases"].as_array().unwrap().len(),2);
    drop(plan);
    assert!(layout.faces.iter().any(|face|face.family()=="DejaVu Sans"));
}

#[test]
fn arabic_ligature_uses_one_complete_contextual_run_and_exact_glyph_path() {
    let plan=plan();let text="AV \u{644}\u{627} 12";
    let layout=plan.position_plain_label("Source Sans 3",400,false,text,12.0,false,usize::MAX,||false).unwrap();
    let glyphs:Vec<_>=layout.glyphs.iter().filter(|g|&text[g.logical_range.clone()]=="\u{644}\u{627}").collect();
    assert_eq!(glyphs.len(),1,"the actual lam-alef font ligature must not become per-character drawing");
    let glyph=glyphs[0];let face=&layout.faces[glyph.face];assert_eq!(face.family(),"DejaVu Sans");
    let (reference,_)=face.shape_directional_run("\u{644}\u{627}","AV "," 12",true,12.0).unwrap();
    assert_eq!(reference.len(),1);assert_eq!(reference[0].gid,glyph.gid);
    assert_eq!(face.checked_glyph_path(glyph.gid,usize::MAX).unwrap().elements(),glyph.path.elements());
}

#[test]
fn valid_zero_ink_spacing_keeps_advance_with_no_path_budget() {
    let plan=plan();
    let spaces=plan.position_plain_label("Source Sans 3",400,false,"   ",12.0,false,0,||false).unwrap();
    assert_eq!(spaces.logical_text,"   ");assert!(spaces.metrics.advance_width>0.0);
    assert!(spaces.glyphs.iter().all(|g|g.path.elements().is_empty()));
    let empty=plan.position_plain_label("Source Sans 3",400,false,"",12.0,false,0,||false).unwrap();
    assert!(empty.glyphs.is_empty()&&empty.clusters.is_empty());assert_eq!(empty.metrics.advance_width,0.0);
    assert!(empty.metrics.line_height>0.0);
}

#[test]
fn failed_outline_budget_releases_faces_without_publishing_usage() {
    let plan=plan();let held=plan.resolve_span("Source Sans 3",400,false,"Before",12.0).unwrap().face;
    let before=plan.checked_usage().unwrap();let references=Arc::strong_count(&held);
    assert!(matches!(plan.position_plain_label("Source Sans 3",400,false,"AV \u{5d0}",12.0,false,0,||false),
        Err(GlyphLayoutError::Outline(GlyphOutlineError::PathLimit))));
    assert_eq!(plan.checked_usage().unwrap(),before);assert_eq!(Arc::strong_count(&held),references);
}

#[test]
fn cancellation_after_outline_work_discards_unpublished_layout_and_usage() {
    let plan=plan();let held=plan.resolve_span("Source Sans 3",400,false,"Before",12.0).unwrap().face;
    let before=plan.checked_usage().unwrap();let references=Arc::strong_count(&held);let mut polls=0;
    let result=plan.position_plain_label("Source Sans 3",400,false,"abc",12.0,false,usize::MAX,||{polls+=1;polls==5});
    assert!(matches!(result,Err(GlyphLayoutError::Cancelled)));assert_eq!(polls,5);
    assert_eq!(plan.checked_usage().unwrap(),before);assert_eq!(Arc::strong_count(&held),references);
}

#[test]
fn unavailable_late_script_face_does_not_publish_earlier_runs() {
    let plan=plan();let before=plan.checked_usage().unwrap();
    assert!(matches!(plan.position_plain_label("Source Sans 3",400,false,"\u{5d0} A\u{10ffff}",12.0,false,usize::MAX,||false),
        Err(GlyphLayoutError::Measure(MeasureError::MissingGlyph))));
    assert_eq!(plan.checked_usage().unwrap(),before);
}
