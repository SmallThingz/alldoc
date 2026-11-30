use super::*;

// Preserve the native PNG contract: paper belongs to the UI compositor when the
// authored slide says noFill. Both whole-page and translated detail paths matter.
#[test]
fn transparent_pptx_png_keeps_alpha_for_base_and_detail() {
    let input = rewrite_parts(BASE, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        br#"<?xml version="1.0" encoding="UTF-8"?>
<p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
 xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
 xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
<p:cSld><p:bg><p:bgPr><a:noFill/><a:effectLst/></p:bgPr></p:bg><p:spTree>
<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>
<p:sp><p:nvSpPr><p:cNvPr id="2" name="Half-alpha black rectangle"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
<p:spPr><a:xfrm><a:off x="1828800" y="1371600"/><a:ext cx="3657600" cy="2743200"/></a:xfrm>
<a:prstGeom prst="rect"><a:avLst/></a:prstGeom>
<a:solidFill><a:srgbClr val="000000"><a:alpha val="50000"/></a:srgbClr></a:solidFill>
<a:ln><a:noFill/></a:ln></p:spPr></p:sp>
</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"#.to_vec()
    });
    let full = render(&input, 2, 0, 400, || false).unwrap();
    assert_eq!((full.width, full.height), (400, 300));
    let region = Region { left: 0.1, top: 0.1, right: 0.7, bottom: 0.7, width: 240, height: 180 };
    let detail = render_region(&input, 2, 0, region, || false).unwrap();
    assert_eq!((detail.width, detail.height), (240, 180));
    assert_eq!((detail.page, detail.pages), (full.page, full.pages));
    for (name, data, inside, outside) in [
        ("base", &full.data, (120, 90), (60, 45)),
        ("detail", &detail.data, (80, 60), (20, 15)),
    ] {
        let pixels = image::load_from_memory(data).unwrap().into_rgba8();
        let ink = pixels.get_pixel(inside.0, inside.1).0;
        assert_eq!(&ink[..3], &[0, 0, 0], "{name}: authored ink stays black");
        assert!((127..=128).contains(&ink[3]), "{name}: alpha must remain half, got {ink:?}");
        assert_eq!(pixels.get_pixel(outside.0, outside.1).0[3], 0,
            "{name}: noFill paper must remain transparent");
    }
}

// Compare the actual encoded bytes, including alpha rounding, PNG metadata and defaults.
#[test]
fn owned_png_encoding_matches_pinned_engines() {
    let pixels: Vec<u8> = (0u32..=255).flat_map(|alpha| (0u32..=255).flat_map(move |channel|
        [channel as u8, (255 - channel) as u8, (channel / 2) as u8, alpha as u8])).collect();
    for (width, height, pixels) in [(256, 256, pixels), (3, 2, vec![7, 29, 51, 127].repeat(6))] {
        let word = wordcraft_render::Rendered { width, height, pixels: pixels.clone(), incomplete_glyphs: 0, shaping_errors: 0 }.to_png();
        let deck = deckcraft_render::Image { width, height, pixels: pixels.clone() }.to_png();
        let actual = encode_png(width, height, pixels);
        assert!(!actual.is_empty());
        assert_eq!(actual, word, "Word PNG bytes changed");
        assert_eq!(actual, deck, "Deck PNG bytes changed");
        let decoded = image::load_from_memory(&actual).unwrap().into_rgba8();
        assert_eq!(decoded.dimensions(), (width, height));
        if width == 256 {
            for alpha in 0..=255 {
                assert_eq!(decoded.get_pixel(0, alpha)[3], alpha as u8);
                assert_eq!(decoded.get_pixel(255, alpha)[3], alpha as u8);
            }
        }
    }
}

#[test]
fn incomplete_word_glyph_render_cannot_be_accepted_as_a_finished_page() {
    let mut output = wordcraft_render::Rendered {
        width: 1, height: 1, pixels: vec![0, 0, 0, 255], incomplete_glyphs: 0, shaping_errors: 0,
    };
    check_word_rendered(&output, 1, 1).unwrap();
    output.incomplete_glyphs = 2;
    assert_eq!(check_word_rendered(&output, 1, 1).unwrap_err(), "DOCX renderer could not draw 2 glyphs");
    output.incomplete_glyphs = 0;
    output.shaping_errors = 1;
    assert_eq!(check_word_rendered(&output, 1, 1).unwrap_err(), "DOCX text shaping failed for 1 text run");
    output.shaping_errors = 0;
    output.pixels.clear();
    assert_eq!(check_word_rendered(&output, 1, 1).unwrap_err(), "DOCX renderer output size mismatch");
}
