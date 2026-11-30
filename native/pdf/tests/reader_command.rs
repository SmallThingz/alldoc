use std::{fs, path::{Path, PathBuf}, process::{Command, Output}, sync::atomic::{AtomicUsize,Ordering}};
use serde_json::json;
static NEXT: AtomicUsize=AtomicUsize::new(0);
struct Scratch(PathBuf);
impl Scratch {
    fn new()->Self {
        let path=std::env::temp_dir().join(format!("allpdf-reader-{}-{}",std::process::id(),NEXT.fetch_add(1,Ordering::Relaxed)));
        fs::create_dir(&path).unwrap(); Self(path)
    }
}
impl Drop for Scratch { fn drop(&mut self){let _=fs::remove_dir_all(&self.0);} }
fn run(input:&Path, out:&Path)->Output {
    Command::new(env!("CARGO_BIN_EXE_allpdf")).arg(input).arg(out)
        .args(["reader-page-v1","0","330066","ccff99"]).output().unwrap()
}
fn fixture(name:&str)->PathBuf { Path::new(env!("CARGO_MANIFEST_DIR")).join("src/reader_paint/fixtures").join(name) }

#[test]
fn v3_binds_roughness_and_preserves_authored_fallback() {
    for (name, applied, reason) in [
        ("mixed.pdf", true, None), ("scan.pdf", false, None),
        ("unsupported-offscreen.pdf", false, Some("source-color")),
    ] {
        let input = fixture(name);
        let before = fs::read(&input).unwrap();
        for roughness in [0, 10, 25, 100] {
            let dir = Scratch::new();
            let receipt = dir.0.join("result.json");
            let result = Command::new(env!("CARGO_BIN_EXE_allpdf")).arg(&input).arg(&receipt)
                .args(["reader-page-v3", "0", "330066", "ccff99"]).arg(roughness.to_string()).output().unwrap();
            assert!(result.status.success(), "{name}: {}", String::from_utf8_lossy(&result.stderr));
            let actual: serde_json::Value = serde_json::from_slice(&fs::read(receipt).unwrap()).unwrap();
            assert_eq!(actual, json!({"format":"pdf-reader-page","version":3,"page":0,"paper":"330066",
                "ink":"ccff99","roughness":roughness,"applied":applied,"immutableSourceReason":reason}));
            let derivative = dir.0.join("reader-page.pdf");
            assert_eq!(derivative.exists(), applied);
            if applied && roughness == 0 {
                let plain = Scratch::new();
                let result = Command::new(env!("CARGO_BIN_EXE_allpdf")).arg(&input).arg(plain.0.join("result.json"))
                    .args(["reader-page-v2", "0", "330066", "ccff99"]).output().unwrap();
                assert!(result.status.success());
                assert_eq!(fs::read(derivative).unwrap(), fs::read(plain.0.join("reader-page.pdf")).unwrap());
            }
            assert_eq!(fs::read(&input).unwrap(), before);
        }
    }
    for invalid in ["1", "9", "101", "-1", "01", "1.0"] {
        let dir = Scratch::new();
        let receipt = dir.0.join("result.json");
        let result = Command::new(env!("CARGO_BIN_EXE_allpdf")).arg(fixture("mixed.pdf")).arg(&receipt)
            .args(["reader-page-v3", "0", "330066", "ccff99", invalid]).output().unwrap();
        assert!(!result.status.success());
        assert!(!receipt.exists() && !dir.0.join("reader-page.pdf").exists());
    }
}
#[test]
fn derivative_or_authored_receipt_matches_actual_output_and_original_is_preserved() {
    for (name,applied) in [("type0.pdf",true),("mixed.pdf",true),("scan.pdf",false),("unsupported-offscreen.pdf",false)] {
        let dir=Scratch::new();
        let src=fixture(name);
        let before=fs::read(&src).unwrap();
        let receipt=dir.0.join("result.json");
        let result=run(&src,&receipt);
        assert!(result.status.success(),"{name}: {}",String::from_utf8_lossy(&result.stderr));
        let metadata:serde_json::Value=serde_json::from_slice(&fs::read(receipt).unwrap()).unwrap();
        assert_eq!(metadata,json!({"format":"pdf-reader-page","version":1,"page":0,"paper":"330066","ink":"ccff99","applied":applied}));
        let view=dir.0.join("reader-page.pdf");
        assert_eq!(view.exists(),applied);
        if applied {assert_eq!(lopdf::Document::load(view).unwrap().get_pages().len(),1);}
        assert_eq!(before,fs::read(src).unwrap());
    }
}
#[test]
fn collisions_never_overwrite_original_or_adopt_a_stale_derivative() {
    let dir=Scratch::new(); let src=fixture("mixed.pdf");
    let out=dir.0.join("result.json"); let derivative=dir.0.join("reader-page.pdf");
    fs::write(&out,b"prior").unwrap();
    assert!(!run(&src,&out).status.success());
    assert_eq!(fs::read(&out).unwrap(),b"prior");
    assert!(!derivative.exists());
    fs::remove_file(&out).unwrap(); fs::write(&derivative,b"another result").unwrap();
    for input in [src,fixture("scan.pdf")] {assert!(!run(&input,&out).status.success());}
    assert_eq!(fs::read(&derivative).unwrap(),b"another result");
    assert!(!out.exists());
}

#[test]
fn v2_distinguishes_source_rejection_from_ordinary_fallback_and_load_failure() {
    for (name, applied, reason) in [
        ("mixed.pdf", true, None), ("scan.pdf", false, None),
        ("unsupported-offscreen.pdf", false, Some("source-color")),
    ] {
        let src = fixture(name);
        let before = fs::read(&src).unwrap();
        for (paper, ink) in [("000000", "eeeeee"), ("211e18", "e8eaf0")] {
            let dir = Scratch::new(); let receipt = dir.0.join("result.json");
            let result = Command::new(env!("CARGO_BIN_EXE_allpdf")).arg(&src).arg(&receipt)
                .args(["reader-page-v2", "0", paper, ink]).output().unwrap();
            assert!(result.status.success(), "{name}: {}", String::from_utf8_lossy(&result.stderr));
            let metadata: serde_json::Value = serde_json::from_slice(&fs::read(receipt).unwrap()).unwrap();
            assert_eq!(metadata, json!({"format":"pdf-reader-page","version":2,"page":0,
                "paper":paper,"ink":ink,"applied":applied,"immutableSourceReason":reason}));
            assert_eq!(dir.0.join("reader-page.pdf").exists(), applied);
            assert_eq!(fs::read(&src).unwrap(), before);
        }
    }
    let dir = Scratch::new();
    let input = dir.0.join("incomplete.pdf"); let receipt = dir.0.join("result.json");
    fs::write(&input, b"%PDF-1.4\n").unwrap();
    let result = Command::new(env!("CARGO_BIN_EXE_allpdf")).arg(&input).arg(&receipt)
        .args(["reader-page-v2","0","000000","eeeeee"]).output().unwrap();
    assert!(result.status.success());
    let metadata: serde_json::Value = serde_json::from_slice(&fs::read(receipt).unwrap()).unwrap();
    assert_eq!(metadata["applied"], false);
    assert!(metadata["immutableSourceReason"].is_null());
    assert!(!dir.0.join("reader-page.pdf").exists());
}
