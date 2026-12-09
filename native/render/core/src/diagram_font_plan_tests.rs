use super::*;
use crate::diagram_fonts::{alldoc_diagram_face_alias, alldoc_diagram_face_style, alldoc_diagram_measure_face, export_baseline};
use std::{ffi::CStr, path::PathBuf};
use zfm_office_fonts::managed::ManagedFont;

fn fixtures() -> (Snapshot, Value) {
    let mut bodies = Vec::new();
    let mut faces = Vec::new();
    for (file, weight, italic) in [("SourceSans3-Regular.ttf", 400, false), ("SourceSans3-Bold.ttf", 700, false),
        ("SourceSans3-It.ttf", 400, true), ("SourceSerif4-Regular.ttf", 400, false)] {
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../vendor/wordcraft/assets/fonts").join(file);
        let bytes = Arc::new(std::fs::read(path).unwrap());
        let sha = content_sha256(&bytes);
        let metadata = zfm_office_fonts::managed::inspect(&bytes).unwrap();
        faces.push(json!({"alias":format!("alldoc-font-{sha}"),"sha256":sha,"collectionIndex":0,
            "family":metadata["faces"][0]["family"],"weight":weight,"italic":italic,"axes":[],"origins":["MANAGED"]}));
        bodies.push(ManagedFont { sha256: sha, bytes });
    }
    bodies.sort_by(|a,b| a.sha256.cmp(&b.sha256));
    let generation = content_sha256(bodies.iter().map(|f| format!("{}\n",f.sha256)).collect::<String>().as_bytes());
    let payload = json!({"version":1,"generation":generation,"selectionPolicy":"css-real-face-v1",
        "fallbackFamilies":["Source Sans 3"],"familyAliases":[{"name":"Times-Roman","targets":["Source Serif 4"]}],"faces":faces});
    (Snapshot { generation, fonts: bodies }, payload)
}
fn envelope(payload: &Value) -> Vec<u8> {
    let payload = serde_json::to_string(payload).unwrap();
    serde_json::to_vec(&json!({"version":1,"fingerprint":content_sha256(payload.as_bytes()),"payload":payload})).unwrap()
}
fn plan() -> DiagramFontPlan {
    let (snapshot, payload) = fixtures();
    DiagramFontPlan::from_envelope(&snapshot, &envelope(&payload)).unwrap()
}

#[test]
fn real_face_choice_preserves_italic_and_reports_weight_substitution() {
    let plan = plan();
    let bold = plan.resolve_span("source sans 3",700,false,"Bold AV",12.0).unwrap();
    assert_eq!(bold.face.binding().weight,700);
    let middle = plan.resolve_span("Source Sans 3",500,false,"Medium",12.0).unwrap();
    assert_eq!(middle.face.binding().weight,400);
    let italic = plan.resolve_span("Source Sans 3",400,true,"Italic",12.0).unwrap();
    assert!(italic.face.binding().italic);
    let usage = plan.usage();
    let rows = usage["observations"].as_array().unwrap();
    let row = rows.iter().find(|r| r["requestedWeight"] == 500).unwrap();
    assert_eq!(row["faceMatch"],"DIFFERENT_REAL_WEIGHT");
    assert_eq!(row["syntheticBold"],false);
    assert_eq!(usage["scope"],"OBSERVED_DIAGRAM_SPANS");
}

#[test]
fn aliases_and_explicit_fallback_are_distinct_truthful_observations() {
    let plan = plan();
    let alias = plan.resolve_span("Times-Roman",400,false,"Document",12.0).unwrap();
    assert_eq!(alias.face.family(),"Source Serif 4");
    let fallback = plan.resolve_span("Uninstalled requested family",400,false,"Document",12.0).unwrap();
    assert_eq!(fallback.face.family(),"Source Sans 3");
    let usage = plan.usage();
    let rows = usage["observations"].as_array().unwrap();
    assert_eq!(rows.iter().find(|r| r["requestedFamily"] == "Times-Roman").unwrap()["familyMatch"],"ALIAS");
    assert_eq!(rows.iter().find(|r| r["requestedFamily"] == "Uninstalled requested family").unwrap()["familyMatch"],"SUBSTITUTE");
}

#[cfg(feature = "diagram-worker")]
#[test]
fn generic_sans_prefers_existing_bundled_face_before_unrelated_fallback() {
    let (snapshot, mut payload) = fixtures();
    payload["fallbackFamilies"] = json!(["Source Serif 4", "Source Sans 3"]);
    payload["selectionPolicy"] = json!("css-real-face-v2");
    assert!(DiagramFontPlan::from_envelope(&snapshot, &envelope(&payload)).is_err());
    let regular = payload["faces"].as_array_mut().unwrap().iter_mut().find(|face| {
        face["family"] == "Source Sans 3" && face["weight"] == 400 && face["italic"] == false
    }).unwrap();
    regular["origins"] = json!(["BUNDLED"]);
    let bundled_sha = regular["sha256"].as_str().unwrap().to_owned();
    payload["selectionPolicy"] = json!("css-real-face-v1");
    let prior = DiagramFontPlan::from_envelope(&snapshot, &envelope(&payload)).unwrap();
    payload["selectionPolicy"] = json!("css-real-face-v2");
    let active = DiagramFontPlan::from_envelope(&snapshot, &envelope(&payload)).unwrap();
    assert_ne!(prior.fingerprint(), active.fingerprint());

    let css = merman_render::text::font_families_for_host("sans-serif").unwrap();
    let literal = merman_render::text::font_families_for_host("'sans-serif'").unwrap();
    let generic = [(css[0].0.as_str(), css[0].1)];
    let named = [(literal[0].0.as_str(), literal[0].1)];
    let measure = |face: &ExactDiagramFace| face.measure("top bottom", 16.0);
    assert_eq!(prior.choose_font_stack_with(&generic, 400, false, false, measure).unwrap().face.family(), "Source Serif 4");
    let span = active.choose_font_stack_with(&generic, 400, false, false, measure).unwrap();
    assert_eq!(span.face.binding().sha256, bundled_sha);
    active.record_spans("sans-serif", 400, false, [&span]).unwrap();
    let usage = active.usage();
    assert_eq!(usage["observations"][0]["familyMatch"], "SUBSTITUTE");
    assert_eq!(usage["observations"][0]["origins"], json!(["BUNDLED"]));
    assert_eq!(active.choose_font_stack_with(&named, 400, false, false, measure).unwrap().face.family(), "Source Serif 4");
    assert_eq!(active.choose_font_stack_with(&generic, 700, false, false, measure).unwrap().face.family(), "Source Serif 4");
    let italic = active.choose_font_stack_with(&generic, 400, true, false, measure).unwrap();
    assert!(italic.face.binding().italic);
    assert_ne!(italic.face.binding().sha256, bundled_sha);
    let serif_first = merman_render::text::font_families_for_host("serif, sans-serif").unwrap();
    let serif_first: Vec<_> = serif_first.iter().map(|(name, generic)| (name.as_str(), *generic)).collect();
    assert_eq!(active.choose_font_stack_with(&serif_first, 400, false, false, measure).unwrap().face.family(), "Source Serif 4");
    let authored = [generic[0], ("Source Serif 4", false)];
    let named_span = active.choose_font_stack_with(&authored, 400, false, false, measure).unwrap();
    assert_eq!(named_span.family_match, "EXACT_NAME");
    assert_eq!(named_span.face.family(), "Source Serif 4");

    let covered = active.choose_font_stack_with(&generic, 400, false, false, |face| {
        if face.binding().sha256 == bundled_sha { Err(MeasureError::MissingGlyph) } else { measure(face) }
    }).unwrap();
    assert_eq!(covered.face.family(), "Source Serif 4");

    payload["familyAliases"].as_array_mut().unwrap().push(json!({"name":"sans-serif", "targets":["Source Serif 4"]}));
    let configured = DiagramFontPlan::from_envelope(&snapshot, &envelope(&payload)).unwrap();
    let alias = configured.choose_font_stack_with(&generic, 400, false, false, measure).unwrap();
    assert_eq!(alias.family_match, "ALIAS");
    assert_eq!(alias.face.family(), "Source Serif 4");
}

#[test]
fn real_weight_order_matches_css_400_500_and_outer_ranges() {
    fn pick(want:u16, available:&[u16])->u16 { *available.iter().min_by_key(|&&v|weight_rank(want,v)).unwrap() }
    assert_eq!(pick(400,&[300,500,700]),500);
    assert_eq!(pick(450,&[400,500,600]),500);
    assert_eq!(pick(500,&[400,600,700]),400);
    assert_eq!(pick(300,&[200,400]),200);
    assert_eq!(pick(600,&[500,700]),700);
}

#[test]
fn plan_rejects_changed_payload_generation_metadata_and_unavailable_style() {
    let (snapshot, mut payload) = fixtures();
    let mut wire:Value = serde_json::from_slice(&envelope(&payload)).unwrap();
    wire["payload"] = Value::String(wire["payload"].as_str().unwrap().replace("Times-Roman","Changed"));
    assert!(DiagramFontPlan::from_envelope(&snapshot,&serde_json::to_vec(&wire).unwrap()).is_err());
    payload["generation"] = Value::String("0".repeat(64));
    assert!(DiagramFontPlan::from_envelope(&snapshot,&envelope(&payload)).is_err());
    payload["generation"] = Value::String(snapshot.generation.clone());
    payload["faces"][0]["family"] = Value::String("Forged family".into());
    assert!(DiagramFontPlan::from_envelope(&snapshot,&envelope(&payload)).is_err());
    let (snapshot,mut payload)=fixtures();
    payload["faces"].as_array_mut().unwrap().retain(|v|v["italic"]==false);
    let plan=DiagramFontPlan::from_envelope(&snapshot,&envelope(&payload)).unwrap();
    assert!(matches!(plan.resolve_span("Source Sans 3",400,true,"text",12.0),Err(MeasureError::NoMatchingFace)));
    assert!(matches!(plan.resolve_span("Source Sans 3",400,false,"\u{10ffff}",12.0),Err(MeasureError::MissingGlyph)));
}

#[test]
fn captured_slant_substitution_tries_the_whole_requested_stack_and_keeps_probes_private() {
    let plan = plan();
    let stack = [("Source Serif 4", false), ("Source Sans 3", false)];
    let measure = |face: &ExactDiagramFace| face.measure("Readable", 12.0);
    let exact = plan.choose_font_stack_with(&stack, 400, true, true, measure).unwrap();
    assert_eq!(exact.face.family(), "Source Sans 3");
    assert!(exact.face.intrinsic_style().1);
    let fallback = plan.choose_font_stack_with(&stack[..1], 400, true, true, measure).unwrap();
    assert_eq!(fallback.face.binding(), exact.face.binding(), "a real italic fallback family beats the named upright face");

    let mut tried = Vec::new();
    let upright = plan.choose_font_stack_with(&stack, 400, true, true, |face| {
        tried.push(face.binding().italic);
        if face.binding().italic { Err(MeasureError::MissingGlyph) } else { measure(face) }
    }).unwrap();
    assert_eq!(tried, [true, false]);
    assert_eq!(upright.face.family(), "Source Serif 4");
    assert!(!upright.face.intrinsic_style().1);
    assert_eq!(upright.metrics, measure(&upright.face).unwrap());

    tried.clear();
    let invalid = plan.choose_font_stack_with(&stack, 400, true, true, |face| {
        tried.push(face.binding().italic);
        Err(MeasureError::InvalidMetrics)
    });
    assert!(matches!(invalid, Err(MeasureError::InvalidMetrics)));
    assert_eq!(tried, [true]);
    assert!(matches!(plan.choose_font_stack_with(&stack, 400, true, true, |face| face.measure("\u{10ffff}", 12.0)),
        Err(MeasureError::MissingGlyph)));
    assert_eq!(plan.usage()["observations"], json!([]));

    plan.record_spans("Source Serif 4", 400, true, [&upright]).unwrap();
    let combined = plan.choose_font_stack_with(&stack, 500, true, true, |face| {
        if face.binding().italic { Err(MeasureError::MissingGlyph) } else { measure(face) }
    }).unwrap();
    plan.record_spans("Source Serif 4", 500, true, [&combined]).unwrap();
    let usage = plan.checked_usage().unwrap();
    for (index, expected) in ["DIFFERENT_REAL_SLANT", "DIFFERENT_REAL_WEIGHT_AND_SLANT"].into_iter().enumerate() {
        let row = &usage["observations"][index];
        assert_eq!(row["faceMatch"], expected);
        assert_eq!(row["familyMatch"], "EXACT_NAME");
        assert_eq!(row["requestedItalic"], true);
        assert_eq!(row["resolvedItalic"], false);
        assert_eq!(row["intrinsicItalic"], false);
        assert_eq!(row["syntheticItalic"], false);
    }
}

#[test]
fn captured_slant_substitution_exhausts_actual_italic_siblings_after_existing_candidates() {
    let (mut snapshot, mut payload) = fixtures();
    for (bytes, weight) in [
        (include_bytes!("../../vendor/wordcraft/assets/fonts/SourceSerif4-It.ttf").as_slice(), 400),
        (include_bytes!("../../vendor/wordcraft/assets/fonts/SourceSerif4-BoldIt.ttf").as_slice(), 700),
    ] {
        let sha = content_sha256(bytes);
        payload["faces"].as_array_mut().unwrap().push(json!({"alias":format!("alldoc-font-{sha}"),
            "sha256":sha,"collectionIndex":0,"family":"Source Serif 4","weight":weight,"italic":true,
            "axes":[],"origins":["MANAGED"]}));
        snapshot.fonts.push(ManagedFont { sha256: sha, bytes: Arc::new(bytes.to_vec()) });
    }
    snapshot.fonts.sort_by(|a,b| a.sha256.cmp(&b.sha256));
    snapshot.generation = content_sha256(snapshot.fonts.iter().map(|font| format!("{}\n", font.sha256))
        .collect::<String>().as_bytes());
    payload["generation"] = json!(snapshot.generation);
    let plan = DiagramFontPlan::from_envelope(&snapshot, &envelope(&payload)).unwrap();
    let stack = [("Source Serif 4", false), ("Source Sans 3", false)];
    let mut tested = Vec::new();
    let legacy_preferred = plan.choose_font_stack_with(&stack, 400, true, true, |face| {
        if face.family() == "Source Serif 4" && face.binding().weight == 400 { return Err(MeasureError::MissingGlyph); }
        face.measure("Readable", 12.0)
    }).unwrap();
    assert_eq!(legacy_preferred.face.family(), "Source Sans 3");
    let alternate = plan.choose_font_stack_with(&stack, 400, true, true, |face| {
        tested.push((face.family().to_owned(), face.binding().weight, face.binding().italic));
        if face.binding().italic && face.binding().weight == 400 { return Err(MeasureError::MissingGlyph); }
        face.measure("Readable", 12.0)
    }).unwrap();
    assert_eq!(tested, [("Source Serif 4".to_owned(), 400, true), ("Source Sans 3".to_owned(), 400, true),
        ("Source Serif 4".to_owned(), 700, true)]);
    assert!(alternate.face.intrinsic_style().1);
    assert_eq!(alternate.face.binding().weight, 700);
}

#[test]
fn captured_slant_substitution_does_not_relabel_intrinsic_italic_as_upright() {
    let (snapshot, mut payload) = fixtures();
    let mut configured = payload["faces"].as_array().unwrap().iter()
        .find(|entry| entry["italic"] == true).unwrap().clone();
    configured["italic"] = json!(false);
    configured["origins"] = json!(["SYSTEM"]);
    configured["systemInstance"] = json!({"source":"ANDROID_FONT_CONFIG","collectionIndex":0,
        "weight":400,"italic":false,"axes":[]});
    payload["faces"] = json!([configured]);
    payload["familyAliases"] = json!([]);
    let plan = DiagramFontPlan::from_envelope(&snapshot, &envelope(&payload)).unwrap();
    let stack = [("Source Sans 3", false)];
    let measured = |face: &ExactDiagramFace| face.measure("Example", 12.0);
    assert!(plan.choose_font_stack_with(&stack, 400, false, true, measured).unwrap().face.intrinsic_style().1);
    assert!(matches!(plan.choose_font_stack_with(&stack, 400, true, true, measured), Err(MeasureError::NoMatchingFace)));
}

#[test]
fn identical_body_origins_remain_ambiguous_and_observation_set_is_bounded() {
    let (snapshot,mut payload)=fixtures();
    payload["faces"][0]["origins"]=json!(["BUNDLED","MANAGED"]);
    let plan=DiagramFontPlan::from_envelope(&snapshot,&envelope(&payload)).unwrap();
    for index in 0..MAX_OBSERVATIONS+1 { plan.resolve_span(&format!("Missing-{index}"),400,false,"text",12.0).unwrap(); }
    let usage=plan.usage();
    assert_eq!(usage["observations"].as_array().unwrap().len(),MAX_OBSERVATIONS);
    assert_eq!(usage["truncated"],true);
    assert!(usage["observations"].as_array().unwrap().iter().all(|v|v["origins"]==json!(["BUNDLED","MANAGED"])));
    assert_eq!(usage["usedAliases"].as_array().unwrap().len(),1);
    let later=plan.resolve_span("Times-Roman",400,false,"Later distinct face",12.0).unwrap();
    let usage=plan.usage();
    assert_eq!(usage["observations"].as_array().unwrap().len(),MAX_OBSERVATIONS);
    let aliases=usage["usedAliases"].as_array().unwrap();
    assert_eq!(aliases.len(),2);
    assert!(aliases.windows(2).all(|p|p[0].as_str()<p[1].as_str()));
    assert!(aliases.iter().any(|v|v.as_str()==Some(later.face.binding().alias.as_str())));
}

#[test]
fn c_style_accessor_reports_selected_real_face_and_leaves_outputs_on_failure() {
    let plan=plan();
    for (requested,italic,actual) in [(400,false,400),(500,false,400),(700,false,700),(400,true,400)] {
        let selected=plan.resolve_span("Source Sans 3",requested,italic,"Actual style",12.0).unwrap();
        let mut weight=9999u32;let mut is_italic=255u8;
        assert_eq!(unsafe { alldoc_diagram_face_style(Arc::as_ptr(&selected.face),&mut weight,&mut is_italic) },0);
        assert_eq!(weight,actual);assert_eq!(is_italic,u8::from(italic));
    }
    let selected=plan.resolve_span("Source Sans 3",400,false,"Regular",12.0).unwrap();
    let mut weight=9999u32;let mut italic=255u8;
    assert_eq!(unsafe { alldoc_diagram_face_style(std::ptr::null(),&mut weight,&mut italic) },MeasureError::InvalidArgument as i32);
    assert_eq!((weight,italic),(9999,255));
    assert_eq!(unsafe { alldoc_diagram_face_style(Arc::as_ptr(&selected.face),std::ptr::null_mut(),&mut italic) },MeasureError::InvalidArgument as i32);
    assert_eq!(italic,255);
    assert_eq!(unsafe { alldoc_diagram_face_style(Arc::as_ptr(&selected.face),&mut weight,std::ptr::null_mut()) },MeasureError::InvalidArgument as i32);
    assert_eq!(weight,9999);
}

#[test]
fn retained_c_span_survives_plan_drop_until_last_cleanup_release() {
    let plan=plan(); let family=b"Source Sans 3";let text=b"AV span";
    let mut face=std::ptr::null();let mut metrics=TextMetrics::default();
    let status=unsafe { alldoc_diagram_resolve_span(&plan,family.as_ptr(),family.len(),400,0,
        text.as_ptr(),text.len(),12.0,&mut face,&mut metrics) };
    assert_eq!(status,0);assert!(!face.is_null());
    unsafe { alldoc_diagram_retain_face(face); }
    drop(plan);
    let mut again=TextMetrics::default();
    assert_eq!(unsafe { alldoc_diagram_measure_face(face,text.as_ptr(),text.len(),12.0,&mut again) },0);
    assert_eq!(metrics,again);
    assert!(unsafe { CStr::from_ptr(alldoc_diagram_face_alias(face)) }.to_str().unwrap().starts_with("alldoc-font-"));
    unsafe { alldoc_diagram_release_face(face);alldoc_diagram_release_face(face); }
}

#[test]
fn encoded_usage_bound_keeps_late_aliases_after_large_diagnostics_truncate() {
    let plan=plan();
    for index in 0..MAX_OBSERVATIONS+1 {
        let family=format!("{index:03}{}", "\\\"".repeat(254));
        plan.resolve_span(&family,400,false,"Readable",12.0).unwrap();
    }
    let later=plan.resolve_span("Source Sans 3",400,true,"Italic after truncation",12.0).unwrap();
    let usage=plan.checked_usage().unwrap();
    assert_eq!(usage["truncated"],true);
    assert!(usage["observations"].as_array().unwrap().len()<MAX_OBSERVATIONS);
    assert!(serde_json::to_vec(&usage).unwrap().len()<=MAX_USAGE_BYTES);
    assert!(usage["usedAliases"].as_array().unwrap().iter().any(|v|v.as_str()==Some(later.face.binding().alias.as_str())));
}

#[test]
fn configured_system_tuple_is_explicit_and_does_not_rewrite_font_coordinates() {
    // Protocol fixture: configured style metadata differs from the actual regular
    // font's attributes. This does not claim an Android inventory observation.
    let (snapshot,mut payload)=fixtures();
    let mut configured=payload["faces"][0].clone();
    configured["alias"]=Value::String(format!("alldoc-font-{}",content_sha256(b"configured-instance-fixture")));
    configured["weight"]=json!(450);configured["origins"]=json!(["MANAGED","SYSTEM"]);
    configured["systemInstance"]=json!({"source":"ANDROID_FONT_CONFIG","collectionIndex":0,"weight":450,"italic":false,"axes":[]});
    payload["faces"].as_array_mut().unwrap().push(configured.clone());
    let plan=DiagramFontPlan::from_envelope(&snapshot,&envelope(&payload)).unwrap();
    let regular=plan.resolve_span("Source Sans 3",400,false,"Same glyphs",12.0).unwrap();
    let configured=plan.resolve_span("Source Sans 3",450,false,"Same glyphs",12.0).unwrap();
    assert_eq!(regular.metrics,configured.metrics);
    let usage=plan.usage();
    let row=usage["observations"].as_array().unwrap().iter().find(|v|v["requestedWeight"]==450).unwrap();
    assert_eq!(row["resolvedWeight"],450);assert_eq!(row["intrinsicWeight"],400.0);
    assert_eq!(row["styleSource"],"ANDROID_FONT_CONFIG");
    let last=payload["faces"].as_array().unwrap().len()-1;
    payload["faces"][last]["systemInstance"]["weight"]=json!(500);
    assert!(DiagramFontPlan::from_envelope(&snapshot,&envelope(&payload)).is_err());
    payload["faces"][last]["systemInstance"]["weight"]=json!(450);
    payload["faces"][last]["origins"]=json!(["MANAGED"]);
    assert!(DiagramFontPlan::from_envelope(&snapshot,&envelope(&payload)).is_err());
    payload["faces"][last]["origins"]=json!(["SYSTEM"]);
    payload["faces"][last]["axes"]=json!([{"tag":"wght","value":450.0}]);
    payload["faces"][last]["systemInstance"]["axes"]=payload["faces"][last]["axes"].clone();
    assert!(DiagramFontPlan::from_envelope(&snapshot,&envelope(&payload)).is_err(),"proof must not admit an absent axis");
}

struct Scratch(PathBuf);
impl Scratch {
    fn new()->Self {
        static NEXT:std::sync::atomic::AtomicU64=std::sync::atomic::AtomicU64::new(0);
        let root=std::env::current_dir().unwrap().join(".tmp").join(format!("diagram-baseline-{}-{}",std::process::id(),NEXT.fetch_add(1,std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir_all(root.parent().unwrap()).unwrap();std::fs::create_dir(&root).unwrap();Self(root)
    }
}
impl Drop for Scratch { fn drop(&mut self) { let _=std::fs::remove_dir_all(&self.0); } }
#[test]
fn baseline_export_reuses_linked_bytes_and_is_admissible_without_downloads() {
    let scratch=Scratch::new();export_baseline(&scratch.0).unwrap();
    let value:Value=serde_json::from_slice(&std::fs::read(scratch.0.join("baseline.json")).unwrap()).unwrap();
    assert_eq!(value["origin"],"BUNDLED");
    assert_eq!(value["metadata"]["faces"][0]["family"],"Source Sans 3");
    let bytes=std::fs::read(scratch.0.join(value["file"].as_str().unwrap())).unwrap();
    assert_eq!(bytes,wordcraft_fonts::bundled()[0]);
    assert_eq!(content_sha256(&bytes),value["sha256"]);
    let sha=value["sha256"].as_str().unwrap();let generation=content_sha256(format!("{sha}\n").as_bytes());
    let manifest=scratch.0.join("manifest.tsv");
    std::fs::write(&manifest,format!("ALLDOC-FONTS\t1\n{generation}\n{sha}\t{}\t{sha}.ttf\n",bytes.len())).unwrap();
    let snapshot=zfm_office_fonts::managed::load_snapshot(&manifest,&generation).unwrap();
    assert_eq!(snapshot.fonts.len(),1);
    assert!(export_baseline(&scratch.0).is_err(),"must not overwrite an existing owned export");
}
