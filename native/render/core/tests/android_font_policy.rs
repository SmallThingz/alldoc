use wordcraft_fonts::{FontDb, bundled};

#[test]
fn bundled_policy_keeps_a_last_resort_and_accepts_document_fonts() {
    assert_eq!(bundled().len(), if cfg!(target_os = "android") { 1 } else { 13 });
    assert_eq!(bundled()[0], include_bytes!("../../vendor/wordcraft/assets/fonts/SourceSans3-Regular.ttf"));
    let db = FontDb::with_font_dirs(Vec::new());
    let fallback = db.face("An unavailable family", "Regular");
    assert_eq!(fallback.data(), bundled()[0]);

    let embedded = include_bytes!("../../vendor/wordcraft/assets/fonts/Inter-Regular.ttf");
    assert!(db.add_document_fonts(vec![(embedded.to_vec(), "Document Inter".into())]) > 0);
    assert_eq!(db.face("Document Inter", "Regular").data(), embedded);

    // Removed bundled styles remain usable when supplied by the document.
    let bold = include_bytes!("../../vendor/wordcraft/assets/fonts/SourceSerif4-Bold.ttf");
    let italic = include_bytes!("../../vendor/wordcraft/assets/fonts/SourceSerif4-It.ttf");
    assert!(db.add_document_fonts(vec![
        (bold.to_vec(), "Document Serif".into()),
        (italic.to_vec(), "Document Serif".into()),
    ]) >= 2);
    let face = db.face("Document Serif", "Bold");
    assert_eq!(face.data(), bold);
    assert!(face.weight >= 600.0);
    let face = db.face("Document Serif", "Italic");
    assert_eq!(face.data(), italic);
    assert!(face.italic);
}

#[cfg(target_os = "android")]
#[test]
fn android_uses_installed_platform_styles_before_emergency_sans() {
    let db = FontDb::global();
    assert!(db.has_family("Roboto"), "Android system font catalog must expose Roboto");
    for (bold, italic) in [(false, false), (true, false), (false, true), (true, true)] {
        let resolved = wordcraft_fonts::word::resolve("Roboto", bold, italic);
        assert_eq!(resolved.face.family, "Roboto");
        assert_eq!(resolved.face.italic, italic);
        assert_eq!(resolved.face.weight >= 600.0, bold);
        assert!(!resolved.synth_bold);
        assert!(!resolved.synth_italic);
    }
    assert_ne!(wordcraft_fonts::word::resolve("An unavailable family", false, false).face.family, "Source Sans 3");
}
