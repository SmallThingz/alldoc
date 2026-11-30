//! Host-only witness. Each sample runs in its own process with the independent
//! host-only-global overlay and ALLDOC_PPTX_FONT_WITNESS set to its asset root.
use super::*;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

const EXPECT_REFUSAL: &str = "PPTX fallback could differ from cold authored geometry";
const X: char = '\u{f0271}';
// Core fits the guide with ceil. Both heights admit an exact 3/8 crop.
const VIEWS: [(u32, u32); 2] = [(1279, 720), (1407, 792)];

fn x_box(text: &selection::PageText) -> [f32; 4] {
    assert!(text.text.starts_with(X));
    text.glyphs.iter().find(|g| (g.start, g.end) == (0, 2)).unwrap().bounds
}

fn sample(route: &str, side: u32) -> Value {
    let root = std::path::PathBuf::from(std::env::var_os("ALLDOC_PPTX_FONT_WITNESS").unwrap());
    let late = route.starts_with("late-");
    let bytes = std::fs::read(root.join(if late { "fallback-order-late.pptx" } else { "fallback-order.pptx" })).unwrap();
    let db = deckcraft_fonts::FontDb::global();
    assert_eq!(db.fallback_for(X, u32::MAX).unwrap().family, "AllDoc Witness A");
    let (_, height) = VIEWS.into_iter().find(|&(w, _)| w == side).unwrap();
    let region = Region { left: 0.0, top: 0.0, right: 1.0, bottom: 0.375,
        width: side, height: height * 3 / 8 };
    if route == "text" || route == "original-text" {
        let (text, _) = if route == "text" { pptx_reader_text(&bytes, 0, || false) }
            else { page_text(&bytes, 2, 0, || false) }.unwrap();
        return json!(x_box(&text));
    }
    if route == "select" {
        let (ctx, _) = pptx_reader_selection(&bytes, 0, [[0.08, 0.18]; 2], || false).unwrap();
        assert_eq!(ctx.origin, 0);
        return json!(x_box(&ctx.page));
    }
    if route == "late-fallback-region" {
        assert_eq!(pptx_fallback_region(&bytes, 0, region, || false).err().as_deref(), Some(EXPECT_REFUSAL));
        return Value::Null;
    }
    let detail = route == "detail" || route == "late-detail";
    let palette = WordReaderPalette { paper: wordcraft_doc::Rgb(20, 26, 32), body: wordcraft_doc::Rgb(238, 238, 238) };
    let mut applied = false;
    let result = render_target(&bytes, 2, 0, if detail { 0 } else { side },
        detail.then_some(region), None, Some((palette, &mut applied)), || false);
    if late {
        assert_eq!(result.err().as_deref(), Some(EXPECT_REFUSAL));
        assert!(!applied);
        return Value::Null;
    }
    let page = result.unwrap();
    assert!(applied);
    let image = image::load_from_memory(&page.data).unwrap().into_rgba8();
    assert_eq!(image.dimensions(), (side, if detail { region.height } else { height }));
    let crop = image::imageops::crop_imm(&image, 0, 0, side, region.height).to_image();
    let mut bbox = [side, height, 0, 0];
    // Flat green interior of the title host; its only non-green ink is X.
    for y in height * 14 / 100..height * 30 / 100 {
        for x in side * 6 / 100..side / 2 {
            let [r,g,b,_] = image.get_pixel(x,y).0;
            if g < 100 && r < 60 && b < 90 {
                bbox[0] = bbox[0].min(x); bbox[1] = bbox[1].min(y);
                bbox[2] = bbox[2].max(x + 1); bbox[3] = bbox[3].max(y + 1);
            }
        }
    }
    assert!(bbox[0] < bbox[2] && bbox[1] < bbox[3]);
    let ratio = f64::from(bbox[2] - bbox[0]) / f64::from(bbox[3] - bbox[1]);
    assert!((1.05..1.42).contains(&ratio), "painted X should have B's wider outline: {bbox:?}");
    json!({"digest": Sha256::digest(crop.as_raw()).iter().map(|byte| format!("{byte:02x}")).collect::<String>(),
        "box": page.page_text.as_ref().map(x_box), "ink": bbox})
}

fn fresh(route: &str, side: u32) -> Value {
    let output = std::process::Command::new(std::env::current_exe().unwrap())
        .args(["--exact", "tests::pptx_shaping::adaptive_lazy_font_worker_geometry", "--ignored", "--nocapture"])
        .env("ALLDOC_SHAPING_SAMPLE", route).env("ALLDOC_SHAPING_SIDE", side.to_string()).output().unwrap();
    assert!(output.status.success(), "{route}: {}", String::from_utf8_lossy(&output.stderr));
    let stdout = String::from_utf8(output.stdout).unwrap();
    let value = stdout.lines().find_map(|line| line.split_once("SHAPING_SAMPLE=").map(|(_, v)| v)).unwrap();
    serde_json::from_str(value).unwrap()
}

#[test]
#[ignore = "requires the isolated host-only-global font witness overlay"]
fn adaptive_lazy_font_worker_geometry() {
    if let Ok(route) = std::env::var("ALLDOC_SHAPING_SAMPLE") {
        let side = std::env::var("ALLDOC_SHAPING_SIDE").unwrap().parse().unwrap();
        println!("SHAPING_SAMPLE={}", sample(&route, side));
        return;
    }
    let selection = fresh("text", 1407);
    assert_eq!(selection, fresh("select", 1407));
    let cold = fresh("original-text", 1407);
    let box_of = |value: &Value| serde_json::from_value::<[f64;4]>(value.clone()).unwrap();
    let [left, top, right, bottom] = box_of(&selection);
    let original = box_of(&cold);
    assert!(right - left > 1.5 * (original[2] - original[0]));
    for (side, height) in VIEWS {
        let base = fresh("full", side);
        let tile = fresh("detail", side);
        assert_eq!(base["digest"], tile["digest"]);
        assert_eq!(base["box"], if side >= 1400 { selection.clone() } else { Value::Null });
        let [x,y,r,b] = box_of(&base["ink"]);
        let w = f64::from(side);
        let h = f64::from(height);
        assert!(left*w <= x+3.0 && right*w >= r-3.0 && top*h <= y+3.0 && bottom*h >= b-3.0);
        let expected_advance = (b-y)*900.0/650.0;
        assert!(((right-left)*w - expected_advance).abs() <= 3.0f64.max(0.15*expected_advance));
        for route in ["late-full", "late-detail", "late-fallback-region"] { fresh(route, side); }
    }
}
