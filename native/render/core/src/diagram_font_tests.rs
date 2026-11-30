use super::*;
use std::ffi::CStr;
use zfm_office_fonts::managed::ManagedFont;

const SOURCE_SANS_SHA: &str = "4644c81b86ec9caaa76b634889968ed3c4f4f52f054855933acc7c2b21e53b0f";
const SOURCE_SANS_GENERATION: &str = "4f50e709f1e3b4de4b3367419dbdf6ea1acd60b20ece493f5595d4564c35cdc7";

fn snapshot() -> Snapshot {
    let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../vendor/wordcraft/assets/fonts/SourceSans3-Regular.ttf");
    Snapshot { generation: SOURCE_SANS_GENERATION.into(), fonts: vec![ManagedFont {
        sha256: SOURCE_SANS_SHA.into(), bytes: Arc::new(std::fs::read(path).expect("existing Source Sans fixture")),
    }] }
}
fn binding() -> ExactFaceBinding {
    ExactFaceBinding { generation: SOURCE_SANS_GENERATION.into(), alias: "alldoc-font-regular-0".into(),
        sha256: SOURCE_SANS_SHA.into(), collection_index: 0, axes: vec![], weight: 400, italic: false }
}
fn face() -> ExactDiagramFace { ExactDiagramFace::from_snapshot(&snapshot(), binding()).unwrap() }

#[test]
fn exact_face_uses_shaped_kerning_and_ligatures_instead_of_character_estimates() {
    let face = face();
    let text = "AV office";
    let glyphs = wordcraft_fonts::shape(&face.face, text, &[], |c| c).unwrap();
    assert!(glyphs.len() < text.chars().count(), "fixture must actually exercise a ligature");
    let raw_width: f64 = text.chars().map(|c| face.face.advance(face.face.glyph_for(c))).sum();
    let measured = face.measure(text, face.face.units_per_em()).unwrap();
    assert!((measured.advance_width - raw_width).abs() > 0.5, "fixture must exercise shaping changes");
    assert_eq!(measured.advance_width, glyphs.iter().map(|g| f64::from(g.x_advance)).sum::<f64>());
}

#[test]
fn metric_scaling_preserves_composed_mark_width_and_separate_font_extents() {
    let face = face();
    let normal = face.measure("e\u{301}", 12.0).unwrap();
    let composed = face.measure("\u{e9}", 12.0).unwrap();
    assert!((normal.advance_width - composed.advance_width).abs() < 0.001);
    let large = face.measure("e\u{301}", 24.0).unwrap();
    assert_eq!(large.advance_width, normal.advance_width * 2.0);
    assert_eq!(large.ascent, normal.ascent * 2.0);
    assert_eq!(large.descent, normal.descent * 2.0);
    assert!(normal.ascent > 0.0 && normal.descent > 0.0);
    assert!((normal.line_height - normal.ascent - normal.descent).abs() < 1e-9);
    let empty = face.measure("", 12.0).unwrap();
    assert_eq!(empty.advance_width, 0.0);
    assert_eq!(empty.line_height, normal.line_height);
}

#[test]
fn exact_binding_rejects_other_generations_indices_axes_and_synthetic_styles() {
    let snapshot = snapshot();
    let mut wrong = binding(); wrong.generation = "0".repeat(64);
    assert!(matches!(ExactDiagramFace::from_snapshot(&snapshot, wrong), Err(MeasureError::IdentityMismatch)));
    let mut wrong = binding(); wrong.sha256 = "0".repeat(64);
    assert!(matches!(ExactDiagramFace::from_snapshot(&snapshot, wrong), Err(MeasureError::IdentityMismatch)));
    let mut wrong = binding(); wrong.collection_index = 1;
    assert!(matches!(ExactDiagramFace::from_snapshot(&snapshot, wrong), Err(MeasureError::UnsupportedFace)));
    for (weight, italic) in [(700, false), (400, true)] {
        let mut wrong = binding(); wrong.weight = weight; wrong.italic = italic;
        assert!(matches!(ExactDiagramFace::from_snapshot(&snapshot, wrong), Err(MeasureError::UnsupportedFace)));
    }
    for value in [400.0, f32::NAN] {
        let mut wrong = binding(); wrong.axes = vec![(*b"wght", value)];
        assert!(matches!(ExactDiagramFace::from_snapshot(&snapshot, wrong), Err(MeasureError::UnsupportedFace)));
    }
}

#[test]
fn unsupported_text_never_returns_an_estimated_success() {
    let face = face();
    assert_eq!(face.face.glyph_for('\u{10ffff}'), 0, "fixture must lack the selected scalar");
    assert_eq!(face.measure("known \u{10ffff}", 12.0), Err(MeasureError::MissingGlyph));
    for text in ["two\nlines", "tab\tstop", "paragraph\u{2029}break"] {
        assert_eq!(face.measure(text, 12.0), Err(MeasureError::InvalidText));
    }
    for size in [f64::NAN, f64::INFINITY, 0.0, -1.0] {
        assert_eq!(face.measure("text", size), Err(MeasureError::InvalidArgument));
    }
    assert_eq!(face.measure(&"a".repeat(MAX_LABEL_BYTES + 1), 12.0), Err(MeasureError::InvalidText));
}

#[test]
fn retained_face_and_alias_outlive_the_snapshot_container() {
    let snapshot = snapshot();
    let retained = ExactDiagramFace::from_snapshot(&snapshot, binding()).unwrap();
    let expected = retained.measure("kept label", 14.0).unwrap();
    drop(snapshot);
    assert_eq!(retained.measure("kept label", 14.0).unwrap(), expected);
    let alias = unsafe { CStr::from_ptr(alldoc_diagram_face_alias(&retained)) };
    assert_eq!(alias.to_str().unwrap(), retained.binding().alias);
    assert_eq!(retained.binding().sha256, SOURCE_SANS_SHA);
    assert_eq!(retained.binding().collection_index, 0);
}

#[test]
fn c_callback_returns_typed_failure_without_publishing_partial_metrics() {
    let face = face();
    let sentinel = TextMetrics { advance_width: -1.0, ascent: -2.0, descent: -3.0, line_height: -4.0 };
    let mut out = sentinel;
    let invalid = [0xff];
    let status = unsafe { alldoc_diagram_measure_face(&face, invalid.as_ptr(), invalid.len(), 12.0, &mut out) };
    assert_eq!(status, MeasureError::InvalidText as i32);
    assert_eq!(out, sentinel);
    let missing = "\u{10ffff}";
    let status = unsafe { alldoc_diagram_measure_face(&face, missing.as_ptr(), missing.len(), 12.0, &mut out) };
    assert_eq!(status, MeasureError::MissingGlyph as i32);
    assert_eq!(out, sentinel);
    let text = "AV office";
    let status = unsafe { alldoc_diagram_measure_face(&face, text.as_ptr(), text.len(), 12.0, &mut out) };
    assert_eq!(status, 0);
    assert_eq!(out, face.measure(text, 12.0).unwrap());
}
