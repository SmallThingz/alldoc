use super::*;
use crate::diagram_fonts::content_sha256;
use serde_json::json;
use zfm_office_fonts::managed::{ManagedFont,Snapshot};

fn plan()->DiagramFontPlan {
    let mut bodies=Vec::new();let mut faces=Vec::new();
    for file in ["SourceSans3-Regular.ttf","JetBrainsMono-Regular.ttf"] {
        let path=std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../vendor/wordcraft/assets/fonts").join(file);
        let bytes=Arc::new(std::fs::read(path).unwrap());let sha=content_sha256(&bytes);
        let metadata=zfm_office_fonts::managed::inspect(&bytes).unwrap();
        faces.push(json!({"alias":format!("alldoc-font-{sha}"),"sha256":sha,"collectionIndex":0,
            "family":metadata["faces"][0]["family"],"weight":400,"italic":false,"axes":[],"origins":["MANAGED"]}));
        bodies.push(ManagedFont { sha256:sha,bytes });
    }
    bodies.sort_by(|a,b|a.sha256.cmp(&b.sha256));
    let generation=content_sha256(bodies.iter().map(|f|format!("{}\n",f.sha256)).collect::<String>().as_bytes());
    let payload=serde_json::to_string(&json!({"version":1,"generation":generation,"selectionPolicy":"css-real-face-v1",
        "fallbackFamilies":["JetBrains Mono"],"familyAliases":[],"faces":faces})).unwrap();
    let wire=serde_json::to_vec(&json!({"version":1,"fingerprint":content_sha256(payload.as_bytes()),"payload":payload})).unwrap();
    DiagramFontPlan::from_envelope(&Snapshot { generation,fonts:bodies },&wire).unwrap()
}
// Both are ordinary characters in the existing fonts. Source Sans has barred b;
// JetBrains Mono has modifier double prime. Neither face alone covers this span.
const MIXED:&str="AV office e\u{301} \u{180} \u{2ba} done";

#[test]
fn selected_text_retains_whole_and_mixed_run_clusters_from_the_painted_shape() {
    let plan = plan();
    for text in ["office e\u{301}", MIXED] {
        let ordinary = plan.resolve_text("Source Sans 3", 400, false, text, 12.0).unwrap();
        let source = plan.resolve_interactive_text("Source Sans 3", 400, false, text, 12.0, 8192, 8192).unwrap();
        let mut elements = usize::MAX;
        let outlines = source.outline_runs(&mut elements, ||false).unwrap();
        let selected = &source.layout;
        let mut base = 0usize;
        let mut rows = Vec::new();
        for (run, outline) in outlines.iter().enumerate() {
            assert_eq!(outline.logical_text, text[selected.runs[run].range.clone()]);
            assert!(Arc::ptr_eq(&outline.faces[0], &selected.runs[run].face));
            for cluster in &outline.clusters {
                rows.push(selected_text_hits::TextHitCluster { run, bytes: base+cluster.logical_range.start..base+cluster.logical_range.end,
                    x:cluster.x, advance:cluster.advance });
            }
            base += outline.logical_text.len();
        }
        assert_eq!(source.retained_counts().0,rows.len());
        assert!(source.outline_runs(&mut 0, ||false).is_err());
        assert!(matches!(source.outline_runs(&mut elements, ||true),Err(crate::diagram_glyph_layout::GlyphLayoutError::Cancelled)));
        assert_eq!(ordinary.metrics.advance_width, selected.metrics.advance_width);
        assert_eq!(ordinary.runs.len(), selected.runs.len());
        let mut end = 0;
        for hit in &rows {
            let owned = &selected.runs[hit.run];
            assert_eq!(hit.bytes.start, end);
            assert!(owned.range.start <= hit.bytes.start && hit.bytes.end <= owned.range.end);
            assert!(Arc::ptr_eq(&owned.face, &ordinary.runs[hit.run].face));
            end = hit.bytes.end;
        }
        assert_eq!(end, text.len());
        assert!(rows.iter().any(|row| &text[row.bytes.clone()] == "e\u{301}"));
        for (index, run) in selected.runs.iter().enumerate() {
            let mut hits = rows.iter().filter(|row| row.run == index);
            let first = hits.next().unwrap(); assert_eq!(first.x, 0.0);
            let last = hits.last().unwrap_or(first);
            assert!((last.x + last.advance - run.metrics.advance_width).abs() < 1e-10);
        }
        let limited = plan.resolve_interactive_text("Source Sans 3", 400, false, text, 12.0, 1, 8192).unwrap();
        assert_eq!(limited.layout.metrics.advance_width, ordinary.metrics.advance_width);
        assert!(matches!(limited.source, Err(selected_text_hits::TextHitOmission::ResourceLimit)));
    }
}

#[test]
fn mixed_ltr_preserves_graphemes_merges_runs_and_positions_real_shaped_widths() {
    let plan=plan();
    assert!(matches!(plan.resolve_span("Source Sans 3",400,false,MIXED,12.0),Err(MeasureError::MissingGlyph)),"fixture must require more than one actual font");
    let layout=plan.resolve_text("Source Sans 3",400,false,MIXED,12.0).unwrap();
    assert_eq!(layout.text,MIXED);assert_eq!(layout.runs.len(),3);
    let mut end=0;let mut width=0.0;
    for run in &layout.runs {
        assert_eq!(run.range.start,end);assert_eq!(run.x,width);
        assert_eq!(run.text.to_str().unwrap(),&MIXED[run.range.clone()]);
        assert_eq!(run.metrics,run.face.measure_ltr_run(&MIXED[run.range.clone()],&MIXED[..run.range.start],&MIXED[run.range.end..],12.0).unwrap());
        assert!(MIXED.grapheme_indices(true).any(|(start,_)|start==run.range.start));
        end=run.range.end;width+=run.metrics.advance_width;
    }
    assert_eq!(end,MIXED.len());assert_eq!(width,layout.metrics.advance_width);
    assert_eq!(layout.runs[0].face.family(),"Source Sans 3");
    assert_eq!(layout.runs[1].face.family(),"JetBrains Mono");
    assert!(layout.runs[0].text.to_str().unwrap().contains("office e\u{301}"),"kerning/ligature text stays a merged shaped run");
    let used=plan.checked_usage().unwrap();assert_eq!(used["usedAliases"].as_array().unwrap().len(),2);
}

#[test]
fn single_face_and_empty_span_keep_the_existing_metrics_contract() {
    let plan=plan();
    for text in ["AV office",""] {
        let old=plan.resolve_span("Source Sans 3",400,false,text,12.0).unwrap();
        let layout=plan.resolve_text("Source Sans 3",400,false,text,12.0).unwrap();
        assert_eq!(layout.metrics,old.metrics);assert_eq!(layout.runs.len(),1);
        assert_eq!(layout.runs[0].range,0..text.len());assert_eq!(layout.runs[0].x,0.0);
        assert_eq!(layout.runs[0].text.to_str().unwrap(),text);
        assert!(layout.metrics.line_height>0.0);
    }
}

#[test]
fn mixed_bidi_and_complex_script_fail_without_claiming_run_painter_support() {
    let plan=plan();
    assert!(matches!(plan.resolve_text("Source Sans 3",400,false,&format!("{MIXED} \u{5d0}"),12.0),Err(MeasureError::UnsupportedMixedDirection)));
    assert!(matches!(plan.resolve_text("Source Sans 3",400,false,&format!("{MIXED} \u{915}"),12.0),Err(MeasureError::UnsupportedMixedScript)));
}

#[test]
fn failed_mixed_layout_does_not_publish_probed_font_usage() {
    let plan=plan();
    plan.resolve_span("Source Sans 3",400,false,"Existing successful span",12.0).unwrap();
    let before=plan.checked_usage().unwrap();
    let missing=format!("{MIXED} \u{10ffff}");
    assert!(matches!(plan.resolve_text("Source Sans 3",400,false,&missing,12.0),Err(MeasureError::MissingGlyph)));
    assert_eq!(plan.checked_usage().unwrap(),before,"unsuccessful mixed layout must not publish its fallback probes");
}

#[test]
fn c_text_layout_owns_run_strings_and_faces_through_final_cleanup() {
    let plan=plan();let family=b"Source Sans 3";let mut layout=std::ptr::null();let mut metrics=TextMetrics::default();
    assert_eq!(unsafe { alldoc_diagram_resolve_text(&plan,family.as_ptr(),family.len(),400,0,MIXED.as_ptr(),MIXED.len(),12.0,&mut layout,&mut metrics) },0);
    unsafe { alldoc_diagram_retain_text(layout); }
    drop(plan);
    assert_eq!(unsafe { alldoc_diagram_text_run_count(layout) },3);
    for index in 0..3 {
        let mut view=std::mem::MaybeUninit::uninit();
        assert_eq!(unsafe { alldoc_diagram_text_run_at(layout,index,view.as_mut_ptr()) },0);
        let view=unsafe { view.assume_init() };
        let text=unsafe { std::ffi::CStr::from_ptr(view.text) }.to_str().unwrap();
        assert_eq!(text,&MIXED[view.byte_start..view.byte_start+view.byte_length]);
        assert!(!view.face.is_null());
    }
    unsafe { alldoc_diagram_release_text(layout);alldoc_diagram_release_text(layout); }
}

#[test]
fn failed_c_text_resolution_leaves_both_outputs_untouched() {
    let plan=plan();let family=b"Source Sans 3";let invalid=[0xff];
    let sentinel=std::ptr::dangling::<DiagramTextLayout>();let mut layout=sentinel;
    let original=TextMetrics { advance_width:-1.0,ascent:-2.0,descent:-3.0,line_height:-4.0 };let mut metrics=original;
    assert_eq!(unsafe { alldoc_diagram_resolve_text(&plan,family.as_ptr(),family.len(),400,0,invalid.as_ptr(),invalid.len(),12.0,&mut layout,&mut metrics) },MeasureError::InvalidText as i32);
    assert_eq!(layout,sentinel);assert_eq!(metrics,original);
}

#[test]
fn selected_outline_abi_owns_whole_mixed_label_at_fractional_scale() {
    use crate::diagram_label_abi::*;
    use std::ptr;
    let plan = plan();
    let family = "Source Sans 3";
    let mut label = ptr::null();
    let mut metrics = TextMetrics::default();
    unsafe {
        assert_eq!(alldoc_diagram_resolve_selectable_label(&plan, family.as_ptr(), family.len(),
            400, 0, MIXED.as_ptr(), MIXED.len(), 12.37, 0, 0, 0, 8192, 8192, &mut label, &mut metrics), 0);
        let text = &*alldoc_diagram_label_text(label);
        assert_eq!(text.runs.len(), 3);
        let mut runs = ptr::null_mut();
        let mut remaining = usize::MAX;
        assert_eq!(alldoc_diagram_selected_outlines(label, &mut remaining, usize::MAX, &mut runs), 0);
        let mut all_elements = 0;
        let mut first_bytes = 0;
        for (index, run) in text.runs.iter().enumerate() {
            let outlined = alldoc_diagram_selected_outline_at(runs, index);
            assert_eq!(alldoc_diagram_label_kind(outlined), 2);
            let mut x = 0.0;
            for i in 0..alldoc_diagram_label_cluster_count(outlined) {
                let mut row = std::mem::MaybeUninit::uninit();
                assert_eq!(alldoc_diagram_label_cluster_at(outlined, i, row.as_mut_ptr()), 0);
                let row = row.assume_init();
                assert_eq!(row.x, x);
                x += row.advance;
            }
            assert_eq!(x, run.metrics.advance_width);
            let (mut elements, mut bytes) = (0, 0);
            assert_eq!(alldoc_diagram_label_path_usage(outlined, &mut elements, &mut bytes), 0);
            assert!(elements > 0 && bytes > 0);
            if index == 0 { first_bytes = bytes; }
            all_elements += elements;
        }
        assert_eq!(usize::MAX - remaining, all_elements);
        alldoc_diagram_release_selected_outlines(runs);
        let sentinel = ptr::dangling_mut();
        let mut failed = sentinel;
        let mut failed_work = all_elements + 17;
        // Only the first of three returned real-font runs fits this byte allowance.
        // The later serialization rejection still pays for every prepared glyph.
        assert_eq!(alldoc_diagram_selected_outlines(label, &mut failed_work, first_bytes, &mut failed), 15);
        assert_eq!(failed_work, 17);
        assert_eq!(failed, sentinel);
        // The path drawer has no partial error-cost result; even the first
        // unrepresentable draw conservatively consumes the remaining allowance.
        let mut tiny_work = 1;
        assert_eq!(alldoc_diagram_selected_outlines(label, &mut tiny_work, usize::MAX, &mut failed), 15);
        assert_eq!(tiny_work, 0);
        assert_eq!(failed, sentinel);
        assert_eq!((*alldoc_diagram_label_text(label)).text, MIXED);
        alldoc_diagram_release_label(label);
    }
}
