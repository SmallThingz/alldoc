use super::*;
use wordcraft_doc::Rgb;

const GUIDE: &[u8] = include_bytes!("../../tests/fixtures/office-guide.pptx");
const MIXED: &[u8] = include_bytes!("../../tests/fixtures/guide-with-picture.pptx");
const SIDE: u32 = 1440;
const PAPER: [u8; 4] = [20, 26, 32, 255];
const GREEN: [u8; 4] = [24, 163, 3, 255];
const TITLE: [u8; 4] = [16, 41, 52, 255];
const BODY: [u8; 4] = [38, 38, 38, 255];
const RED: [u8; 4] = [232, 41, 11, 255];
const BLUE: [u8; 4] = [8, 98, 206, 255];

fn palette() -> WordReaderPalette {
    WordReaderPalette { paper: Rgb(20, 26, 32), body: Rgb(238, 238, 238) }
}

fn reader(input: &[u8], region: Option<Region>, expect_applied: bool) -> Page {
    // Start with the opposite value to catch a worker path that forgets the decision.
    let mut applied = !expect_applied;
    let side = if region.is_some() { 0 } else { SIDE };
    let page = render_target(input, 2, 0, side, region, None,
        Some((palette(), &mut applied)), || false).unwrap();
    assert_eq!(applied, expect_applied);
    page
}

fn authored(input: &[u8], region: Option<Region>) -> Page {
    match region {
        Some(r) => render_region(input, 2, 0, r, || false),
        None => render(input, 2, 0, SIDE, || false),
    }.unwrap()
}

fn pixels(page: &Page) -> image::RgbaImage {
    let image = image::load_from_memory(&page.data).unwrap().into_rgba8();
    assert_eq!(image.dimensions(), (page.width, page.height));
    image
}

fn compare_view(input: &[u8], reference: &[u8], region: Option<Region>, applied: bool) -> image::RgbaImage {
    let actual = pixels(&reader(input, region, applied));
    let expected = pixels(&authored(reference, region));
    assert_eq!(actual.dimensions(), expected.dimensions());
    assert_exact_pixels(actual.as_raw(), expected.as_raw(), format!("slide 1, {region:?}"));
    actual
}

fn count(image: &image::RgbaImage, color: [u8; 4]) -> usize {
    image.pixels().filter(|p| p.0 == color).count()
}

// The title crosses this fractional crop, with paper above and green host below.
// A quarter of the slide width is 360 base pixels.
fn title_crop(scale: u32) -> Region {
    Region { left: 0.041, top: 0.11, right: 0.291, bottom: 0.31,
        width: 360 * scale, height: 162 * scale }
}

fn guide_control() -> Vec<u8> {
    // Independent authored-paint oracle. Keep the real layout, scheme, border,
    // font and shaping, changing just the three known source colors.
    rewrite_parts(GUIDE, |name, bytes| {
        if name != "ppt/slides/slide1.xml" { return bytes; }
        let xml = String::from_utf8(bytes).unwrap();
        assert_eq!(xml.matches("<p:cSld><p:spTree>").count(), 1);
        assert_eq!(xml.matches(r#"val="235D75""#).count(), 1);
        xml.replace("<p:cSld><p:spTree>", concat!("<p:cSld><p:bg><p:bgPr>",
                r#"<a:solidFill><a:srgbClr val="141A20"/></a:solidFill>"#,
                "<a:effectLst/></p:bgPr></p:bg><p:spTree>"))
            .replace(r#"val="235D75""#, r#"val="102934""#)
            .replace(r#"val="FFFFFF""#, r#"val="262626""#)
            .into_bytes()
    })
}

#[test]
fn pptx_reader_real_guide_keeps_layout_and_paints_correct_ink_at_base_and_zoom() {
    let control = guide_control();
    let original = authored(GUIDE, None);
    let actual = reader(GUIDE, None, true);
    let expected = pixels(&authored(&control, None));
    let full = pixels(&actual);
    assert_eq!(full.dimensions(), expected.dimensions());
    assert_exact_pixels(full.as_raw(), expected.as_raw(), "guide base with authored control");
    for color in [PAPER, GREEN, TITLE, BODY] {
        assert!(count(&full, color) > 64, "missing guide color {color:?}");
    }

    let original_pixels = pixels(&original);
    let original_text = original.page_text.unwrap();
    assert!(original_text.complete && original_text.text.starts_with("AllDoc field guide"));
    assert!(original_text.boxes.iter().any(|b| (b.start, b.end) == (0, 6)));
    let wire = selection::wire(Ok(original_text), 0, original.pages);
    assert_eq!(selection::wire(Ok(actual.page_text.unwrap()), 0, actual.pages), wire);

    for scale in [2, 4] {
        let tile = compare_view(GUIDE, &control, Some(title_crop(scale)), true);
        for color in [PAPER, GREEN, TITLE] { assert!(count(&tile, color) > 64); }
    }
    let after = authored(GUIDE, None);
    assert_exact_pixels(pixels(&after).as_raw(), original_pixels.as_raw(), "authored guide after reader zoom");
}

#[test]
fn pptx_reader_checkerboard_forces_authored_paint_even_in_a_title_only_detail() {
    // Ask for the off-picture tile first. The guide alone accepts this exact crop.
    let title = Some(title_crop(2));
    let off_picture = compare_view(MIXED, MIXED, title, false);
    assert!(count(&off_picture, [35, 93, 117, 255]) > 64);
    assert_eq!(count(&off_picture, RED) + count(&off_picture, BLUE), 0);

    let picture = Region { left: 0.74, top: 0.75, right: 0.87, bottom: 0.97,
        width: 375, height: 356 };
    for region in [None, Some(picture)] {
        let view = compare_view(MIXED, MIXED, region, false);
        for color in [RED, BLUE] { assert!(count(&view, color) > 64); }
    }
}

#[test]
fn black_shadow_fallback_admits_the_authored_receipt_before_omitting_coverage() {
    let input = include_bytes!("../../tests/fixtures/reader-black-shadow.pptx");
    let crop = Region { left: 0., top: 0., right: 0.5, bottom: 0.5, width: 512, height: 288 };
    for region in [None, Some(crop)] {
        let original = authored(input, region);
        let fallback = reader(input, region, false);
        assert_eq!(original.data, fallback.data, "fallback primary PNG changed");
        assert!(fallback.shadow_coverage.is_none());
        let role = image::load_from_memory(original.shadow_coverage.as_ref().unwrap()).unwrap().into_rgba8();
        assert_eq!(role.dimensions(), (original.width, original.height));
        assert!(role.pixels().any(|p| p[3] > 0));
        let wire = wire_parts(Ok(original), region);
        assert_eq!(&wire[0][..4], if region.is_some() { b"ZFR6" } else { b"ZFR5" });
        assert_eq!(wire[1], fallback.data);
        let size = wire.iter().map(Vec::len).sum();
        let mut page = fallback;
        page.shadow_coverage = Some(wire[3].clone());
        assert!(admit_shadow_receipt(&page, region, size).is_ok());
        assert!(admit_shadow_receipt(&page, region, size - 1).is_err());
        // Exercise the same final admission and strip used by render_target.
        // The complete receipt fits exactly before one additional primary byte.
        let padding = OUTPUT_LIMIT - size;
        page.data.resize(page.data.len() + padding, 0);
        finish_pptx_reader_page(&mut page, region).unwrap();
        assert!(page.shadow_coverage.is_none());
        page.shadow_coverage = Some(wire[3].clone());
        page.data.push(0);
        assert!(page.data.len() + wire[3].len() <= OUTPUT_LIMIT);
        assert_eq!(finish_pptx_reader_page(&mut page, region).unwrap_err(),
            "Visual output exceeds shared shadow receipt budget");
        assert_eq!(page.shadow_coverage.as_deref(), Some(wire[3].as_slice()));
        let rejected = wire_parts(Ok(page), region);
        assert_eq!(&rejected[0][..4], if region.is_some() { b"ZFR3" } else { b"ZFR2" });
        assert_eq!(&rejected[0][4..8], &[0; 4]);
        assert!(rejected[1..].iter().all(Vec::is_empty));
    }
}
