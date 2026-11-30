use super::*;

// All packages extend the repository's authored fixture. No Office-generated
// input, external document, device, or current-clock oracle is needed.
fn replace_tree(xml: &str, shapes: &str) -> String {
    let start = xml.find("<p:spTree>").unwrap() + "<p:spTree>".len();
    let end = xml.find("</p:spTree>").unwrap();
    let mut out = xml.to_owned();
    out.replace_range(start..end, &format!(
        r#"<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>{shapes}"#));
    out
}

fn shape(id: u32, ph: &str, body: &str, list: &str, paragraphs: &str) -> String {
    format!(r#"<p:sp><p:nvSpPr><p:cNvPr id="{id}" name="Deck fidelity"/><p:cNvSpPr txBox="1"/><p:nvPr>{ph}</p:nvPr></p:nvSpPr><p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="6096000" cy="3810000"/></a:xfrm></p:spPr><p:txBody><a:bodyPr lIns="0" rIns="0" tIns="0" bIns="0" anchor="t">{body}</a:bodyPr><a:lstStyle>{list}</a:lstStyle>{paragraphs}</p:txBody></p:sp>"#)
}

fn slide_fixture(shapes: &str) -> Vec<u8> {
    rewrite_parts(BASE, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        let xml = replace_tree(&String::from_utf8(data).unwrap(), shapes);
        xml.replace("<p:cSld>", r#"<p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>"#).into_bytes()
    })
}

fn run_style(size: u32, color: &str, extra: &str) -> String {
    format!(r#"<a:rPr sz="{size}" {extra}><a:solidFill><a:srgbClr val="{color}"/></a:solidFill><a:latin typeface="Ubuntu"/></a:rPr>"#)
}

fn run(text: &str, size: u32) -> String {
    format!("<a:r>{}<a:t>{text}</a:t></a:r>", run_style(size, "000000", ""))
}

fn paragraph(runs: &str, props: &str, line_points: u32) -> String {
    format!(r#"<a:p><a:pPr marL="0" marR="0" indent="0" {props}><a:lnSpc><a:spcPts val="{line_points}"/></a:lnSpc><a:spcBef><a:spcPts val="0"/></a:spcBef><a:spcAft><a:spcPts val="0"/></a:spcAft><a:buNone/></a:pPr>{runs}</a:p>"#)
}

fn assert_reader_matches_explicit(input: &[u8], reference: &[u8]) -> selection::PageText {
    let actual = render(input, 2, 0, 1400, || false).unwrap();
    let expected = render(reference, 2, 0, 1400, || false).unwrap();
    let actual_pixels = image::load_from_memory(&actual.data).unwrap().into_rgba8();
    let expected_pixels = image::load_from_memory(&expected.data).unwrap().into_rgba8();
    assert_eq!(actual_pixels.dimensions(), expected_pixels.dimensions());
    assert!(actual_pixels.as_raw() == expected_pixels.as_raw(),
        "imported defaults must paint like the explicit text control");
    let text = actual.page_text.unwrap();
    let expected = expected.page_text.unwrap();
    assert_eq!(text.text, expected.text);
    assert_eq!(text.complete, expected.complete);
    assert_eq!(text.boxes.iter().map(|b| (b.start, b.end, b.bounds)).collect::<Vec<_>>(),
        expected.boxes.iter().map(|b| (b.start, b.end, b.bounds)).collect::<Vec<_>>());
    let (fallback, _) = page_text(input, 2, 0, || false).unwrap();
    assert_eq!(fallback.text, text.text);
    assert_eq!(fallback.complete, text.complete);
    assert_eq!(fallback.boxes.iter().map(|b| (b.start, b.end, b.bounds)).collect::<Vec<_>>(),
        text.boxes.iter().map(|b| (b.start, b.end, b.bounds)).collect::<Vec<_>>());
    text
}

fn date_fixture(fields: bool, saved: [&str; 2], static_date: bool) -> Vec<u8> {
    let mut paragraphs = String::new();
    for (i, value) in saved.iter().enumerate() {
        let text = if fields {
            format!(r#"<a:fld id="{i}" type="datetime1">{}<a:t>{value}</a:t></a:fld>"#,
                run_style(2000, "000000", ""))
        } else { run(value, 2000) };
        paragraphs.push_str(&paragraph(&text, r#"algn="l""#, 3200));
    }
    let mut shapes = shape(70, "", "<a:noAutofit/>", "", &paragraphs);
    if static_date {
        // An unrelated static date is deliberately different from both field
        // values, so global header/footer text cannot masquerade as an override.
        let static_shape = shape(71, r#"<p:ph type="dt" idx="99"/>"#, "<a:noAutofit/>", "",
            &paragraph(&run("STATIC-DATE", 2000), r#"algn="l""#, 3200));
        shapes.push_str(&static_shape.replace(r#"y="914400""#, r#"y="5080000""#));
    }
    slide_fixture(&shapes)
}

#[test]
fn pptx_saved_datetime_results_survive_empty_or_unrelated_header_footer_defaults() {
    for static_date in [false, true] {
        let input = date_fixture(true, ["19/10/2026", "20/11/2027"], static_date);
        let reference = date_fixture(false, ["19/10/2026", "20/11/2027"], static_date);
        let pres = deckcraft_pptx::import(&input).unwrap();
        assert_eq!(pres.header_footer.date_text, if static_date { "STATIC-DATE" } else { "" });
        let placed = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
        let dates = &placed.texts[0].layout;
        assert!(dates.runs.iter().any(|r| !r.glyphs.is_empty()));
        assert_eq!(dates.lines.iter().map(|line| line.end - line.start).collect::<Vec<_>>(), [10, 10]);
        let text = assert_reader_matches_explicit(&input, &reference);
        assert_eq!(text.text, if static_date { "19/10/2026\n20/11/2027\nSTATIC-DATE" }
            else { "19/10/2026\n20/11/2027" });
        assert!(text.complete);
    }
}

#[test]
fn pptx_datetime_uses_a_real_explicit_render_override() {
    let input = deckcraft_pptx::import(&date_fixture(true, ["19/10/2026", "20/11/2027"], true)).unwrap();
    let reference = deckcraft_pptx::import(&date_fixture(false, ["OVERRIDE", "OVERRIDE"], true)).unwrap();
    let actual = deckcraft_render::render_slide(&input, 0,
        &deckcraft_render::RenderOpts { date_text: Some("OVERRIDE".into()), ..Default::default() });
    let expected = deckcraft_render::render_slide(&reference, 0, &Default::default());
    assert_eq!((actual.width, actual.height), (expected.width, expected.height));
    assert!(actual.pixels == expected.pixels,
        "an explicit override replaces each date field without changing static text");
}

#[test]
fn pptx_authored_normal_autofit_scale_and_line_reduction_match_explicit_layout() {
    let with_gaps = |paragraphs: String| paragraphs
        .replace(r#"<a:spcBef><a:spcPts val="0"/>"#, r#"<a:spcBef><a:spcPts val="1100"/>"#)
        .replace(r#"<a:spcAft><a:spcPts val="0"/>"#, r#"<a:spcAft><a:spcPts val="700"/>"#);
    for (font_scale, reduction, explicit_size, explicit_line) in [
        (50_000, 0, 1600, 4000),
        (100_000, 20_000, 3200, 3200),
        (62_500, 20_000, 2000, 3200),
    ] {
        let paragraphs = with_gaps(["Short", "Second"].iter()
            .map(|text| paragraph(&run(text, 3200), r#"algn="l""#, 4000)).collect());
        let input = slide_fixture(&shape(70, "",
            &format!(r#"<a:normAutofit fontScale="{font_scale}" lnSpcReduction="{reduction}"/>"#),
            "", &paragraphs));
        let explicit = with_gaps(["Short", "Second"].iter()
            .map(|text| paragraph(&run(text, explicit_size), r#"algn="l""#, explicit_line)).collect());
        let reference = slide_fixture(&shape(70, "", "<a:noAutofit/>", "", &explicit));
        let pres = deckcraft_pptx::import(&input).unwrap();
        let placed = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
        let layout = &placed.texts[0].layout;
        assert!(!layout.overflow, "the fixture must not invoke the overflow search");
        assert_eq!(layout.lines.len(), 2);
        assert!((layout.lines[1].top - layout.lines[0].bottom - 18.0).abs() < 1e-9,
            "11pt before plus 7pt after must remain separate from line-space reduction");
        assert!((layout.font_scale - f64::from(font_scale) / 100_000.0).abs() < 1e-9);
        assert!((layout.line_reduction - f64::from(reduction) / 100_000.0).abs() < 1e-9);
        assert!(layout.runs.iter().all(|r| (r.size - f64::from(explicit_size) / 100.0).abs() < 1e-9));
        assert_eq!(assert_reader_matches_explicit(&input, &reference).text, "Short\nSecond");
    }

    let tiny = slide_fixture(&shape(70, "", r#"<a:normAutofit fontScale="5000"/>"#, "",
        &paragraph(&run("Short", 3200), r#"algn="l""#, 4000)));
    let tiny = rewrite_parts(&tiny, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        String::from_utf8(data).unwrap().replace(r#"cy="3810000""#, r#"cy="12700""#).into_bytes()
    });
    let pres = deckcraft_pptx::import(&tiny).unwrap();
    let placed = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
    assert!(placed.texts[0].layout.overflow);
    assert!(placed.texts[0].layout.font_scale <= 0.05,
        "additional fitting must not enlarge an authored scale below the usual search floor");
}

fn placeholder_fixture(layout_override: bool, explicit: bool) -> Vec<u8> {
    let ph = r#"<p:ph type="body" idx="7"/>"#;
    let expected_size = if layout_override { 4000 } else { 3000 };
    let expected_color = if layout_override { "0000C0" } else { "C00000" };
    let expected_align = if layout_override { "ctr" } else { "r" };
    let mut paragraphs = String::new();
    for (index, text) in ["First", "Local", "LevelTwo", "Last"].iter().enumerate() {
        let level = if index == 2 { 1 } else { 0 };
        let (size, color, align, extra) = if index == 1 {
            (1600, "008000", "r", r#"b="1" i="1""#)
        } else if index == 2 {
            (2200, "008000", "l", r#"b="0" i="0""#)
        } else {
            (expected_size, expected_color, expected_align, r#"b="1" i="1""#)
        };
        let runs = if explicit {
            format!("<a:r>{}<a:t>{text}</a:t></a:r>", run_style(size, color, extra))
        } else if index == 1 {
            format!(r#"<a:r><a:rPr sz="1600"/><a:t>{text}</a:t></a:r>"#)
        } else { format!("<a:r><a:t>{text}</a:t></a:r>") };
        let props = if explicit { format!(r#"lvl="{level}" algn="{align}""#) }
            else if index == 1 { format!(r#"lvl="{level}" algn="r""#) }
            else { format!(r#"lvl="{level}""#) };
        let mut para = paragraph(&runs, &props, 4800);
        if !explicit && index == 1 {
            para = para.replace("</a:pPr>", r#"<a:defRPr sz="1800"><a:solidFill><a:srgbClr val="008000"/></a:solidFill></a:defRPr></a:pPr>"#);
        }
        paragraphs.push_str(&para);
    }
    let input = slide_fixture(&shape(70, ph, "<a:noAutofit/>", "", &paragraphs));
    let master_paragraphs = r#"<a:p><a:pPr lvl="0" algn="r"><a:buNone/><a:defRPr sz="3000" b="1" i="1"><a:solidFill><a:srgbClr val="C00000"/></a:solidFill><a:latin typeface="Ubuntu"/></a:defRPr></a:pPr><a:r><a:rPr sz="9900"/><a:t>Prompt</a:t></a:r><a:endParaRPr sz="8800"/></a:p><a:p><a:pPr lvl="1" algn="l"><a:buNone/><a:defRPr sz="2200" b="0" i="0"><a:solidFill><a:srgbClr val="008000"/></a:solidFill><a:latin typeface="Ubuntu"/></a:defRPr></a:pPr></a:p>"#;
    let layout_paragraphs = if layout_override {
        r#"<a:p><a:pPr lvl="0" algn="ctr"><a:defRPr sz="4000"><a:solidFill><a:srgbClr val="0000C0"/></a:solidFill></a:defRPr></a:pPr><a:r><a:rPr sz="7700"/><a:t>Prompt</a:t></a:r><a:endParaRPr sz="6600"/></a:p>"#
    } else { r#"<a:p><a:pPr lvl="0"/></a:p>"# };
    // Competing parent list defaults must remain below its direct pPr/defRPr.
    let layout_list = if layout_override {
        r#"<a:lvl1pPr algn="l"><a:defRPr sz="1200"><a:solidFill><a:srgbClr val="AA00AA"/></a:solidFill></a:defRPr></a:lvl1pPr>"#
    } else { "" };
    rewrite_parts(&input, |name, data| {
        let shapes = match name {
            "ppt/slideMasters/slideMaster1.xml" => shape(80, ph, "<a:noAutofit/>", "", master_paragraphs),
            "ppt/slideLayouts/slideLayout2.xml" => shape(81, ph, "<a:noAutofit/>", layout_list, layout_paragraphs),
            _ => return data,
        };
        replace_tree(&String::from_utf8(data).unwrap(), &shapes).into_bytes()
    })
}

#[test]
fn pptx_parent_placeholder_paragraph_defaults_respect_level_and_local_precedence() {
    use deckcraft_model::resolve;
    use deckcraft_model::text::Align;
    for layout_override in [false, true] {
        let input = placeholder_fixture(layout_override, false);
        let reference = placeholder_fixture(layout_override, true);
        let pres = deckcraft_pptx::import(&input).unwrap();
        let slide = &pres.slides[0];
        let ctx = resolve::Ctx::for_slide(&pres, slide).unwrap();
        let shape = &slide.shapes[0];
        let paragraphs = &shape.text.as_ref().unwrap().paragraphs;
        assert!(shape.text.as_ref().unwrap().list_style.is_empty(),
            "slide-local pPr must not be promoted into shared per-level defaults");
        let (layout, master) = resolve::parents(&ctx, shape);
        assert!(layout.is_some() && master.is_some(), "fixture must traverse both placeholder parents");
        for (i, para) in paragraphs.iter().enumerate() {
            let style = resolve::run(&ctx, shape, para, &para.runs[0].props);
            let props = resolve::para(&ctx, shape, para);
            let expected_size = match i { 1 => 16.0, 2 => 22.0, _ if layout_override => 40.0, _ => 30.0 };
            let expected_align = match i { 1 => Align::Right, 2 => Align::Left, _ if layout_override => Align::Center, _ => Align::Right };
            assert_eq!(style.size, Some(expected_size));
            assert_eq!(props.align, Some(expected_align));
            assert_eq!(style.bold, Some(i != 2));
            assert_eq!(style.italic, Some(i != 2));
            assert_eq!(resolve::font_family(&ctx, &style), "Ubuntu");
        }
        let text = assert_reader_matches_explicit(&input, &reference);
        assert_eq!(text.text, "First\nLocal\nLevelTwo\nLast");
        assert!(text.complete);
    }
}

fn text_fill_fixture(fill: &str, outline: bool) -> Vec<u8> {
    let line = if outline {
        r#"<a:ln w="12700"><a:solidFill><a:srgbClr val="008000"/></a:solidFill></a:ln>"#
    } else { "" };
    let runs = format!(r#"<a:r><a:rPr sz="7200" b="1" i="1">{fill}{line}<a:latin typeface="Ubuntu"/></a:rPr><a:t>MMMMMM</a:t></a:r>"#);
    slide_fixture(&shape(70, "", "<a:noAutofit/>", "",
        &paragraph(&runs, r#"algn="l""#, 10000)))
}

fn gradient_fill(first_alpha: u32, last_alpha: u32) -> String {
    format!(r#"<a:gradFill><a:gsLst><a:gs pos="0"><a:srgbClr val="FF0000"><a:alpha val="{first_alpha}"/></a:srgbClr></a:gs><a:gs pos="100000"><a:srgbClr val="0000FF"><a:alpha val="{last_alpha}"/></a:srgbClr></a:gs></a:gsLst><a:lin ang="0" scaled="1"/></a:gradFill>"#)
}

fn crop_matches(input: &[u8], full: &Page, x: u32, y: u32, width: u32, height: u32) -> image::RgbaImage {
    let region = Region { left: x as f64 / full.width as f64, top: y as f64 / full.height as f64,
        right: (x + width) as f64 / full.width as f64, bottom: (y + height) as f64 / full.height as f64,
        width, height };
    let crop = render_region(input, 2, 0, region, || false).unwrap();
    let actual = image::load_from_memory(&crop.data).unwrap().into_rgba8();
    let pixels = image::load_from_memory(&full.data).unwrap().into_rgba8();
    let expected = image::imageops::crop_imm(&pixels, x, y, width, height).to_image();
    let error: u64 = actual.as_raw().iter().zip(expected.as_raw())
        .map(|(a, b)| u64::from(a.abs_diff(*b))).sum();
    assert_eq!(actual.dimensions(), (width, height));
    assert!(error as f64 / (actual.as_raw().len() as f64) < 1.0,
        "region paint must remain anchored to the slide, including bold/italic glyphs");
    actual
}

#[test]
fn pptx_gradient_text_keeps_colors_alpha_selection_and_region_coordinates() {
    for (first, last) in [(100_000, 100_000), (0, 100_000), (0, 0)] {
        let input = text_fill_fixture(&gradient_fill(first, last), false);
        let full = render(&input, 2, 0, 1400, || false).unwrap();
        let pixels = image::load_from_memory(&full.data).unwrap().into_rgba8();
        let red = pixels.pixels().filter(|p| i16::from(p[0]) - i16::from(p[2]) > 40).count();
        let blue = pixels.pixels().filter(|p| i16::from(p[2]) - i16::from(p[0]) > 40).count();
        let text = full.page_text.as_ref().unwrap();
        if last > 0 {
            assert!(blue > 50, "later opaque gradient stops must paint visible glyphs");
            if first > 0 { assert!(red > 50, "opaque red/blue text must retain both ends"); }
            assert_eq!(text.text, "MMMMMM");
            assert!(text.complete);
            assert!(!text.boxes.is_empty());
            let fallback = page_text(&input, 2, 0, || false).unwrap().0;
            assert_eq!(fallback.text, text.text);
            assert_eq!(fallback.boxes.iter().map(|b| (b.start, b.end, b.bounds)).collect::<Vec<_>>(),
                text.boxes.iter().map(|b| (b.start, b.end, b.bounds)).collect::<Vec<_>>());
        } else {
            assert_eq!((red, blue), (0, 0), "fully transparent fill must not paint");
            assert!(text.text.is_empty());
        }
        crop_matches(&input, &full, full.width / 8, full.height / 8, full.width / 2, full.height / 2);
    }
}

#[test]
fn pptx_transparent_gradient_keeps_visible_outlines_and_solid_alpha_is_unchanged() {
    let input = text_fill_fixture(&gradient_fill(0, 0), true);
    let full = render(&input, 2, 0, 1400, || false).unwrap();
    assert_eq!(full.page_text.as_ref().unwrap().text, "MMMMMM");
    let pixels = image::load_from_memory(&full.data).unwrap().into_rgba8();
    assert!(pixels.pixels().filter(|p| i16::from(p[1]) - i16::from(p[0]) > 30).count() > 50);
    crop_matches(&input, &full, full.width / 8, full.height / 8, full.width / 2, full.height / 2);

    let constant = gradient_fill(50_000, 50_000).replace("0000FF", "FF0000");
    let gradient = text_fill_fixture(&constant, false);
    let solid = text_fill_fixture(r#"<a:solidFill><a:srgbClr val="FF0000"><a:alpha val="50000"/></a:srgbClr></a:solidFill>"#, false);
    let gradient = render(&gradient, 2, 0, 1400, || false).unwrap();
    let solid = render(&solid, 2, 0, 1400, || false).unwrap();
    let a = image::load_from_memory(&gradient.data).unwrap().into_rgba8();
    let b = image::load_from_memory(&solid.data).unwrap().into_rgba8();
    let error: u64 = a.as_raw().iter().zip(b.as_raw()).map(|(a, b)| u64::from(a.abs_diff(*b))).sum();
    assert!(error as f64 / (a.as_raw().len() as f64) < 1.0,
        "constant gradient opacity must match the corresponding solid fill");
}

#[test]
fn pptx_cross_and_grid_patterns_leave_background_between_stripes() {
    for pattern in ["cross", "smGrid", "lgGrid", "horz", "vert"] {
        let input = slide_fixture(&format!(r#"<p:sp><p:nvSpPr><p:cNvPr id="70" name="Pattern"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="6096000" cy="3810000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:pattFill prst="{pattern}"><a:fgClr><a:srgbClr val="000000"/></a:fgClr><a:bgClr><a:srgbClr val="FFFFFF"/></a:bgClr></a:pattFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>"#));
        let full = render(&input, 2, 0, 1400, || false).unwrap();
        let pres = deckcraft_pptx::import(&input).unwrap();
        // Strictly inside the authored pattern shape, excluding page/shape edges.
        let sx = full.width as f64 / pres.slide_size.width;
        let sy = full.height as f64 / pres.slide_size.height;
        let crop = crop_matches(&input, &full, (84.0 * sx).ceil() as u32, (84.0 * sy).ceil() as u32,
            (440.0 * sx).floor() as u32, (260.0 * sy).floor() as u32);
        assert!(crop.pixels().filter(|p| p[0] < 30 && p[1] < 30 && p[2] < 30).count() > 100, "{pattern}: missing stripes");
        assert!(crop.pixels().filter(|p| p[0] > 240 && p[1] > 240 && p[2] > 240).count() > 100, "{pattern}: background covered");
    }
}

fn decoration_fixture(fill: &str, decoration: &str, underline_fill: &str) -> Vec<u8> {
    let runs = format!(r#"<a:r><a:rPr sz="7200" {decoration}>{fill}{underline_fill}<a:latin typeface="Ubuntu"/></a:rPr><a:t>MMMMMM</a:t></a:r>"#);
    slide_fixture(&shape(70, "", "<a:noAutofit/>", "",
        &paragraph(&runs, r#"algn="l""#, 10000)))
}

#[test]
fn pptx_gradient_underline_and_strike_keep_later_visible_stops() {
    for decoration in [r#"u="sng""#, r#"strike="sngStrike""#, r#"strike="dblStrike""#] {
        for (first, last) in [(0, 100_000), (100_000, 100_000), (0, 0)] {
            let fill = gradient_fill(first, last);
            let input = decoration_fixture(&fill, decoration, "");
            let plain = decoration_fixture(&fill, "", "");
            let actual = render(&input, 2, 0, 1400, || false).unwrap();
            let plain = render(&plain, 2, 0, 1400, || false).unwrap();
            let a = image::load_from_memory(&actual.data).unwrap().into_rgba8();
            let b = image::load_from_memory(&plain.data).unwrap().into_rgba8();
            let changed_blue = a.pixels().zip(b.pixels()).filter(|(a, b)|
                a != b && i16::from(a[2]) - i16::from(a[0]) > 40).count();
            if last > 0 {
                assert!(changed_blue > 50,
                    "{decoration}: the later blue gradient stop must paint the decoration");
                assert_eq!(actual.page_text.as_ref().unwrap().text, "MMMMMM");
            } else {
                assert_exact_pixels(a.as_raw(), b.as_raw(), "transparent decoration must not paint");
            }
            crop_matches(&input, &actual, actual.width / 8, actual.height / 8,
                actual.width / 2, actual.height / 2);
        }
    }
}

#[test]
fn pptx_gradient_decoration_respects_explicit_underline_and_solid_alpha() {
    let green = r#"<a:uFill><a:solidFill><a:srgbClr val="008000"/></a:solidFill></a:uFill>"#;
    let input = decoration_fixture(&gradient_fill(0, 100_000), r#"u="sng""#, green);
    let plain = decoration_fixture(&gradient_fill(0, 100_000), "", "");
    let actual = render(&input, 2, 0, 1400, || false).unwrap();
    let plain = render(&plain, 2, 0, 1400, || false).unwrap();
    let a = image::load_from_memory(&actual.data).unwrap().into_rgba8();
    let b = image::load_from_memory(&plain.data).unwrap().into_rgba8();
    assert!(a.pixels().zip(b.pixels()).filter(|(a, b)|
        a != b && i16::from(a[1]) - i16::from(a[0]) > 30).count() > 50);

    let fill = gradient_fill(50_000, 50_000).replace("0000FF", "FF0000");
    let solid = r#"<a:solidFill><a:srgbClr val="FF0000"><a:alpha val="50000"/></a:srgbClr></a:solidFill>"#;
    let decoration = r#"u="sng" strike="dblStrike""#;
    let actual = render(&decoration_fixture(&fill, decoration, ""), 2, 0, 1400, || false).unwrap();
    let expected = render(&decoration_fixture(solid, decoration, ""), 2, 0, 1400, || false).unwrap();
    let a = image::load_from_memory(&actual.data).unwrap().into_rgba8();
    let b = image::load_from_memory(&expected.data).unwrap().into_rgba8();
    let error: u64 = a.as_raw().iter().zip(b.as_raw()).map(|(a, b)| u64::from(a.abs_diff(*b))).sum();
    assert!(error as f64 / (a.as_raw().len() as f64) < 1.0);
}

#[test]
fn pptx_pattern_marks_stay_at_document_positions_in_zoom_detail() {
    for pattern in ["cross", "smGrid", "lgGrid", "horz", "vert"] {
        let input = slide_fixture(&format!(r#"<p:sp><p:nvSpPr><p:cNvPr id="70" name="Pattern"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="6096000" cy="3810000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:pattFill prst="{pattern}"><a:fgClr><a:srgbClr val="000000"/></a:fgClr><a:bgClr><a:srgbClr val="FFFFFF"/></a:bgClr></a:pattFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>"#));
        let pres = deckcraft_pptx::import(&input).unwrap();
        let side = pres.slide_size.width.max(pres.slide_size.height).ceil() as u32;
        let base = render(&input, 2, 0, side, || false).unwrap();
        let base_pixels = image::load_from_memory(&base.data).unwrap().into_rgba8();
        let detail = render_region(&input, 2, 0, Region {
            left: 72.0 / pres.slide_size.width, top: 72.0 / pres.slide_size.height,
            right: 552.0 / pres.slide_size.width, bottom: 372.0 / pres.slide_size.height,
            width: 960, height: 600,
        }, || false).unwrap();
        let detail = image::load_from_memory(&detail.data).unwrap().into_rgba8();
        let sx = base.width as f64 / pres.slide_size.width;
        let sy = base.height as f64 / pres.slide_size.height;
        for row in 1..10 {
            for col in 1..10 {
                // The same interior hole must survive a 2x detail repaint.
                let x = 6 * col + 3;
                let y = 6 * row + 3;
                let a = base_pixels.get_pixel(((72 + x) as f64 * sx).floor() as u32,
                    ((72 + y) as f64 * sy).floor() as u32);
                let b = detail.get_pixel(2 * x, 2 * y);
                assert!(a[0] > 240 && b[0] > 240,
                    "{pattern}: base and detail must retain the same document-space hole");
            }
        }
        assert!(detail.pixels().filter(|p| p[0] < 30).count() > 100,
            "{pattern}: retaining holes must not discard the foreground");
    }

    let grouped_pattern = |pattern: &str, child_w: i32, child_h: i32| {
        let cx = child_w * 12_700;
        let cy = child_h * 12_700;
        slide_fixture(&format!(r#"<p:grpSp><p:nvGrpSpPr><p:cNvPr id="70" name="Scaled pattern"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="7620000" cy="5080000"/><a:chOff x="0" y="0"/><a:chExt cx="{cx}" cy="{cy}"/></a:xfrm></p:grpSpPr><p:sp><p:nvSpPr><p:cNvPr id="71" name="Pattern child"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="{cx}" cy="{cy}"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:pattFill prst="{pattern}"><a:fgClr><a:srgbClr val="000000"/></a:fgClr><a:bgClr><a:srgbClr val="FFFFFF"/></a:bgClr></a:pattFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp></p:grpSp>"#))
    };
    // Large local coordinates are ordinary after group scaling. A stripe's
    // length does not consume the independent bound on how many are recorded.
    for (pattern, child_w, child_h, stripe, hole) in [
        ("horz", 14_400, 400, (550_u32, 6_u32), (550_u32, 3_u32)),
        ("vert", 600, 14_400, (6_u32, 370_u32), (3_u32, 370_u32)),
    ] {
        let input = grouped_pattern(pattern, child_w, child_h);
        let pres = deckcraft_pptx::import(&input).unwrap();
        let side = pres.slide_size.width.max(pres.slide_size.height).ceil() as u32;
        let base = render(&input, 2, 0, side, || false).unwrap();
        let base = image::load_from_memory(&base.data).unwrap().into_rgba8();
        let detail = render_region(&input, 2, 0, Region {
            left: 0.0, top: 0.0,
            right: 600.0 / pres.slide_size.width, bottom: 400.0 / pres.slide_size.height,
            width: 1200, height: 800,
        }, || false).unwrap();
        let detail = image::load_from_memory(&detail.data).unwrap().into_rgba8();
        for (pixels, scale) in [(&base, 1), (&detail, 2)] {
            let mark = pixels.get_pixel(stripe.0 * scale, stripe.1 * scale);
            let gap = pixels.get_pixel(hole.0 * scale, hole.1 * scale);
            assert!(mark.0[..3].iter().all(|c| *c < 10),
                "{pattern}: a grouped stripe must reach its far authored boundary at {scale}x");
            assert!(gap.0[..3].iter().all(|c| *c > 240),
                "{pattern}: extending a stripe must preserve the adjacent document-space hole at {scale}x");
        }
    }

    // The unchanged 2000 cap includes a final start at 12000pt. At12006pt no
    // next stripe is visible yet; beyond it return an error, not a partial fill.
    for (pattern, child_w, child_h) in [
        ("horz", 600, 12_007), ("vert", 12_007, 400),
        ("cross", 12_007, 400), ("cross", 600, 12_007),
    ] {
        let input = grouped_pattern(pattern, child_w, child_h);
        assert_eq!(render(&input, 2, 0, 720, || false).unwrap_err(),
            "PPTX renderer could not complete the image within supported bounds");
        assert_eq!(render_region(&input, 2, 0, Region {
            left: 0.0, top: 0.0, right: 600.0 / 720.0, bottom: 400.0 / 540.0,
            width: 1200, height: 800,
        }, || false).unwrap_err(),
            "PPTX renderer could not complete the image within supported bounds");
        let boundary = grouped_pattern(pattern, child_w.min(12_006), child_h.min(12_006));
        assert!(render(&boundary, 2, 0, 720, || false).is_ok(),
            "{pattern}: a fresh render must recover and preserve the final complete stripe");
    }
}

#[test]
fn pptx_frame_patterns_keep_holes_and_union_translucent_intersections() {
    for pattern in ["cross", "smGrid", "lgGrid"] {
        for alpha in [100_000, 50_000] {
            let input = slide_fixture(&format!(r#"<p:sp><p:nvSpPr><p:cNvPr id="70" name="Pattern frame"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="6096000" cy="3810000"/></a:xfrm><a:prstGeom prst="frame"><a:avLst/></a:prstGeom><a:pattFill prst="{pattern}"><a:fgClr><a:srgbClr val="000000"><a:alpha val="{alpha}"/></a:srgbClr></a:fgClr><a:bgClr><a:srgbClr val="FFFF00"/></a:bgClr></a:pattFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>"#));
            let pres = deckcraft_pptx::import(&input).unwrap();
            let detail = render_region(&input, 2, 0, Region {
                left: 72.0 / pres.slide_size.width, top: 72.0 / pres.slide_size.height,
                right: 552.0 / pres.slide_size.width, bottom: 372.0 / pres.slide_size.height,
                width: 960, height: 600,
            }, || false).unwrap();
            let pixels = image::load_from_memory(&detail.data).unwrap().into_rgba8();
            // Interior pixels avoid antialiasing. The 6pt cell origin lies inside
            // the frame border; the center of the frame is an authored hole.
            let intersection = pixels.get_pixel(12, 12);
            let horizontal = pixels.get_pixel(18, 12);
            let vertical = pixels.get_pixel(12, 18);
            let background = pixels.get_pixel(18, 18);
            let hole = pixels.get_pixel(480, 300);
            assert!(background[0] > 240 && background[1] > 240 && background[2] < 10);
            assert!(hole[0] > 240 && hole[1] > 240 && hole[2] > 240,
                "{pattern}: foreground union must retain the authored frame hole");
            for stripe in [horizontal, vertical] {
                assert!(intersection.0.iter().zip(stripe.0.iter()).all(|(a, b)| a.abs_diff(*b) <= 3),
                    "{pattern}: an intersection must paint exactly once, like an isolated stripe");
            }
            if alpha == 100_000 {
                assert!(intersection[0] < 10 && intersection[1] < 10 && intersection[2] < 10,
                    "{pattern}: even-odd shape clipping must not cancel stripe intersections");
            } else {
                assert!((20..235).contains(&intersection[0]) && (20..235).contains(&intersection[1])
                    && intersection[2] < 10, "{pattern}: foreground opacity must remain translucent");
            }
        }
    }
}

#[test]
fn pptx_tiled_picture_keeps_intrinsic_period_when_detail_changes_decode_bucket() {
    let mut encoded = Cursor::new(Vec::new());
    image::RgbImage::from_fn(2048, 512, |x, y| image::Rgb(match (x < 1024, y < 256) {
        (true, true) => [255, 0, 0],
        (false, true) => [0, 0, 255],
        (true, false) => [0, 255, 0],
        (false, false) => [255, 255, 0],
    })).write_to(&mut encoded, image::ImageFormat::Png).unwrap();
    // 1,048,576 source pixels: comfortably within the existing admission bounds.
    // 2048 x 512 at 12.5% and the existing 0.75 pt/px convention is 192 x 48 pt.
    let source = presentation(AUDIO, &encoded.into_inner());
    // Whole-tile translations must preserve the same repeating fill and edge coverage.
    for (tx, ty) in [(0, 0), (4_876_800, 1_219_200), (-4_876_800, -1_219_200)] {
    let tiled = r#"<p:sp><p:nvSpPr><p:cNvPr id="70" name="Intrinsic tiles"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="6096000" cy="3810000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:blipFill><a:blip r:embed="rIdPoster"/><a:tile sx="12500" sy="12500" tx="0" ty="0" algn="tl" flip="none"/></a:blipFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>"#;
    let tiled = tiled.replace(r#"tx="0" ty="0""#, &format!(r#"tx="{tx}" ty="{ty}""#));
    let input = rewrite_parts(&source, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        replace_tree(&String::from_utf8(data).unwrap(), &tiled).into_bytes()
    });
    let pres = deckcraft_pptx::import(&input).unwrap();
    assert!(pres.slides[0].shapes.iter().any(|shape| matches!(&shape.fill,
        Some(deckcraft_model::Fill::Picture(fill)) if matches!(&fill.mode,
            deckcraft_model::style::PictureMode::Tile { sx, sy, .. }
                if *sx == 0.125 && *sy == 0.125))));
    let base = render(&input, 2, 0,
        pres.slide_size.width.max(pres.slide_size.height).ceil() as u32, || false).unwrap();
    let base_pixels = image::load_from_memory(&base.data).unwrap().into_rgba8();
    let detail = render_region(&input, 2, 0, Region {
        left: 72.0 / pres.slide_size.width, top: 72.0 / pres.slide_size.height,
        right: 552.0 / pres.slide_size.width, bottom: 372.0 / pres.slide_size.height,
        width: 1920, height: 1200,
    }, || false).unwrap();
    assert_eq!((detail.width, detail.height), (1920, 1200));
    let detail_pixels = image::load_from_memory(&detail.data).unwrap().into_rgba8();
    let sx = base.width as f64 / pres.slide_size.width;
    let sy = base.height as f64 / pres.slide_size.height;
    for tile in 0..2 {
        for (x, y, expected) in [
            (36u32, 9u32, [255, 0, 0, 255]),
            (132, 9, [0, 0, 255, 255]),
            (36, 33, [0, 255, 0, 255]),
            (132, 33, [255, 255, 0, 255]),
        ] {
            let x = x + tile * 192;
            let a = base_pixels.get_pixel(((72 + x) as f64 * sx).floor() as u32,
                ((72 + y) as f64 * sy).floor() as u32);
            let b = detail_pixels.get_pixel(4 * x, 4 * y);
            assert_eq!(a.0, expected, "full-page tile period must use the intrinsic picture size");
            assert_eq!(b.0, expected, "detail must retain the same authored tile positions");
        }
    }
    // Probe the far edges as well: a negative shift can run out of recorded tiles.
    let edge = base_pixels.get_pixel((540.0 * sx).floor() as u32, (369.0 * sy).floor() as u32);
    assert_eq!(edge.0, [255, 0, 0, 255], "tile translation must cover the full shape");
    assert_eq!(detail_pixels.get_pixel(4 * 468, 4 * 297).0, [255, 0, 0, 255],
        "detail must retain tile coverage at the far edges");
    // Tiled images still cannot claim opaque rectangular Auto-theme placement hints.
    assert!(base.raster_regions.is_none());
    assert!(detail.raster_regions.is_none());
    }
}

fn shared_x_fixture(missing_first_x: bool, explicit_y: bool) -> Vec<u8> {
    let frame = r#"<p:graphicFrame><p:nvGraphicFramePr><p:cNvPr id="70" name="Shared X axis"/><p:cNvGraphicFramePr/><p:nvPr/></p:nvGraphicFramePr><p:xfrm><a:off x="914400" y="914400"/><a:ext cx="6096000" cy="3810000"/></p:xfrm><a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/chart"><c:chart xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart" r:id="rIdSharedX"/></a:graphicData></a:graphic></p:graphicFrame>"#;
    let input = slide_fixture(frame);
    let input = rewrite_parts(&input, |name, data| {
        let (end, extra) = match name {
            "ppt/slides/_rels/slide1.xml.rels" => ("</Relationships>",
                r#"<Relationship Id="rIdSharedX" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/chart" Target="../charts/shared-x.xml"/>"#),
            "[Content_Types].xml" => ("</Types>",
                r#"<Override PartName="/ppt/charts/shared-x.xml" ContentType="application/vnd.openxmlformats-officedocument.drawingml.chart+xml"/>"#),
            _ => return data,
        };
        String::from_utf8(data).unwrap().replace(end, &format!("{extra}{end}")).into_bytes()
    });
    let first_x = if missing_first_x { "" } else { r#"<c:pt idx="0"><c:v>0</c:v></c:pt>"# };
    let bounds = if explicit_y {
        r#"<c:valAx><c:axPos val="l"/><c:scaling><c:min val="0"/><c:max val="10"/></c:scaling></c:valAx>"#
    } else { "" };
    let chart = format!(r#"<c:chartSpace xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><c:chart><c:plotArea><c:scatterChart><c:scatterStyle val="marker"/><c:ser><c:idx val="0"/><c:order val="0"/><c:spPr><a:solidFill><a:srgbClr val="FF0000"/></a:solidFill></c:spPr><c:xVal><c:numLit><c:ptCount val="2"/>{first_x}<c:pt idx="1"><c:v>1</c:v></c:pt></c:numLit></c:xVal><c:yVal><c:numLit><c:ptCount val="2"/><c:pt idx="0"><c:v>2</c:v></c:pt><c:pt idx="1"><c:v>2</c:v></c:pt></c:numLit></c:yVal></c:ser><c:ser><c:idx val="1"/><c:order val="1"/><c:spPr><a:solidFill><a:srgbClr val="0000FF"/></a:solidFill></c:spPr><c:xVal><c:numLit><c:ptCount val="2"/><c:pt idx="0"><c:v>9</c:v></c:pt><c:pt idx="1"><c:v>10</c:v></c:pt></c:numLit></c:xVal><c:yVal><c:numLit><c:ptCount val="2"/><c:pt idx="0"><c:v>8</c:v></c:pt><c:pt idx="1"><c:v>8</c:v></c:pt></c:numLit></c:yVal></c:ser></c:scatterChart>{bounds}</c:plotArea></c:chart></c:chartSpace>"#);
    let mut source = zip::ZipArchive::new(Cursor::new(&input)).unwrap();
    let mut output = zip::ZipWriter::new(Cursor::new(Vec::new()));
    let options = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
    for i in 0..source.len() {
        let mut part = source.by_index(i).unwrap();
        let name = part.name().unwrap().into_owned();
        let mut data = Vec::new();
        part.read_to_end(&mut data).unwrap();
        output.start_file(name, options).unwrap();
        output.write_all(&data).unwrap();
    }
    output.start_file("ppt/charts/shared-x.xml", options).unwrap();
    output.write_all(chart.as_bytes()).unwrap();
    output.finish().unwrap().into_inner()
}

#[test]
fn pptx_scatter_series_share_x_extent_including_missing_x_fallback() {
    for missing_first_x in [false, true] {
        for explicit_y in [false, true] {
            let input = shared_x_fixture(missing_first_x, explicit_y);
            let pres = deckcraft_pptx::import(&input).unwrap();
            let chart = pres.slides[0].shapes.iter().find_map(|s| match &s.kind {
                deckcraft_model::ShapeKind::Chart(c) => Some(c),
                _ => None,
            }).unwrap();
            assert_eq!(chart.kind, deckcraft_model::chart::ChartType::Scatter);
            assert_eq!(chart.series[0].x_values,
                vec![if missing_first_x { None } else { Some(0.0) }, Some(1.0)]);
            assert_eq!(chart.series[1].x_values, vec![Some(9.0), Some(10.0)]);
            assert_eq!(chart.y_min, explicit_y.then_some(0.0));
            assert_eq!(chart.y_max, explicit_y.then_some(10.0));
            let page = render(&input, 2, 0, 1400, || false).unwrap();
            let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
            let center = |channel: usize| {
                let mut count = 0u64;
                let mut sum = 0u64;
                for (x, _, pixel) in pixels.enumerate_pixels() {
                    if pixel[channel] > 200 && pixel[1] < 50 && pixel[2 - channel] < 50 {
                        count += 1;
                        sum += u64::from(x);
                    }
                }
                assert!(count > 30, "both imported series must paint visible markers");
                sum as f64 / count as f64
            };
            assert!(center(2) - center(0) > f64::from(page.width) * 0.25,
                "the red X=0..1 series and blue X=9..10 series must remain horizontally separated");
            if !missing_first_x && explicit_y {
                assert!(chart.legend.is_none(), "this witness must not reorder legend entries");
                let reordered = rewrite_parts(&input, |name, data| {
                    if name != "ppt/charts/shared-x.xml" { return data; }
                    let mut xml = String::from_utf8(data).unwrap();
                    let first = xml.find("<c:ser>").unwrap();
                    let middle = first + xml[first..].find("</c:ser>").unwrap() + "</c:ser>".len();
                    let end = middle + xml[middle..].find("</c:ser>").unwrap() + "</c:ser>".len();
                    let reversed = format!("{}{}", &xml[middle..end], &xml[first..middle]);
                    xml.replace_range(first..end, &reversed);
                    xml.into_bytes()
                });
                let reordered = render(&reordered, 2, 0, 1400, || false).unwrap();
                let reordered = image::load_from_memory(&reordered.data).unwrap().into_rgba8();
                // Explicit series colors and disjoint markers preserve draw-order semantics.
                assert_exact_pixels(pixels.as_raw(), reordered.as_raw(),
                    "numeric X labels must not change when disjoint series are reordered");
            }
            crop_matches(&input, &page, page.width / 8, page.height / 8,
                page.width / 2, page.height / 2);
        }
    }
    // Explicit bounds constrain marks, even when the authored values exceed them.
    let input = shared_x_fixture(false, true);
    for kind in ["scatter", "column", "bar", "line", "area"] {
        let input = rewrite_parts(&input, |name, data| {
            if name != "ppt/charts/shared-x.xml" { return data; }
            let mut xml = String::from_utf8(data).unwrap()
                .replace("<c:v>2</c:v>", "<c:v>12</c:v>");
            if kind != "scatter" {
                let tag = if kind == "column" || kind == "bar" { "bar" } else { kind };
                xml = xml.replace("scatterChart", &format!("{tag}Chart"))
                    .replace("<c:scatterStyle val=\"marker\"/>",
                        if kind == "column" { "<c:barDir val=\"col\"/>" }
                        else if kind == "bar" { "<c:barDir val=\"bar\"/>" } else { "" })
                    .replace("c:xVal", "c:cat").replace("c:yVal", "c:val");
            }
            xml.into_bytes()
        });
        let pres = deckcraft_pptx::import(&input).unwrap();
        let shape = pres.slides[0].shapes.iter().find(|shape|
            matches!(&shape.kind, deckcraft_model::ShapeKind::Chart(_))).unwrap();
        let deckcraft_model::ShapeKind::Chart(chart) = &shape.kind else { unreachable!() };
        assert_eq!((chart.y_min, chart.y_max), (Some(0.0), Some(10.0)));
        assert_eq!(chart.series[0].values, vec![Some(12.0); 2]);
        let page = render(&input, 2, 0, 1400, || false).unwrap();
        let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
        let x = shape.xfrm.as_ref().unwrap();
        let sx = f64::from(page.width) / pres.slide_size.width;
        let sy = f64::from(page.height) / pres.slide_size.height;
        let mut blue_marks = 0;
        for (px, py, pixel) in pixels.enumerate_pixels() {
            if (pixel[0] > 200 && pixel[1] < 50 && pixel[2] < 50)
                || (pixel[2] > 200 && pixel[0] < 50 && pixel[1] < 50) {
                if pixel[2] > 200 && pixel[0] < 50 && pixel[1] < 50 { blue_marks += 1; }
                assert!(f64::from(px) >= x.x * sx - 1.0 && f64::from(px) <= (x.x + x.w) * sx + 1.0
                    && f64::from(py) >= x.y * sy - 1.0 && f64::from(py) <= (x.y + x.h) * sy + 1.0,
                    "{kind}: out-of-range marks must not paint over neighboring slide content");
            }
        }
        assert!(blue_marks > 30, "{kind}: the in-range blue series must stay visible");
        crop_matches(&input, &page, page.width / 8, page.height / 8,
            page.width / 2, page.height / 2);
    }

    // The same ordinary bar/column path must retain an authored point override,
    // while its other point and the other series keep their series colors.
    for direction in ["col", "bar"] {
        let point_input = rewrite_parts(&shared_x_fixture(false, true), |name, data| {
            if name != "ppt/charts/shared-x.xml" { return data; }
            String::from_utf8(data).unwrap()
                .replace("scatterChart", "barChart")
                .replace(r#"<c:scatterStyle val="marker"/>"#, &format!(r#"<c:barDir val="{direction}"/>"#))
                .replacen("<c:xVal>", r#"<c:dPt><c:idx val="0"/><c:spPr><a:solidFill><a:srgbClr val="00FF00"/></a:solidFill></c:spPr></c:dPt><c:xVal>"#, 1)
                .replace("c:xVal", "c:cat").replace("c:yVal", "c:val").into_bytes()
        });
        let pres = deckcraft_pptx::import(&point_input).unwrap();
        let chart = pres.slides[0].shapes.iter().find_map(|shape| match &shape.kind {
            deckcraft_model::ShapeKind::Chart(chart) => Some(chart), _ => None,
        }).unwrap();
        assert_eq!(chart.series[0].point_fills.len(), 1);
        assert_eq!(chart.series[0].point_fills[0].0, 0);
        assert!(chart.series[1].point_fills.is_empty());
        for detail in [false, true] {
            let page = if detail {
                render_region(&point_input, 2, 0, Region {
                    left: 72.0 / 720.0, top: 72.0 / 540.0,
                    right: 552.0 / 720.0, bottom: 372.0 / 540.0,
                    width: 960, height: 600,
                }, || false).unwrap()
            } else { render(&point_input, 2, 0, 720, || false).unwrap() };
            let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
            for channel in 0..3 {
                assert!(pixels.pixels().filter(|p| p[channel] > 200
                    && p[(channel + 1) % 3] < 50 && p[(channel + 2) % 3] < 50).count() > 100,
                    "{direction}: point override and both series colors must survive, detail={detail}");
            }
        }

        // Data labels use a distinct chart-frame boundary. The title leaves room
        // above the plot for a valid maximum-value column label; the right gutter
        // likewise holds a valid horizontal-bar label. Neither may be plot-clipped.
        let label_input = |show: bool| rewrite_parts(&point_input, |name, data| {
            if name != "ppt/charts/shared-x.xml" { return data; }
            String::from_utf8(data).unwrap()
                .replace("<c:plotArea>", r#"<c:title><c:tx><c:rich><a:p><a:r><a:t>Chart</a:t></a:r></a:p></c:rich></c:tx></c:title><c:plotArea>"#)
                .replace("<c:v>2</c:v>", "<c:v>14</c:v>")
                .replace("<c:v>8</c:v>", "<c:v>10</c:v>")
                .replace("</c:barChart>", &format!(r#"<c:dLbls><c:showVal val="{}"/></c:dLbls></c:barChart>"#, u8::from(show)))
                .into_bytes()
        });
        let shown = label_input(true);
        let hidden = label_input(false);
        for detail in [false, true] {
            let paint = |input: &[u8]| {
                let page = if detail {
                    render_region(input, 2, 0, Region {
                        left: 40.0 / 720.0, top: 0.0,
                        right: 680.0 / 720.0, bottom: 420.0 / 540.0,
                        width: 1280, height: 840,
                    }, || false).unwrap()
                } else { render(input, 2, 0, 720, || false).unwrap() };
                image::load_from_memory(&page.data).unwrap().into_rgba8()
            };
            let actual = paint(&shown);
            let control = paint(&hidden);
            assert_eq!(actual.dimensions(), control.dimensions());
            let (scale, offset) = if detail { (2.0, 40.0) } else { (1.0, 0.0) };
            let mut gutter_ink = 0;
            for (x, y, pixel) in actual.enumerate_pixels() {
                if pixel == control.get_pixel(x, y) { continue; }
                let px = f64::from(x) / scale + offset;
                let py = f64::from(y) / scale;
                assert!((71.5..=552.5).contains(&px) && (71.5..=372.5).contains(&py),
                    "{direction}: data labels must stay inside the chart frame, detail={detail}");
                // Plot geometry from this fixture: x1 = 0.96*w; y0 = 0.04*h + 2.4*base.
                let outside_plot = if direction == "bar" { px > 72.0 + 480.0 * 0.96 + 1.0 }
                    else { py < 72.0 + 300.0 * 0.04 + 2.4 * (300.0 / 22.0) - 1.0 };
                if outside_plot { gutter_ink += 1; }
            }
            assert!(gutter_ink > 5,
                "{direction}: valid labels outside the plot must stay visible inside the chart, detail={detail}");
        }
        let full = render(&shown, 2, 0, 1400, || false).unwrap();
        crop_matches(&shown, &full, full.width / 8, full.height / 8, full.width / 2, full.height / 2);
    }
}

#[test]
fn pptx_audio_glyph_geometry_is_independent_of_poster_pixel_dimensions() {
    let fixture = |side| {
        let mut encoded = Cursor::new(Vec::new());
        image::RgbImage::from_pixel(side, side, image::Rgb([217, 17, 191]))
            .write_to(&mut encoded, image::ImageFormat::Png).unwrap();
        let input = presentation(AUDIO, &encoded.into_inner());
        rewrite_parts(&input, |name, data| {
            if name != "ppt/slides/slide1.xml" { return data; }
            replace_tree(&String::from_utf8(data).unwrap(), PICTURE).into_bytes()
        })
    };
    // The same 72pt authored media shape and identical solid poster content.
    // Only the encoded bitmap's sampling resolution changes.
    let input = fixture(72);
    let reference = fixture(144);
    let pres = deckcraft_pptx::import(&input).unwrap();
    assert!(pres.slides[0].shapes.iter().any(|s|
        matches!(&s.kind, deckcraft_model::ShapeKind::Media(c) if !c.video && c.poster.is_some())));
    let actual = render(&input, 2, 0, 1400, || false).unwrap();
    let expected = render(&reference, 2, 0, 1400, || false).unwrap();
    let a = image::load_from_memory(&actual.data).unwrap().into_rgba8();
    let b = image::load_from_memory(&expected.data).unwrap().into_rgba8();
    assert!(a.pixels().filter(|p| p[0] < 80 && p[1] > 80 && p[1] < 150 && p[2] > 180).count() > 30,
        "the static speaker glyph must remain visible");
    assert!(a.as_raw() == b.as_raw(),
        "poster resolution must not change the speaker glyph's position or size");
    crop_matches(&reference, &expected, expected.width / 10, expected.height / 2,
        expected.width / 4, expected.height / 4);
}

fn doughnut_fixture(chart_fill: Option<&str>) -> Vec<u8> {
    let input = shared_x_fixture(false, false);
    rewrite_parts(&input, |name, data| {
        if name == "ppt/slides/slide1.xml" {
            return String::from_utf8(data).unwrap().replace(
                r#"<p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/>"#,
                r#"<p:bg><p:bgPr><a:solidFill><a:srgbClr val="11BF5B"/>"#).into_bytes();
        }
        if name != "ppt/charts/shared-x.xml" { return data; }
        let fill = chart_fill.map(|color| format!(r#"<c:spPr><a:solidFill><a:srgbClr val="{color}"/></a:solidFill></c:spPr>"#)).unwrap_or_default();
        format!(r#"<c:chartSpace xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><c:chart><c:plotArea><c:doughnutChart><c:holeSize val="50"/><c:ser><c:idx val="0"/><c:order val="0"/><c:dPt><c:idx val="0"/><c:spPr><a:solidFill><a:srgbClr val="FF0000"/></a:solidFill></c:spPr></c:dPt><c:dPt><c:idx val="1"/><c:spPr><a:solidFill><a:srgbClr val="0000FF"/></a:solidFill></c:spPr></c:dPt><c:val><c:numLit><c:ptCount val="2"/><c:pt idx="0"><c:v>1</c:v></c:pt><c:pt idx="1"><c:v>1</c:v></c:pt></c:numLit></c:val></c:ser></c:doughnutChart></c:plotArea></c:chart>{fill}</c:chartSpace>"#).into_bytes()
    })
}

#[test]
fn pptx_doughnut_hole_preserves_slide_and_authored_chart_backgrounds() {
    for (fill, center_color) in [(None, [17, 191, 91, 255]), (Some("E4B51B"), [228, 181, 27, 255])] {
        let input = doughnut_fixture(fill);
        let pres = deckcraft_pptx::import(&input).unwrap();
        let shape = pres.slides[0].shapes.iter().find(|s|
            matches!(&s.kind, deckcraft_model::ShapeKind::Chart(c)
                if c.kind == deckcraft_model::chart::ChartType::Doughnut && c.hole_size == 0.5)).unwrap();
        let x = shape.xfrm.as_ref().unwrap();
        assert_eq!((x.x, x.y, x.w, x.h), (72.0, 72.0, 480.0, 300.0));
        let page = render(&input, 2, 0, 1400, || false).unwrap();
        let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
        let cx = ((x.x + x.w / 2.0) * f64::from(page.width) / pres.slide_size.width).round() as u32;
        let cy = ((x.y + x.h / 2.0) * f64::from(page.height) / pres.slide_size.height).round() as u32;
        assert_eq!(pixels.get_pixel(cx, cy).0, center_color,
            "a doughnut hole must expose the existing background, not opaque white");
        for channel in [0, 2] {
            assert!(pixels.pixels().filter(|p| p[channel] > 200 && p[1] < 50 && p[2 - channel] < 50).count() > 100,
                "both imported ring sectors must remain visible");
        }
        assert!(!page.page_text.as_ref().unwrap().complete, "chart text remains explicitly partial");
        if fill.is_none() {
            let legend = rewrite_parts(&input, |name, data| {
                if name != "ppt/charts/shared-x.xml" { return data; }
                String::from_utf8(data).unwrap()
                    .replace("<c:val>", r#"<c:cat><c:strLit><c:ptCount val="2"/><c:pt idx="0"><c:v>Red</c:v></c:pt><c:pt idx="1"><c:v>Blue</c:v></c:pt></c:strLit></c:cat><c:val>"#)
                    .replace("</c:chart>", r#"<c:legend><c:legendPos val="b"/></c:legend></c:chart>"#)
                    .into_bytes()
            });
            let legend = render(&legend, 2, 0, 1400, || false).unwrap();
            let legend_pixels = image::load_from_memory(&legend.data).unwrap().into_rgba8();
            let below_ring = ((x.y + x.h * 0.88) * f64::from(legend.height) / pres.slide_size.height) as u32;
            for channel in [0, 2] {
                assert!(legend_pixels.enumerate_pixels().filter(|(_, y, p)|
                    *y >= below_ring && p[channel] > 200 && p[1] < 50 && p[2 - channel] < 50).count() > 30,
                    "legend swatches must retain the authored red/blue sector colors");
            }
        }
        crop_matches(&input, &page, page.width / 8, page.height / 8, page.width / 2, page.height / 2);
    }
}

#[test]
fn pptx_transparent_chart_title_and_duplicate_legends_follow_the_slide_paragraph() {
    // A real OOXML paragraph, title and two separate category nodes, no explicit chart fill.
    let prefix = "Report ".repeat(25) + "snapshot 📊";
    let heading = shape(71, "", "", "", &paragraph(&run(&prefix, 900), "", 11))
        .replace(r#"y="914400""#, r#"y="0""#).replace(r#"cy="3810000""#, r#"cy="457200""#);
    let duplicate = "Office a\u{0311}b אבג";
    let footer_text = "Notes reviewed ".repeat(14) + "here";
    let source = shape(73, "", "", "", &paragraph(&run("Source", 1000), "", 12))
        .replace(r#"y="914400""#, r#"y="450000""#).replace(r#"cy="3810000""#, r#"cy="228600""#);
    let footer = shape(72, "", "", "", &paragraph(&run(&footer_text, 900), "", 10))
        .replace(r#"y="914400""#, r#"y="0""#).replace(r#"cy="3810000""#, r#"cy="5300000""#)
        .replace(r#"anchor="t""#, r#"anchor="b""#);
    let input = rewrite_parts(&doughnut_fixture(None), |name, data| match name {
        "ppt/slides/slide1.xml" => String::from_utf8(data).unwrap()
            .replace("<p:graphicFrame>", &format!("{heading}<p:graphicFrame>" )).replace("</p:spTree>", &format!("{source}{footer}</p:spTree>")).into_bytes(),
        "ppt/theme/theme1.xml" => String::from_utf8(data).unwrap().replace(r#"typeface="Calibri""#, r#"typeface="Ubuntu""#).into_bytes(),
        "ppt/charts/shared-x.xml" => String::from_utf8(data).unwrap()
            .replace("<c:chart>", r#"<c:chart><c:title><c:tx><c:rich><a:bodyPr/><a:lstStyle/><a:p><a:r><a:t>Summary</a:t></a:r></a:p></c:rich></c:tx></c:title>"#)
            .replace("<c:val>", &format!(r#"<c:cat><c:strLit><c:ptCount val="2"/><c:pt idx="0"><c:v>{duplicate}</c:v></c:pt><c:pt idx="1"><c:v>{duplicate}</c:v></c:pt></c:strLit></c:cat><c:val>"#))
            .replace("</c:chart>", r#"<c:legend><c:legendPos val="b"/></c:legend></c:chart>"#).into_bytes(),
        _ => data,
    });
    let mut pres = deckcraft_pptx::import(&input).unwrap();
    let read = |pres: &deckcraft_model::Presentation| selection::slide(pres, 0, &mut || Ok(())).unwrap();
    let page = read(&pres);
    let expected = format!("{prefix}\nSummary\n{duplicate}\n{duplicate}\nSource\n{footer_text}");
    assert_eq!(page.text, expected);
    assert!(!page.complete);
    let both: Vec<_> = page.boxes.iter().filter(|b| page.text.encode_utf16().skip(b.start as usize)
        .take((b.end - b.start) as usize).eq("Office".encode_utf16())).collect();
    assert_eq!(both.len(), 2);
    assert!(both[0].end < both[1].start && both[0].bounds[2] < both[1].bounds[0]);
    assert!(page.glyphs.iter().any(|g| g.start > both[1].end && g.resolved_rtl == Some(true)));
    // PowerPoint disables optional Latin ligatures; retain the real shared combining cluster.
    let cluster = both[0].end + 1;
    let base = page.glyphs.iter().find(|g| g.start == cluster).unwrap();
    let mark = page.glyphs.iter().find(|g| g.start == cluster + 1).unwrap();
    assert_eq!(base.bounds, mark.bounds);
    let mid = |b: [f32; 4]| [f64::from(b[0]+b[2])/2.0, f64::from(b[1]+b[3])/2.0];
    let a = mid(page.glyphs[0].bounds);
    let b = mid(both[1].bounds);
    let context = |pres: &deckcraft_model::Presentation, points| selection::slide_context(pres, 0, points, &mut || Ok(()));
    let forward = context(&pres, [a,b]).unwrap();
    let reverse = context(&pres, [b,a]).unwrap();
    assert_ne!(forward.windows[0], forward.windows[1]);
    assert_eq!(forward.windows, [reverse.windows[1], reverse.windows[0]]);
    assert_eq!(forward.page.text, reverse.page.text);
    assert_eq!(forward.total as usize, expected.encode_utf16().count());
    // The native seek windows are symmetric about the contacted scalar unless truncated. Both
    // actual endpoints below are over 128 ASCII units from each end; infer their original hits
    // from the delivered windows (not the buffered page). The leading O/trailing e are LTR.
    let office_start = both[0].start;
    let office_end = both[1].end;
    let edge = |g: &selection::TextBox, leading: bool| {
        let [l,t,r,b] = g.bounds; [f64::from(if leading { 0.9*l+0.1*r } else { 0.1*l+0.9*r }), f64::from(t+b)/2.0]
    };
    let left = edge(page.glyphs.iter().find(|g| g.start == office_start).unwrap(), true);
    let right = edge(page.glyphs.iter().find(|g| g.end == office_end).unwrap(), false);
    for (pts, indices) in [([left,right], [0,1]), ([right,left], [1,0])] {
        let selected = context(&pres, pts).unwrap();
        let start = selected.origin + selected.windows[indices[0]].0 + 128;
        let end = selected.origin + selected.windows[indices[1]].1 - 128;
        assert_eq!((start,end), (office_start,office_end));
        let units: Vec<_> = page.text.encode_utf16().skip(start as usize).take((end-start) as usize).collect();
        assert_eq!(String::from_utf16(&units).unwrap(), format!("{duplicate}\nOffice"));
    }
    let footer_pt = mid(page.boxes.last().unwrap().bounds);
    assert!(context(&pres, [b,footer_pt]).unwrap().page.text.ends_with("here"));
    assert!(context(&pres, [footer_pt,b]).unwrap().page.text.ends_with("here"));
    let painted = render(&input, 2, 0, 1400, || false).unwrap();
    assert_eq!(painted.page_text.as_ref().unwrap().text, expected);
    let pixels = image::load_from_memory(&painted.data).unwrap().into_rgba8();
    for word in both {
        let [l,t,r,b] = word.bounds;
        assert!(((t*pixels.height() as f32) as u32..(b*pixels.height() as f32).ceil() as u32).any(|y|
            ((l*pixels.width() as f32) as u32..(r*pixels.width() as f32).ceil() as u32).any(|x| {
                let p = pixels.get_pixel(x,y).0; p[0] == p[1] && p[1] == p[2] && p[0] < 175
            })), "the two separate legend boxes must cover real chart text ink");
    }
    let region_pixels = crop_matches(&input, &painted, 0, 0, painted.width, painted.height);
    assert_eq!(pixels.as_raw(), region_pixels.as_raw(), "full raster with and without text placement");
    // The ordinary layer retains both paragraph and chart text behind a later opaque rectangle.
    let mut cover = pres.slides[0].shapes[0].clone();
    cover.text = None;
    cover.fill = Some(deckcraft_model::Fill::solid(deckcraft_model::ColorRef::rgb(deckcraft_model::Rgba::BLACK)));
    let frame = cover.xfrm.as_mut().unwrap();
    frame.x = 0.0; frame.y = 0.0; frame.w = pres.slide_size.width; frame.h = pres.slide_size.height;
    std::sync::Arc::make_mut(&mut pres.slides[0]).shapes.push(cover);
    assert_eq!(read(&pres).text, expected);
    std::sync::Arc::make_mut(&mut pres.slides[0]).shapes.pop();
    // Both an overlay and the two subsequently painted sector values retain their own offsets.
    let deckcraft_model::ShapeKind::Chart(c) = &mut std::sync::Arc::make_mut(&mut pres.slides[0]).shapes[1].kind else { unreachable!() };
    c.legend_overlay = true;
    assert_eq!(read(&pres).text, expected);
    let deckcraft_model::ShapeKind::Chart(c) = &mut std::sync::Arc::make_mut(&mut pres.slides[0]).shapes[1].kind else { unreachable!() };
    c.legend_overlay = false; c.series[0].data_labels = Some(true);
    let values = read(&pres);
    let value_start = values.text[..values.text.find("\n1\n1\nSource").unwrap()].encode_utf16().count() as u32 + 1;
    let value_glyph = |start| values.glyphs.iter().find(|g| g.start == start).unwrap();
    let one = edge(value_glyph(value_start), true);
    let two = edge(value_glyph(value_start + 2), false);
    for (points, order) in [([one,two], [0,1]), ([two,one], [1,0])] {
        let selected = context(&pres, points).unwrap();
        assert_eq!(selected.origin + selected.windows[order[0]].0 + 128, value_start);
        assert_eq!(selected.origin + selected.windows[order[1]].1 - 128, value_start + 3);
    }
    assert!(context(&pres, [b,footer_pt]).unwrap().page.text.contains("\n1\n1\nSource"));
    assert!(context(&pres, [footer_pt,b]).unwrap().page.text.contains("\n1\n1\nSource"));
    assert!(context(&pres, [left,right]).unwrap().page.text.contains(duplicate));
    assert!(context(&pres, [footer_pt,footer_pt]).unwrap().page.text.ends_with("here"));
    // The chart clip rotates and reflects separately from its upright text transform.
    let shape = &mut std::sync::Arc::make_mut(&mut pres.slides[0]).shapes[1];
    let deckcraft_model::ShapeKind::Chart(c) = &mut shape.kind else { unreachable!() };
    c.title = Some("S".into());
    c.series[0].data_labels = Some(false);
    let frame = shape.xfrm.as_mut().unwrap();
    frame.w = 30.0; frame.rot = 90.0; frame.flip_h = true;
    let bounds = frame.bounds();
    let clipped = read(&pres);
    assert!(!clipped.complete && clipped.text.contains("\nS\n") && !clipped.text.contains(&format!("{duplicate}\n{duplicate}")));
    let end = clipped.text[..clipped.text.find("Source").unwrap()].encode_utf16().count() as u32;
    let start = prefix.encode_utf16().count() as u32 + 1;
    let ink: Vec<_> = clipped.glyphs.iter().filter(|g| g.start >= start && g.end <= end).collect();
    assert!(!ink.is_empty());
    for g in ink {
        let [l,t,r,b] = g.bounds;
        assert!(l >= (bounds.x0 / pres.slide_size.width) as f32 && r <= (bounds.x1 / pres.slide_size.width) as f32
            && t >= (bounds.y0 / pres.slide_size.height) as f32 && b <= (bounds.y1 / pres.slide_size.height) as f32);
    }
}

#[test]
fn undecorated_pie_values_join_the_surrounding_paragraphs() {
    let paragraph_shape = |id, word, y| shape(id, "", "", "", &paragraph(&run(word, 1000), "", 11))
        .replace(r#"y="914400""#, &format!(r#"y="{y}""#)).replace(r#"cy="3810000""#, r#"cy="304800""#);
    let before = paragraph_shape(71, "Before", 0);
    let after = paragraph_shape(72, "After", 4902200);
    for show in [false, true] {
        let input = rewrite_parts(&doughnut_fixture(None), |name, data| match name {
            "ppt/slides/slide1.xml" => String::from_utf8(data).unwrap()
                .replace("<p:graphicFrame>", &format!("{before}<p:graphicFrame>"))
                .replace("</p:spTree>", &format!("{after}</p:spTree>")).into_bytes(),
            "ppt/charts/shared-x.xml" => String::from_utf8(data).unwrap().replace("</c:doughnutChart>",
                &format!(r#"<c:dLbls><c:showVal val="{}"/></c:dLbls></c:doughnutChart>"#, u8::from(show))).into_bytes(),
            _ => data,
        });
        let mut pres = deckcraft_pptx::import(&input).unwrap();
        let chart = pres.slides[0].shapes[1].clone();
        let deckcraft_model::ShapeKind::Chart(c) = &chart.kind else { unreachable!() };
        assert!(c.title.is_none() && c.legend.is_none());
        assert_eq!(c.series_data_labels(&c.series[0]), show);
        let page = selection::slide(&pres, 0, &mut || Ok(())).unwrap();
        assert!(!page.complete);
        let expected = if show { "Before\n1\n1\nAfter" } else { "Before\nAfter" };
        assert_eq!(page.text, expected);
        if show {
            assert_eq!(page.boxes.len(), 4);
            assert_ne!(page.boxes[1].bounds, page.boxes[2].bounds);
            assert!(page.boxes[1].end < page.boxes[2].start);
        }
        let mid = |[l,t,r,b]: [f32;4]| [f64::from(l+r)/2.0, f64::from(t+b)/2.0];
        let a = mid(page.boxes.first().unwrap().bounds);
        let b = mid(page.boxes.last().unwrap().bounds);
        let check = |pres: &deckcraft_model::Presentation, expected: &str| {
            for (point, word) in [(a,"Before"), (b,"After")] {
                let local = selection::slide_context(pres, 0, [point,point], &mut || Ok(())).unwrap();
                assert!(local.page.text.contains(word));
            }
            for points in [[a,b], [b,a]] {
                let range = selection::slide_context(pres, 0, points, &mut || Ok(()));
                assert!(range.unwrap().page.text.contains(expected));
            }
        };
        check(&pres, expected);
        let mut other = chart;
        let deckcraft_model::ShapeKind::Chart(c) = &mut other.kind else { unreachable!() };
        c.title = Some("Other".into());
        std::sync::Arc::make_mut(&mut pres.slides[0]).shapes.push(other);
        check(&pres, expected);
        std::sync::Arc::make_mut(&mut pres.slides[0]).shapes.pop();
        if show {
            // The point API still seeks beyond the ordinary page wire's box limit.
            let chart_shape = &mut std::sync::Arc::make_mut(&mut pres.slides[0]).shapes[1];
            let deckcraft_model::ShapeKind::Chart(c) = &mut chart_shape.kind else { unreachable!() };
            c.series[0].values = vec![Some(1.0); selection::BOX_LIMIT + 1];
            let prefix = selection::slide(&pres, 0, &mut || Ok(())).unwrap();
            assert!(!prefix.complete && !prefix.text.contains("After"));
            let late = selection::slide_context(&pres, 0, [b,b], &mut || Ok(())).unwrap();
            assert!(late.origin > 0 && late.page.text.ends_with("After"));
            assert_eq!(late.total as usize, "Before\n".len() + 2 * (selection::BOX_LIMIT + 1) + "After".len());
            // A real sparse cache checks cancellation while finding the angular denominator,
            // before any layout is offered for the single nonempty value at the end.
            let deckcraft_model::ShapeKind::Chart(c) = &mut std::sync::Arc::make_mut(&mut pres.slides[0]).shapes[1].kind else { unreachable!() };
            c.series[0].values = vec![None; 16384];
            *c.series[0].values.last_mut().unwrap() = Some(1.0);
            let placements = deckcraft_render::place_slide_text(&pres, 0, &mut || Ok(())).unwrap();
            let body = &placements.charts[0].1;
            let ctx = deckcraft_model::resolve::Ctx::for_slide(&pres, &pres.slides[0]).unwrap();
            let mut polls = 0;
            let error = body.visit(&ctx, &mut || { polls += 1; if polls == 3 { Err("stop sparse scan".into()) } else { Ok(()) } },
                |_, _| panic!("cancelled before first sector label")).unwrap_err();
            assert_eq!(error, "stop sparse scan");
            let deckcraft_model::ShapeKind::Chart(c) = &mut std::sync::Arc::make_mut(&mut pres.slides[0]).shapes[1].kind else { unreachable!() };
            c.series[0].values = vec![Some(1.0); 2];
            c.legend = Some("b".into());
            c.categories = vec!["many".into(); 16384];
            let placements = deckcraft_render::place_slide_text(&pres, 0, &mut || Ok(())).unwrap();
            assert_eq!(placements.texts.len(), 2, "only the ordinary paragraphs should be eagerly shaped");
            let chart = &placements.charts[0].1;
            let ctx = deckcraft_model::resolve::Ctx::for_slide(&pres, &pres.slides[0]).unwrap();
            let mut polls = 0;
            assert_eq!(chart.visit(&ctx, &mut || { polls += 1; if polls == 3 { Err("stop legend widths".into()) } else { Ok(()) } },
                |_, _| panic!("cancelled before legend shaping")).unwrap_err(), "stop legend widths");
            let mut shaped = 0;
            assert!(!chart.visit(&ctx, &mut || Ok(()), |_, _| { shaped += 1; Ok(false) }).unwrap());
            assert_eq!(shaped, 1);
            let deckcraft_model::ShapeKind::Chart(c) = &mut std::sync::Arc::make_mut(&mut pres.slides[0]).shapes[1].kind else { unreachable!() };
            c.legend = None;

        }
        let deckcraft_model::ShapeKind::Chart(c) = &mut std::sync::Arc::make_mut(&mut pres.slides[0]).shapes[1].kind else { unreachable!() };
        c.kind = deckcraft_model::chart::ChartType::Pie;
        check(&pres, expected);
        let deckcraft_model::ShapeKind::Chart(c) = &mut std::sync::Arc::make_mut(&mut pres.slides[0]).shapes[1].kind else { unreachable!() };
        c.kind = deckcraft_model::chart::ChartType::Bar;
        for points in [[a,b],[b,a]] {
            assert_eq!(selection::slide_context(&pres, 0, points, &mut || Ok(())).err().as_deref(), Some("Selection crosses omitted chart text"));
        }
        std::sync::Arc::make_mut(&mut pres.slides[0]).shapes.remove(1);
        check(&pres, "Before\nAfter");
    }
}

#[test]
fn filled_radar_legend_uses_the_series_fill_when_its_outline_differs() {
    let input = rewrite_parts(&shared_x_fixture(false, false), |name, data| {
        if name == "ppt/charts/shared-x.xml" { return br#"<c:chartSpace xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><c:chart><c:plotArea><c:radarChart><c:radarStyle val="filled"/><c:ser><c:idx val="0"/><c:order val="0"/><c:tx><c:v>Radar</c:v></c:tx><c:spPr><a:solidFill><a:srgbClr val="E02030"/></a:solidFill><a:ln><a:solidFill><a:srgbClr val="2050D0"/></a:solidFill></a:ln></c:spPr><c:val><c:numLit><c:ptCount val="3"/><c:pt idx="0"><c:v>2</c:v></c:pt><c:pt idx="1"><c:v>4</c:v></c:pt><c:pt idx="2"><c:v>3</c:v></c:pt></c:numLit></c:val></c:ser></c:radarChart></c:plotArea><c:legend><c:legendPos val="b"/></c:legend></c:chart></c:chartSpace>"#.to_vec(); }
        data
    });
    let page = render(&input, 2, 0, 800, || false).unwrap();
    let pixels = image::load_from_memory(&page.data).unwrap().into_rgb8();
    assert_eq!(pixels.dimensions(), (800,600));
    // Interior of the bottom legend key on the original slide; authored line is blue.
    for y in 385..392 { for x in 315..323 {
        assert_eq!(pixels.get_pixel(x,y).0, [0xE0,0x20,0x30], "legend key at ({x},{y})");
    }}
}

#[test]
fn cartesian_axis_titles_and_categories_follow_the_painted_orientation() {
    let title = |text| format!(r#"<c:title><c:tx><c:rich><a:bodyPr/><a:lstStyle/><a:p><a:r><a:t>{text}</a:t></a:r></a:p></c:rich></c:tx></c:title>"#);
    let footer = shape(71, "", "", "", &paragraph(&run("After", 1000), "", 11))
        .replace(r#"y="914400""#, r#"y="4902200""#).replace(r#"cy="3810000""#, r#"cy="304800""#);
    for (direction, bottom, left) in [("col", "Months", "Revenue"), ("bar", "Revenue", "Months")] {
        let input = rewrite_parts(&shared_x_fixture(false, false), |name, data| match name {
            "ppt/charts/shared-x.xml" => format!(r#"<c:chartSpace xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><c:chart><c:plotArea><c:barChart><c:barDir val="{direction}"/><c:ser><c:idx val="0"/><c:order val="0"/><c:cat><c:strLit><c:ptCount val="1"/><c:pt idx="0"><c:v>Q1</c:v></c:pt></c:strLit></c:cat><c:val><c:numLit><c:ptCount val="1"/><c:pt idx="0"><c:v>5</c:v></c:pt></c:numLit></c:val></c:ser><c:dLbls><c:showVal val="1"/></c:dLbls><c:axId val="1"/><c:axId val="2"/></c:barChart><c:catAx><c:axId val="1"/>{}</c:catAx><c:valAx><c:axId val="2"/><c:delete val="1"/><c:axPos val="l"/>{}</c:valAx></c:plotArea></c:chart></c:chartSpace>"#, title("Months"), title("Revenue")).into_bytes(),
            "ppt/slides/slide1.xml" => String::from_utf8(data).unwrap().replace("</p:spTree>", &format!("{footer}</p:spTree>")).into_bytes(),
            _ => data,
        });
        let pres = deckcraft_pptx::import(&input).unwrap();
        let chart = pres.slides[0].shapes.iter().find_map(|s| match &s.kind {
            deckcraft_model::ShapeKind::Chart(c) => Some(c), _ => None,
        }).unwrap();
        assert_eq!(chart.categories.as_slice(), ["Q1"]);
        assert!(chart.y_hidden);
        assert!(chart.series_data_labels(&chart.series[0]));
        let changed = rewrite_parts(&input, |name, data| {
            if name != "ppt/charts/shared-x.xml" { return data; }
            String::from_utf8(data).unwrap().replace("<c:v>Q1</c:v>", "<c:v>Q2</c:v>").into_bytes()
        });
        let pixels = |bytes: &[u8]| image::load_from_memory(&render(bytes, 2, 0, 800, || false).unwrap().data).unwrap().into_rgba8();
        let a = pixels(&input);
        let b = pixels(&changed);
        assert_eq!(a.dimensions(), b.dimensions());
        assert!(a.pixels().zip(b.pixels()).any(|(x,y)| x!=y), "the selected category is painted");
        let no_value = rewrite_parts(&input, |name, data| {
            if name != "ppt/charts/shared-x.xml" { return data; }
            String::from_utf8(data).unwrap().replace(r#"<c:showVal val="1"/>"#, r#"<c:showVal val="0"/>"#).into_bytes()
        });
        let no_value_pixels = pixels(&no_value);
        let no_value_page = selection::slide(&deckcraft_pptx::import(&no_value).unwrap(), 0, &mut || Ok(())).unwrap();
        assert_eq!(no_value_page.text, format!("{bottom}\n{left}\nQ1\nAfter"));
        let page = selection::slide(&pres, 0, &mut || Ok(())).unwrap();
        assert!(!page.complete);
        assert_eq!(page.text, format!("{bottom}\n{left}\nQ1\n5\nAfter"));
        let [l,t,r,bottom_y] = page.boxes[3].bounds;
        assert!(a.enumerate_pixels().any(|(x, y, px)| {
            let center = [(x as f32 + 0.5) / a.width() as f32, (y as f32 + 0.5) / a.height() as f32];
            center[0] >= l && center[0] <= r && center[1] >= t && center[1] <= bottom_y
                && px != no_value_pixels.get_pixel(x, y)
        }), "the value's box must contain paint contributed by showVal");
        let mid = |[l,t,r,b]: [f32;4]| [f64::from(l+r)/2.0,f64::from(t+b)/2.0];
        let a = mid(page.boxes[0].bounds);
        let b = mid(page.boxes[1].bounds);
        let q = mid(page.boxes[2].bounds);
        let value = mid(page.boxes[3].bounds);
        let f = mid(page.boxes[4].bounds);
        assert!(a[0]>b[0] && a[1]>b[1]);
        let start = bottom.len() as u32 + 1;
        let first = page.glyphs.iter().find(|g| g.start==start).unwrap();
        let last = page.glyphs.iter().find(|g| g.end==start+left.len() as u32).unwrap();
        assert!(mid(first.bounds)[1]>mid(last.bounds)[1], "left title reads upwards");
        for points in [[a,q],[q,a],[q,value],[value,q],[value,f],[f,value]] {
            let context = selection::slide_context(&pres,0,points,&mut || Ok(())).unwrap();
            assert_eq!(context.page.text.trim(), page.text);
            assert!(context.page.glyphs.iter().any(|g| g.start == page.boxes[3].start && g.end == page.boxes[3].end));
        }
        use deckcraft_model::chart::ChartType;
        for (kind, hidden, secondary) in [(ChartType::Column,false,false), (ChartType::Combo,true,true), (ChartType::Scatter,true,false)] {
            let mut other = pres.clone();
            let chart = std::sync::Arc::make_mut(&mut other.slides[0]).shapes.iter_mut().find_map(|s| match &mut s.kind {
                deckcraft_model::ShapeKind::Chart(c) => Some(c), _ => None,
            }).unwrap();
            chart.kind = kind;
            chart.y_hidden = hidden;
            chart.y2_hidden = false;
            chart.series[0].secondary_axis = secondary;
            chart.series[0].kind = Some(if secondary { ChartType::Column } else { kind });
            assert!(!selection::slide(&other, 0, &mut || Ok(())).unwrap().text.contains("Q1"));
            // A visible value axis (or unsupported body) leaves a real gap after the axis titles.
            for points in [[b,f],[f,b]] {
                assert_eq!(selection::slide_context(&other,0,points,&mut || Ok(())).err().as_deref(),
                    Some("Selection crosses omitted chart text"));
            }
        }
    }
}

fn finite_extreme_x_fixture(large: bool) -> Vec<u8> {
    rewrite_parts(&shared_x_fixture(false, true), |name, data| {
        if name != "ppt/charts/shared-x.xml" { return data; }
        let mut xml = String::from_utf8(data).unwrap();
        let values = if large { [["-1e308", "-9e307"], ["9e307", "1e308"]] }
            else { [["-10", "-9"], ["9", "10"]] };
        let mut from = 0;
        for [first, last] in values {
            let start = from + xml[from..].find("<c:xVal>").unwrap();
            let end = start + xml[start..].find("</c:xVal>").unwrap() + "</c:xVal>".len();
            let replacement = format!(r#"<c:xVal><c:numLit><c:ptCount val="2"/><c:pt idx="0"><c:v>{first}</c:v></c:pt><c:pt idx="1"><c:v>{last}</c:v></c:pt></c:numLit></c:xVal>"#);
            xml.replace_range(start..end, &replacement);
            from = start + replacement.len();
        }
        xml.into_bytes()
    })
}

#[test]
fn pptx_finite_scatter_x_extremes_preserve_scaled_control_geometry() {
    let input = finite_extreme_x_fixture(true);
    let reference = finite_extreme_x_fixture(false);
    let pres = deckcraft_pptx::import(&input).unwrap();
    let chart = pres.slides[0].shapes.iter().find_map(|s| match &s.kind {
        deckcraft_model::ShapeKind::Chart(c) => Some(c), _ => None,
    }).unwrap();
    assert!(chart.series.iter().flat_map(|s| s.x_values.iter().flatten()).all(|x| x.is_finite()));
    assert!((chart.series[1].x_values[1].unwrap() - chart.series[0].x_values[0].unwrap()).is_infinite(),
        "the imported finite endpoints must exercise an overflowing shared span");
    let page = render(&input, 2, 0, 1400, || false).unwrap();
    let control = render(&reference, 2, 0, 1400, || false).unwrap();
    let centers = |page: &Page| {
        let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
        [0usize, 2].map(|channel| {
            let mut sum = 0u64;
            let mut count = 0u64;
            for (x, _, pixel) in pixels.enumerate_pixels() {
                if pixel[channel] > 200 && pixel[1] < 50 && pixel[2 - channel] < 50 {
                    count += 1; sum += u64::from(x);
                }
            }
            assert!(count > 30, "finite imported series must retain visible markers");
            sum as f64 / count as f64
        })
    };
    let actual = centers(&page);
    for (a, b) in actual.into_iter().zip(centers(&control)) {
        assert!((a - b).abs() < 1.0, "rescaling finite X data must preserve marker positions");
    }
    assert!(actual[1] - actual[0] > f64::from(page.width) * 0.25);
    crop_matches(&input, &page, page.width / 8, page.height / 8, page.width / 2, page.height / 2);
}

#[test]
fn pptx_large_finite_doughnut_values_preserve_relative_sectors() {
    let reference = doughnut_fixture(None);
    let input = rewrite_parts(&reference, |name, data| {
        if name != "ppt/charts/shared-x.xml" { return data; }
        String::from_utf8(data).unwrap().replace("<c:v>1</c:v>", "<c:v>1e308</c:v>").into_bytes()
    });
    let pres = deckcraft_pptx::import(&input).unwrap();
    let chart = pres.slides[0].shapes.iter().find_map(|shape| match &shape.kind {
        deckcraft_model::ShapeKind::Chart(chart) => Some(chart), _ => None,
    }).unwrap();
    let values = &chart.series[0].values;
    assert_eq!(values, &vec![Some(1e308), Some(1e308)]);
    assert!(values.iter().flatten().all(|value| value.is_finite()));
    assert!(values.iter().flatten().sum::<f64>().is_infinite(),
        "finite imported values must exercise an overflowing total");
    let page = render(&input, 2, 0, 1400, || false).unwrap();
    let control = render(&reference, 2, 0, 1400, || false).unwrap();
    let actual = image::load_from_memory(&page.data).unwrap().into_rgba8();
    let expected = image::load_from_memory(&control.data).unwrap().into_rgba8();
    for channel in [0, 2] {
        assert!(expected.pixels().filter(|p| p[channel] > 200 && p[1] < 50 && p[2 - channel] < 50).count() > 100,
            "the control must contain both ring sectors");
    }
    assert_eq!(actual.dimensions(), expected.dimensions());
    assert!(actual.as_raw() == expected.as_raw(),
        "multiplying finite values by a common factor must preserve both relative sectors");
    crop_matches(&input, &page, page.width / 8, page.height / 8, page.width / 2, page.height / 2);
}

#[test]
fn pptx_large_finite_chart_labels_do_not_saturate_to_i64() {
    let source = doughnut_fixture(None);
    for values in [["1e20", "2e20"], ["1e-10", "2e-10"], ["0.02", "0.04"], ["0.12", "0.14"]] {
        let pixels = values.map(|value| {
            let input = rewrite_parts(&source, |name, data| {
                if name != "ppt/charts/shared-x.xml" { return data; }
                String::from_utf8(data).unwrap()
                    .replace("<c:v>1</c:v>", &format!("<c:v>{value}</c:v>"))
                    .replace("</c:doughnutChart>",
                        r#"<c:dLbls><c:showVal val="1"/></c:dLbls></c:doughnutChart>"#)
                    .into_bytes()
            });
            let pres = deckcraft_pptx::import(&input).unwrap();
            let chart = pres.slides[0].shapes.iter().find_map(|shape| match &shape.kind {
                deckcraft_model::ShapeKind::Chart(chart) => Some(chart), _ => None,
            }).unwrap();
            assert!(chart.data_labels);
            assert_eq!(chart.series[0].values, vec![Some(value.parse::<f64>().unwrap()); 2]);
            let page = render(&input, 2, 0, 1400, || false).unwrap();
            image::load_from_memory(&page.data).unwrap().into_rgba8()
        });
        // Equal halves have identical geometry in both inputs; only saved labels differ.
        assert_eq!(pixels[0].dimensions(), pixels[1].dimensions());
        assert!(pixels[0].as_raw() != pixels[1].as_raw(),
            "distinct finite saved values {values:?} must retain distinct data labels");
    }
    for series_show in [false, true] {
        let fixture = |chart_show: bool, series_show: Option<bool>| rewrite_parts(&source, |name, data| {
            if name != "ppt/charts/shared-x.xml" { return data; }
            let mut xml = String::from_utf8(data).unwrap();
            if let Some(show) = series_show {
                xml = xml.replace("<c:val>", &format!(r#"<c:dLbls><c:showVal val="{}"/></c:dLbls><c:val>"#, u8::from(show)));
            }
            xml.replace("</c:doughnutChart>", &format!(r#"<c:dLbls><c:showVal val="{}"/></c:dLbls></c:doughnutChart>"#, u8::from(chart_show))).into_bytes()
        });
        let explicit = render(&fixture(series_show, None), 2, 0, 1400, || false).unwrap();
        let overridden = render(&fixture(!series_show, Some(series_show)), 2, 0, 1400, || false).unwrap();
        assert_exact_pixels(image::load_from_memory(&explicit.data).unwrap().into_rgba8().as_raw(),
            image::load_from_memory(&overridden.data).unwrap().into_rgba8().as_raw(),
            "the series label setting must override the chart setting");
    }
    let missing = |show: bool| rewrite_parts(&source, |name, data| {
        if name != "ppt/charts/shared-x.xml" { return data; }
        String::from_utf8(data).unwrap()
            .replace("<c:doughnutChart>", r#"<c:barChart><c:barDir val="col"/><c:grouping val="clustered"/>"#)
            .replace(r#"<c:holeSize val="50"/>"#, "")
            .replace(r#"<c:pt idx="0"><c:v>1</c:v></c:pt>"#, "")
            .replace(r#"<c:pt idx="1"><c:v>1</c:v></c:pt>"#, "")
            .replace("</c:doughnutChart>", &format!(r#"<c:dLbls><c:showVal val="{}"/></c:dLbls></c:barChart>"#, u8::from(show)))
            .into_bytes()
    });
    let hidden = render(&missing(false), 2, 0, 1400, || false).unwrap();
    let shown = render(&missing(true), 2, 0, 1400, || false).unwrap();
    assert_exact_pixels(image::load_from_memory(&hidden.data).unwrap().into_rgba8().as_raw(),
        image::load_from_memory(&shown.data).unwrap().into_rgba8().as_raw(),
        "missing numeric cache entries must not fabricate zero data labels");
}


#[test]
fn pptx_cropped_picture_keeps_intrinsic_detail_in_base_and_zoomed_regions() {
    let source = image::RgbImage::from_fn(2048, 128, |x, _|
        image::Rgb([if x % 2 == 0 { 0 } else { 255 }; 3]));
    let cropped = image::imageops::crop_imm(&source, 896, 0, 256, 128).to_image();
    let fixture = |image: &image::RgbImage, crop: &str| {
        let mut encoded = Cursor::new(Vec::new());
        image.write_to(&mut encoded, image::ImageFormat::Png).unwrap();
        let package = presentation(AUDIO, &encoded.into_inner());
        let shape = format!(r#"<p:pic><p:nvPicPr><p:cNvPr id="70" name="Cropped detail"/><p:cNvPicPr/><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rIdPoster"/>{crop}<a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="3251200" cy="1625600"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:ln><a:noFill/></a:ln></p:spPr></p:pic>"#);
        rewrite_parts(&package, |name, data| {
            if name != "ppt/slides/slide1.xml" { return data; }
            replace_tree(&String::from_utf8(data).unwrap(), &shape).into_bytes()
        })
    };
    let input = fixture(&source, r#"<a:srcRect l="43750" t="0" r="43750" b="0"/>"#);
    let reference = fixture(&cropped, "");
    let pres = deckcraft_pptx::import(&input).unwrap();
    assert_eq!((pres.slide_size.width, pres.slide_size.height), (720.0, 540.0));
    assert!(pres.slides[0].shapes.iter().any(|shape| matches!(&shape.kind,
        deckcraft_model::ShapeKind::Picture { fill }
            if fill.crop == [0.4375, 0.0, 0.4375, 0.0])));
    // The 256 x 128 pt visible picture has 256 x 128 actual source pixels.
    // Before the fix, base decoding kept only 32 horizontal pixels from the crop;
    // 4x detail kept only 128. Both erased the authored single-pixel stripes.
    for zoom in [1u32, 4] {
        let render_case = |bytes: &[u8]| {
            if zoom == 1 {
                render(bytes, 2, 0,
                    pres.slide_size.width.max(pres.slide_size.height).ceil() as u32, || false).unwrap()
            } else {
                render_region(bytes, 2, 0, Region {
                    left: 72.0 / pres.slide_size.width, top: 72.0 / pres.slide_size.height,
                    right: 328.0 / pres.slide_size.width, bottom: 200.0 / pres.slide_size.height,
                    width: 256 * zoom, height: 128 * zoom,
                }, || false).unwrap()
            }
        };
        let actual = render_case(&input);
        let expected = render_case(&reference);
        let actual_pixels = image::load_from_memory(&actual.data).unwrap().into_rgba8();
        let expected_pixels = image::load_from_memory(&expected.data).unwrap().into_rgba8();
        assert_eq!(actual_pixels.dimensions(), expected_pixels.dimensions());
        let origin = if zoom == 1 { 72 } else { 0 };
        let (mut error, mut count, mut black, mut white) = (0u64, 0u64, 0usize, 0usize);
        // Ignore crop-edge interpolation: compare the same interior source samples.
        for y in origin + 8 * zoom..origin + 120 * zoom {
            for x in origin + 8 * zoom..origin + 248 * zoom {
                let a = actual_pixels.get_pixel(x, y);
                let b = expected_pixels.get_pixel(x, y);
                error += a.0.iter().zip(&b.0).map(|(a, b)| u64::from(a.abs_diff(*b))).sum::<u64>();
                count += 4;
                black += usize::from(b[0] < 64);
                white += usize::from(b[0] > 191);
            }
        }
        assert!(black > 100 && white > 100, "reference must retain contrasting source stripes");
        assert!(error < count, "cropped source must match explicit source crop at {zoom}x");
    }
}


#[test]
fn pptx_finite_y_extremes_preserve_scaled_control_geometry() {
    for positive in [false, true] {
        let fixture = |large: bool| rewrite_parts(&shared_x_fixture(false, true), |name, data| {
            if name != "ppt/charts/shared-x.xml" { return data; }
            let mut xml = String::from_utf8(data).unwrap();
            let values = match (positive, large) {
                (false, false) => [["-10", "-9"], ["9", "10"]],
                (false, true) => [["-1e308", "-9e307"], ["9e307", "1e308"]],
                (true, false) => [["10", "12"], ["15", "17"]],
                (true, true) => [["1e308", "1.2e308"], ["1.5e308", "1.7e308"]],
            };
            let mut from = 0;
            for [first, last] in values {
                let start = from + xml[from..].find("<c:yVal>").unwrap();
                let end = start + xml[start..].find("</c:yVal>").unwrap() + "</c:yVal>".len();
                let replacement = format!(r#"<c:yVal><c:numLit><c:ptCount val="2"/><c:pt idx="0"><c:v>{first}</c:v></c:pt><c:pt idx="1"><c:v>{last}</c:v></c:pt></c:numLit></c:yVal>"#);
                xml.replace_range(start..end, &replacement);
                from = start + replacement.len();
            }
            let (low, high) = match (positive, large) {
                (false, false) => ("-10", "10"),
                (false, true) => ("-1e308", "1e308"),
                (true, false) => ("0", "17"),
                (true, true) => ("0", "1.7e308"),
            };
            let start = xml.find("<c:scaling>").unwrap();
            let end = start + xml[start..].find("</c:scaling>").unwrap() + "</c:scaling>".len();
            xml.replace_range(start..end, &format!(
                r#"<c:scaling><c:min val="{low}"/><c:max val="{high}"/></c:scaling>"#));
            xml.into_bytes()
        });
        let input = fixture(true);
        let control = fixture(false);
        let pres = deckcraft_pptx::import(&input).unwrap();
        let chart = pres.slides[0].shapes.iter().find_map(|shape| match &shape.kind {
            deckcraft_model::ShapeKind::Chart(chart) => Some(chart), _ => None,
        }).unwrap();
        assert!(chart.series.iter().flat_map(|s| s.values.iter().flatten()).all(|v| v.is_finite()));
        assert_eq!(chart.y_min, Some(if positive { 0.0 } else { -1e308 }));
        assert_eq!(chart.y_max, Some(if positive { 1.7e308 } else { 1e308 }));
        let page = render(&input, 2, 0, 1400, || false).unwrap();
        let reference = render(&control, 2, 0, 1400, || false).unwrap();
        let centers = |page: &Page| {
            let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
            [0usize, 2].map(|channel| {
                let (mut sum, mut count) = (0u64, 0u64);
                for (_, y, pixel) in pixels.enumerate_pixels() {
                    if pixel[channel] > 200 && pixel[1] < 50 && pixel[2 - channel] < 50 {
                        count += 1; sum += u64::from(y);
                    }
                }
                assert!(count > 30, "finite Y series must retain visible markers");
                sum as f64 / count as f64
            })
        };
        for (actual, expected) in centers(&page).into_iter().zip(centers(&reference)) {
            assert!((actual - expected).abs() < 1.0,
                "rescaling finite Y values must preserve marker positions");
        }
        crop_matches(&input, &page, page.width / 8, page.height / 8, page.width / 2, page.height / 2);
    }
}


#[test]
fn pptx_percent_bars_preserve_finite_ratios_when_saved_total_overflows() {
    for direction in ["col", "bar"] {
        let fixture = |value: &str, grouping: &str| rewrite_parts(&shared_x_fixture(false, false), |name, data| {
            if name != "ppt/charts/shared-x.xml" { return data; }
            let series: String = ["FF0000", "0000FF"].into_iter().enumerate().map(|(index, color)|
                format!(r#"<c:ser><c:idx val="{index}"/><c:order val="{index}"/><c:spPr><a:solidFill><a:srgbClr val="{color}"/></a:solidFill></c:spPr><c:cat><c:strLit><c:ptCount val="1"/><c:pt idx="0"><c:v>Total</c:v></c:pt></c:strLit></c:cat><c:val><c:numLit><c:ptCount val="1"/><c:pt idx="0"><c:v>{value}</c:v></c:pt></c:numLit></c:val></c:ser>"#)
            ).collect();
            format!(r#"<c:chartSpace xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><c:chart><c:plotArea><c:barChart><c:barDir val="{direction}"/><c:grouping val="{grouping}"/>{series}</c:barChart></c:plotArea></c:chart></c:chartSpace>"#).into_bytes()
        });
        let reference = fixture("1", "percentStacked");
        for value in ["1e308", "1e-10"] {
            let input = fixture(value, "percentStacked");
            let pres = deckcraft_pptx::import(&input).unwrap();
            let chart = pres.slides[0].shapes.iter().find_map(|shape| match &shape.kind {
                deckcraft_model::ShapeKind::Chart(chart) => Some(chart), _ => None,
            }).unwrap();
            assert_eq!(chart.kind, if direction == "bar" {
                deckcraft_model::chart::ChartType::PercentBar
            } else { deckcraft_model::chart::ChartType::PercentColumn });
            assert!(chart.series.iter().all(|series| series.values == vec![Some(value.parse::<f64>().unwrap())]));
            let page = render(&input, 2, 0, 720, || false).unwrap();
            let control = render(&reference, 2, 0, 720, || false).unwrap();
            let actual = image::load_from_memory(&page.data).unwrap().into_rgba8();
            let expected = image::load_from_memory(&control.data).unwrap().into_rgba8();
            for channel in [0usize, 2] {
                assert!(expected.pixels().filter(|p| p[channel] > 200 && p[1] < 50 && p[2 - channel] < 50).count() > 100,
                    "control must retain both visible percentage segments");
            }
            assert_eq!(actual.dimensions(), expected.dimensions());
            assert!(actual.as_raw() == expected.as_raw(),
                "finite percentages must keep the same geometry at unit scale {value}");
        }
        // Ordinary bars use the same saved values but their own value axis.
        // Unit changes may change labels, never the colored segment geometry.
        let reference = fixture("1", "clustered");
        let control = render(&reference, 2, 0, 720, || false).unwrap();
        let expected = image::load_from_memory(&control.data).unwrap().into_rgba8();
        for value in ["1e-10", "1e-13", "1e-300"] {
            let input = fixture(value, "clustered");
            let page = render(&input, 2, 0, 720, || false).unwrap();
            let actual = image::load_from_memory(&page.data).unwrap().into_rgba8();
            assert_eq!(actual.dimensions(), expected.dimensions());
            for channel in [0usize, 2] {
                let colored = |pixel: &image::Rgba<u8>| pixel[channel] > 200 && pixel[1] < 50 && pixel[2 - channel] < 50;
                assert!(expected.pixels().filter(|p| colored(p)).count() > 100);
                assert!(actual.pixels().zip(expected.pixels()).all(|(a, b)| colored(a) == colored(b)),
                    "ordinary {direction} geometry must survive unit scale {value}");
            }
            crop_matches(&input, &page, page.width / 8, page.height / 8, page.width / 2, page.height / 2);
        }
    }
}


#[test]
fn pptx_stretched_picture_retains_source_axes_in_group_and_detail() {
    // Two-pixel checks survive Mitchell reconstruction at 2x detail; one-pixel
    // checks sit at Nyquist and lose contrast even without source downsampling.
    let source = image::RgbImage::from_fn(2048, 128, |x, y|
        image::Rgb([if (x / 2 + y / 2) % 2 == 0 { 0 } else { 255 }; 3]));
    let cropped = image::imageops::crop_imm(&source, 768, 0, 512, 128).to_image();
    let fixture = |image: &image::RgbImage, grouped: bool| {
        let mut encoded = Cursor::new(Vec::new());
        image.write_to(&mut encoded, image::ImageFormat::Png).unwrap();
        let package = presentation(AUDIO, &encoded.into_inner());
        let (offset, width, crop) = if grouped {
            (0, 406400, r#"<a:srcRect l="37500" t="0" r="37500" b="0"/>"#)
        } else { (914400, 6502400, "") };
        let picture = format!(r#"<p:pic><p:nvPicPr><p:cNvPr id="70" name="Stretched detail"/><p:cNvPicPr/><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rIdPoster"/>{crop}<a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr><a:xfrm><a:off x="{offset}" y="{offset}"/><a:ext cx="{width}" cy="1625600"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:ln><a:noFill/></a:ln></p:spPr></p:pic>"#);
        let shape = if grouped {
            format!(r#"<p:grpSp><p:nvGrpSpPr><p:cNvPr id="71" name="16:1 group"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="6502400" cy="1625600"/><a:chOff x="0" y="0"/><a:chExt cx="406400" cy="1625600"/></a:xfrm></p:grpSpPr>{picture}</p:grpSp>"#)
        } else { picture };
        rewrite_parts(&package, |name, data| {
            if name != "ppt/slides/slide1.xml" { return data; }
            replace_tree(&String::from_utf8(data).unwrap(), &shape).into_bytes()
        })
    };
    let input = fixture(&source, true);
    let reference = fixture(&cropped, false);
    let pres = deckcraft_pptx::import(&input).unwrap();
    assert_eq!((pres.slide_size.width, pres.slide_size.height), (720.0, 540.0));
    assert!(pres.slides[0].shapes.iter().any(|s| matches!(&s.kind,
        deckcraft_model::ShapeKind::Group { child, .. } if child.w == 32.0 && child.h == 128.0)));
    // Both images display the same512x128 source pixels. The old area-average
    // request reduced the grouped source to512x32: only128x32 survive its crop.
    for detail in [false, true] {
        let render_case = |bytes: &[u8]| if detail {
            render_region(bytes, 2, 0, Region {
                left: 72.0 / 720.0, top: 72.0 / 540.0,
                right: 584.0 / 720.0, bottom: 200.0 / 540.0,
                width: 1024, height: 128,
            }, || false).unwrap()
        } else { render(bytes, 2, 0, 720, || false).unwrap() };
        let actual = image::load_from_memory(&render_case(&input).data).unwrap().into_rgba8();
        let expected = image::load_from_memory(&render_case(&reference).data).unwrap().into_rgba8();
        assert_eq!(actual.dimensions(), expected.dimensions());
        let (origin, width) = if detail { (0, 1024) } else { (72, 512) };
        let (mut error, mut count, mut black, mut white) = (0u64, 0u64, 0usize, 0usize);
        for y in origin + 8..origin + 120 {
            for x in origin + 16..origin + width - 16 {
                let a = actual.get_pixel(x, y);
                let b = expected.get_pixel(x, y);
                error += a.0.iter().zip(&b.0).map(|(a, b)| u64::from(a.abs_diff(*b))).sum::<u64>();
                count += 4;
                black += usize::from(b[0] < 64);
                white += usize::from(b[0] > 191);
            }
        }
        assert!(black > 100 && white > 100, "reference must contain available source detail");
        assert!(error < count, "grouped/cropped source must match explicit geometry, detail={detail}");
    }
}


#[test]
fn pptx_duotone_resolves_colors_preserves_alpha_and_separates_shared_media_cache() {
    let mut encoded = Cursor::new(Vec::new());
    image::RgbaImage::from_fn(48, 48, |x, y| {
        let value = [0, 128, 255][(x / 16) as usize];
        image::Rgba([value, value, value, [255, 128, 0][(y / 16) as usize]])
    }).write_to(&mut encoded, image::ImageFormat::Png).unwrap();
    let input = presentation(AUDIO, &encoded.into_inner());
    let first = r#"<a:blipFill><a:blip r:embed="rIdPoster"><a:duotone><a:srgbClr val="FF0000"/><a:srgbClr val="0000FF"/></a:duotone></a:blip><a:stretch><a:fillRect/></a:stretch></a:blipFill>"#;
    let second = first.replace(r#"<a:srgbClr val="FF0000"/>"#,
        r#"<a:schemeClr val="accent1"><a:tint val="50000"/></a:schemeClr>"#)
        .replace(r#"<a:srgbClr val="0000FF"/>"#, r#"<a:srgbClr val="FFFFFF"/>"#);
    // One picture and one shape picture-fill share the same media and decode bucket.
    let shapes = format!(r#"<p:pic><p:nvPicPr><p:cNvPr id="71" name="Duotone picture"/><p:cNvPicPr/><p:nvPr/></p:nvPicPr>{}<p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="2438400" cy="1219200"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:ln><a:noFill/></a:ln></p:spPr></p:pic><p:sp><p:nvSpPr><p:cNvPr id="72" name="Duotone fill"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="3657600" y="914400"/><a:ext cx="2438400" cy="1219200"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom>{second}<a:ln><a:noFill/></a:ln></p:spPr></p:sp>"#,
        first.replace("a:blipFill", "p:blipFill"));
    let input = rewrite_parts(&input, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        replace_tree(&String::from_utf8(data).unwrap(), &shapes)
            .replace("<p:cSld>", r#"<p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>"#).into_bytes()
    });
    let pres = deckcraft_pptx::import(&input).unwrap();
    let ctx = deckcraft_model::resolve::Ctx::for_slide(&pres, &pres.slides[0]).unwrap();
    let fills: Vec<_> = pres.slides[0].shapes.iter().filter_map(|shape| match &shape.kind {
        deckcraft_model::ShapeKind::Picture { fill } => Some(fill),
        _ => match &shape.fill { Some(deckcraft_model::Fill::Picture(fill)) => Some(fill), _ => None },
    }).collect();
    assert_eq!(fills.len(), 2);
    assert_eq!(fills[0].media, fills[1].media, "the imported witness must exercise a shared decode-cache identity");
    let colors: Vec<_> = fills.iter().map(|fill| {
        let (dark, light) = fill.adjust.duotone.as_ref().unwrap();
        (ctx.color(dark, None), ctx.color(light, None))
    }).collect();
    assert_eq!((colors[0].0.r, colors[0].0.g, colors[0].0.b), (255, 0, 0));
    assert_ne!(colors[0], colors[1], "the theme-resolved recoloring must differ");
    let check = |page: &Page, left: f64, top: f64, sx: f64, sy: f64| {
        let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
        for (i, (dark, light)) in colors.iter().enumerate() {
            for (row, alpha) in [255u32, 128, 0].into_iter().enumerate() {
                for (col, gray) in [0u32, 128, 255].into_iter().enumerate() {
                    let x = 72.0 + i as f64 * 216.0 + 32.0 + col as f64 * 64.0;
                    let y = 72.0 + 16.0 + row as f64 * 32.0;
                    let pixel = pixels.get_pixel(((x - left) * sx).round() as u32,
                        ((y - top) * sy).round() as u32);
                    for (channel, (a, b)) in [dark.r, dark.g, dark.b].into_iter()
                        .zip([light.r, light.g, light.b]).enumerate() {
                        // Independently compose the known gray-level interpolation over white.
                        let color = (u32::from(a) * (255 - gray) + u32::from(b) * gray + 127) / 255;
                        let expected = ((color * alpha + 127) / 255 + 255 - alpha) as u8;
                        assert!(pixel[channel].abs_diff(expected) <= 2,
                            "picture {i}, source gray {gray}, alpha {alpha}: {:?} vs {expected}", pixel.0);
                    }
                    assert_eq!(pixel[3], 255, "transparent source pixels retain the slide background");
                }
            }
        }
    };
    let full = render(&input, 2, 0, 1400, || false).unwrap();
    check(&full, 0.0, 0.0, f64::from(full.width) / pres.slide_size.width,
        f64::from(full.height) / pres.slide_size.height);
    let detail = render_region(&input, 2, 0, Region {
        left: 72.0 / pres.slide_size.width, top: 72.0 / pres.slide_size.height,
        right: 480.0 / pres.slide_size.width, bottom: 168.0 / pres.slide_size.height,
        width: 1632, height: 384,
    }, || false).unwrap();
    assert_eq!((detail.width, detail.height), (1632, 384));
    check(&detail, 72.0, 72.0, 4.0, 4.0);
}

#[test]
fn pptx_missing_declared_slide_fails_without_renumbering_remaining_pages() {
    assert_eq!(deckcraft_pptx::import(BASE).unwrap().slides.len(), 2);
    for slide in [1, 2] {
        // Keep the existing two-slide declaration and package. Redirect one of
        // its mandatory slide relationships to an absent part, as in an incomplete save.
        let input = rewrite_parts(BASE, |name, data| {
            if name != "ppt/_rels/presentation.xml.rels" { return data; }
            let xml = String::from_utf8(data).unwrap();
            let target = format!("Target=\"slides/slide{slide}.xml\"");
            assert!(xml.contains(&target));
            xml.replace(&target, "Target=\"slides/missing-declared-slide.xml\"").into_bytes()
        });
        let imported = deckcraft_pptx::import(&input).err().expect("a declared slide must not be skipped");
        assert!(imported.to_string().contains("missing-declared-slide.xml"));
        for error in [
            render(&input, 2, 0, 128, || false).unwrap_err(),
            render_region(&input, 2, 0, Region {
                left: 0.0, top: 0.0, right: 1.0, bottom: 1.0, width: 128, height: 96,
            }, || false).unwrap_err(),
            page_text(&input, 2, 0, || false).unwrap_err(),
        ] {
            assert!(error.contains("missing-declared-slide.xml") && error.contains("missing or unreadable"),
                "every reader entry must report the missing slide instead of returning a shorter deck: {error}");
        }
    }
    for (slide, id) in [(1, "rId7"), (2, "rId8")] {
        // An interrupted save may omit the relationship itself, while keeping
        // both declared slides and their parts. Do not silently drop that entry.
        let input = rewrite_parts(BASE, |name, data| {
            if name != "ppt/_rels/presentation.xml.rels" { return data; }
            let xml = String::from_utf8(data).unwrap();
            let relationship = format!(r#"<Relationship Id="{id}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide{slide}.xml"/>"#);
            assert!(xml.contains(&relationship));
            xml.replace(&relationship, "").into_bytes()
        });
        let imported = deckcraft_pptx::import(&input).err().expect("an unresolved declared slide must not be skipped");
        assert!(imported.to_string().contains(id));
        for error in [
            render(&input, 2, 0, 128, || false).unwrap_err(),
            render_region(&input, 2, 0, Region {
                left: 0.0, top: 0.0, right: 1.0, bottom: 1.0, width: 128, height: 96,
            }, || false).unwrap_err(),
            page_text(&input, 2, 0, || false).unwrap_err(),
        ] {
            assert!(error.contains(id) && error.contains("missing or unreadable"),
                "every reader entry must report the unresolved slide relationship: {error}");
        }
    }
}


#[test]
fn pptx_small_tiled_pictures_cover_the_whole_shape_at_base_and_detail() {
    // The first case needs fewer than 200 tiles but has a sub-point period.
    // The second has a period above one point but needs more than 200 tiles.
    for (pixels, width) in [(1u32, 120u32), (2, 480)] {
        let mut encoded = Cursor::new(Vec::new());
        image::RgbImage::from_pixel(pixels, pixels, image::Rgb([255, 0, 0]))
            .write_to(&mut encoded, image::ImageFormat::Png).unwrap();
        let source = presentation(AUDIO, &encoded.into_inner());
        let tiled = format!(r#"<p:sp><p:nvSpPr><p:cNvPr id="70" name="Small tiles"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="{}" cy="1524000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:blipFill><a:blip r:embed="rIdPoster"/><a:tile sx="100000" sy="100000" tx="0" ty="0" algn="tl" flip="none"/></a:blipFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>"#, width * 12700);
        let input = rewrite_parts(&source, |name, data| {
            if name != "ppt/slides/slide1.xml" { return data; }
            replace_tree(&String::from_utf8(data).unwrap(), &tiled)
                .replace("<p:cSld>", r#"<p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>"#)
                .into_bytes()
        });
        let pres = deckcraft_pptx::import(&input).unwrap();
        let base = render(&input, 2, 0,
            pres.slide_size.width.max(pres.slide_size.height).ceil() as u32, || false).unwrap();
        let base_pixels = image::load_from_memory(&base.data).unwrap().into_rgba8();
        let detail = render_region(&input, 2, 0, Region {
            left: 72.0 / pres.slide_size.width, top: 72.0 / pres.slide_size.height,
            right: (72 + width) as f64 / pres.slide_size.width,
            bottom: 192.0 / pres.slide_size.height, width: width * 4, height: 480,
        }, || false).unwrap();
        let detail_pixels = image::load_from_memory(&detail.data).unwrap().into_rgba8();
        let sx = base.width as f64 / pres.slide_size.width;
        let sy = base.height as f64 / pres.slide_size.height;
        for (x, y) in [(4, 4), (width / 2, 60), (width - 4, 116)] {
            assert_eq!(base_pixels.get_pixel(((72 + x) as f64 * sx).floor() as u32,
                ((72 + y) as f64 * sy).floor() as u32).0, [255, 0, 0, 255],
                "{pixels}px tiles must reach the far shape edges in the full page");
            assert_eq!(detail_pixels.get_pixel(x * 4, y * 4).0, [255, 0, 0, 255],
                "{pixels}px tiles must reach the far shape edges in detail");
        }
        assert_eq!(base_pixels.get_pixel((68.0 * sx).floor() as u32,
            (132.0 * sy).floor() as u32).0, [255, 255, 255, 255],
            "repeating paint must remain inside the authored shape");
        assert!(base.raster_regions.is_none());
        assert!(detail.raster_regions.is_none());
    }

    // Four authored fills share one asymmetric tile. Known interior samples distinguish
    // both flip axes, central/corner anchoring and offset parity without another renderer.
    let colors = [[255, 0, 0], [0, 255, 0], [0, 0, 255], [255, 255, 0]];
    let mut encoded = Cursor::new(Vec::new());
    image::RgbImage::from_fn(16, 16, |x, y| image::Rgb(colors[(y / 8 * 2 + x / 8) as usize]))
        .write_to(&mut encoded, image::ImageFormat::Png).unwrap();
    let source = presentation(AUDIO, &encoded.into_inner());
    // Shape 90x75 pt; tile 12x12 pt; authored offsets (+15,-9) pt.
    // First tile origins are respectively (15,-9), (54,22.5), (93,54), (93,-9).
    let cases = [
        ("none", "tl", [(18.0, 6.0, 0), (24.0, 6.0, 1), (18.0, 12.0, 2), (24.0, 12.0, 3)]),
        ("x", "ctr", [(57.0, 25.5, 0), (69.0, 25.5, 1), (57.0, 31.5, 2), (69.0, 31.5, 3)]),
        ("y", "br", [(72.0, 57.0, 0), (78.0, 57.0, 1), (72.0, 69.0, 2), (78.0, 69.0, 3)]),
        ("xy", "tr", [(72.0, 18.0, 0), (84.0, 18.0, 1), (72.0, 6.0, 2), (84.0, 6.0, 3)]),
    ];
    let mut shapes = String::new();
    for (index, (flip, align, _)) in cases.iter().enumerate() {
        let (x, y) = (72 + index % 2 * 108, 72 + index / 2 * 90);
        shapes.push_str(&format!(r#"<p:sp><p:nvSpPr><p:cNvPr id="{}" name="Tile orientation"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="{}" y="{}"/><a:ext cx="1143000" cy="952500"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:blipFill><a:blip r:embed="rIdPoster"/><a:tile sx="100000" sy="100000" tx="190500" ty="-114300" algn="{align}" flip="{flip}"/></a:blipFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>"#,
            80 + index, x * 12700, y * 12700));
    }
    let input = rewrite_parts(&source, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        replace_tree(&String::from_utf8(data).unwrap(), &shapes)
            .replace("<p:cSld>", r#"<p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>"#)
            .into_bytes()
    });
    let pres = deckcraft_pptx::import(&input).unwrap();
    assert_eq!(pres.slides[0].shapes.len(), cases.len());
    for (shape, (flip, align, _)) in pres.slides[0].shapes.iter().zip(&cases) {
        let Some(deckcraft_model::Fill::Picture(fill)) = &shape.fill else { panic!("missing tile fill") };
        let deckcraft_model::style::PictureMode::Tile { flip: actual_flip, align: actual_align, tx, ty, .. } = &fill.mode else { panic!("missing tile mode") };
        assert_eq!((actual_flip.as_str(), actual_align.as_str(), *tx, *ty), (*flip, *align, 15.0, -9.0));
    }
    let base = render(&input, 2, 0, 1400, || false).unwrap();
    let detail = render_region(&input, 2, 0, Region {
        left: 72.0 / pres.slide_size.width, top: 72.0 / pres.slide_size.height,
        right: 270.0 / pres.slide_size.width, bottom: 237.0 / pres.slide_size.height,
        width: 792, height: 660,
    }, || false).unwrap();
    for (page, left, top, sx, sy) in [
        (&base, 0.0, 0.0, base.width as f64 / pres.slide_size.width, base.height as f64 / pres.slide_size.height),
        (&detail, 72.0, 72.0, 4.0, 4.0),
    ] {
        let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
        for (index, (flip, align, probes)) in cases.iter().enumerate() {
            let (x, y) = (72.0 + (index % 2) as f64 * 108.0, 72.0 + (index / 2) as f64 * 90.0);
            for &(px, py, color) in probes {
                let actual = pixels.get_pixel(((x + px - left) * sx).floor() as u32,
                    ((y + py - top) * sy).floor() as u32);
                for (value, expected) in actual.0[..3].iter().zip(colors[color]) {
                    assert!(value.abs_diff(expected) <= 2,
                        "{flip}/{align} tile sample ({px},{py}) has {:?}, expected {:?}", actual.0, colors[color]);
                }
                assert_eq!(actual[3], 255);
            }
        }
        assert!(page.raster_regions.is_none());
    }
}

#[test]
fn pptx_line_and_area_blank_policy_preserves_gaps_zeroes_and_categories() {
    use deckcraft_model::chart::DisplayBlanksAs;
    let source = shared_x_fixture(false, true);
    let fixture = |kind: &str, grouping: &str, policy: &str, values: &[&[Option<f64>]]| {
        rewrite_parts(&source, |name, data| {
            if name != "ppt/charts/shared-x.xml" { return data; }
            let series: String = values.iter().enumerate().map(|(index, values)| {
                let points: String = values.iter().enumerate().filter_map(|(index, value)|
                    value.map(|v| format!(r#"<c:pt idx="{index}"><c:v>{v}</c:v></c:pt>"#))).collect();
                format!(r#"<c:ser><c:idx val="{index}"/><c:order val="{index}"/><c:spPr><a:solidFill><a:srgbClr val="FF0000"/></a:solidFill></c:spPr><c:val><c:numLit><c:ptCount val="5"/>{points}</c:numLit></c:val></c:ser>"#)
            }).collect();
            format!(r#"<c:chartSpace xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><c:chart><c:plotArea><c:{kind}Chart><c:grouping val="{grouping}"/>{series}</c:{kind}Chart><c:valAx><c:axPos val="l"/><c:scaling><c:min val="0"/><c:max val="4"/></c:scaling></c:valAx></c:plotArea>{policy}</c:chart></c:chartSpace>"#).into_bytes()
        })
    };
    let raster = |input: &[u8]| {
        let pres = deckcraft_pptx::import(input).unwrap();
        let image = deckcraft_render::render_slide(&pres, 0,
            &deckcraft_render::RenderOpts { scale: 0.5, ..Default::default() });
        assert!(image.width > 0 && image.height > 0);
        assert!(image.pixels.chunks_exact(4).any(|p| p[0] > 200 && p[1] < 100 && p[2] < 100),
            "the chart must have visible red marks");
        image.pixels
    };
    let missing = [Some(0.0), Some(2.0), None, Some(2.0), Some(0.0)];
    let zero = [Some(0.0), Some(2.0), Some(0.0), Some(2.0), Some(0.0)];
    let span = [Some(0.0), Some(2.0), Some(2.0), Some(2.0), Some(0.0)];
    let left = [Some(0.0), Some(2.0), None, None, None];
    let right = [None, None, None, Some(2.0), Some(0.0)];
    for kind in ["line", "area"] {
        let gap = fixture(kind, "standard", r#"<c:dispBlanksAs val="gap"/>"#, &[&missing]);
        let parsed = deckcraft_pptx::import(&gap).unwrap();
        let chart = parsed.slides[0].shapes.iter().find_map(|s| match &s.kind {
            deckcraft_model::ShapeKind::Chart(chart) => Some(chart), _ => None,
        }).unwrap();
        assert_eq!(chart.display_blanks_as, Some(DisplayBlanksAs::Gap));
        assert_eq!(chart.series[0].values, missing.iter().map(|v| v.map(f64::from)).collect::<Vec<_>>());
        let gaps = raster(&gap);
        let separate = raster(&fixture(kind, "standard", r#"<c:dispBlanksAs val="span"/>"#, &[&left, &right]));
        assert_eq!(gaps, separate, "each gap must retain two independently closed runs");
        let absent = fixture(kind, "standard", "", &[&missing]);
        let parsed = deckcraft_pptx::import(&absent).unwrap();
        assert!(parsed.slides[0].shapes.iter().any(|s|
            matches!(&s.kind, deckcraft_model::ShapeKind::Chart(c) if c.display_blanks_as.is_none())));
        assert_eq!(raster(&absent), gaps, "an absent policy uses the standard chart-type default");
        let zeros = raster(&fixture(kind, "standard", r#"<c:dispBlanksAs val="zero"/>"#, &[&missing]));
        assert_eq!(zeros, raster(&fixture(kind, "standard", "", &[&zero])),
            "missing zero-policy values must paint exactly like real zeroes at their source indices");
        assert_ne!(zeros, gaps);
        assert_eq!(raster(&fixture(kind, "standard", "<c:dispBlanksAs/>", &[&missing])), zeros,
            "the schema default for an existing element without val is zero");
        let spanned = raster(&fixture(kind, "standard", r#"<c:dispBlanksAs val="span"/>"#, &[&missing]));
        if kind == "line" {
            assert_eq!(spanned, raster(&fixture(kind, "standard", "", &[&span])));
            assert_ne!(spanned, gaps);
            assert_ne!(spanned, zeros);
        } else {
            assert_eq!(spanned, gaps, "area charts do not support span and use their gap default");
        }
        for policy in ["", r#"<c:dispBlanksAs val="gap"/>"#, r#"<c:dispBlanksAs val="span"/>"#] {
            assert_eq!(raster(&fixture(kind, "stacked", policy, &[&missing])),
                raster(&fixture(kind, "stacked", "", &[&zero])),
                "stacked lines and areas display blanks as zero");
        }

        // Vary category totals, including missing/zero and signed values, without rewriting saved data.
        let first = [Some(1.0), Some(1.0), None, Some(0.0), Some(-1.0)];
        let second = [Some(1.0), Some(9.0), Some(0.0), Some(0.0), Some(3.0)];
        let first_share = [Some(0.5), Some(0.1), Some(0.0), Some(0.0), Some(-0.25)];
        let second_share = [Some(0.5), Some(0.9), Some(0.0), Some(0.0), Some(0.75)];
        let unit_chart = |input: &[u8]| rewrite_parts(input, |name, data| {
            if name != "ppt/charts/shared-x.xml" { return data; }
            let xml = String::from_utf8(data).unwrap()
                .replace(r#"<c:max val="4"/>"#, r#"<c:max val="1"/>"#)
                .replace(r#"<c:idx val="1"/><c:order val="1"/><c:spPr><a:solidFill><a:srgbClr val="FF0000"/>"#,
                    r#"<c:idx val="1"/><c:order val="1"/><c:spPr><a:solidFill><a:srgbClr val="0000FF"/>"#)
                .replace("<c:val>", r#"<c:cat><c:strLit><c:ptCount val="5"/><c:pt idx="0"><c:v>First</c:v></c:pt><c:pt idx="1"><c:v>Second</c:v></c:pt><c:pt idx="2"><c:v>Missing</c:v></c:pt><c:pt idx="3"><c:v>Zero</c:v></c:pt><c:pt idx="4"><c:v>Signed</c:v></c:pt></c:strLit></c:cat><c:val>"#);
            xml.into_bytes()
        });
        if kind == "area" {
            let lower = [Some(0.25); 5];
            let upper = [Some(0.75); 5];
            let bands = raster(&unit_chart(&fixture(kind, "stacked", "", &[&lower, &upper])));
            assert!(bands.chunks_exact(4).any(|p| p[2] > 200 && p[0] < 100 && p[1] < 100),
                "unequal stacked bands must show both the original red lower band and the blue upper band");
        }
        let percent = unit_chart(&fixture(kind, "percentStacked", r#"<c:dispBlanksAs val="span"/>"#, &[&first, &second]));
        let normalized = unit_chart(&fixture(kind, "stacked", "", &[&first_share, &second_share]));
        let raw = unit_chart(&fixture(kind, "stacked", "", &[&first, &second]));
        let percent_raster = |input: &[u8]| {
            let pres = deckcraft_pptx::import(input).unwrap();
            let image = deckcraft_render::render_slide(&pres, 0,
                &deckcraft_render::RenderOpts { scale: 0.5, ..Default::default() });
            assert!(image.width > 0 && image.height > 0);
            assert!(image.pixels.chunks_exact(4).any(|p| p[2] > 200 && p[0] < 100 && p[1] < 100),
                "the distinct second series must remain visible in the area/line comparison");
            image.pixels
        };
        let pixels = percent_raster(&percent);
        assert_exact_pixels(&pixels, &percent_raster(&normalized), "percentage shares must use each category's total");
        assert!(pixels != percent_raster(&raw), "raw stacked values are not percentage shares");
        let mut altered_first = first_share;
        let mut altered_second = second_share;
        altered_first[1] = Some(0.5);
        altered_second[1] = Some(0.5);
        assert!(pixels != percent_raster(&unit_chart(&fixture(kind, "stacked", "", &[&altered_first, &altered_second]))),
            "equal cumulative tops must still expose the first series' category share");
        let expected_kind = if kind == "line" { deckcraft_model::chart::ChartType::PercentLine }
            else { deckcraft_model::chart::ChartType::PercentArea };
        let mut parsed = deckcraft_pptx::import(&percent).unwrap();
        let slide = std::sync::Arc::make_mut(&mut parsed.slides[0]);
        let chart = slide.shapes.iter_mut().find_map(|s| match &mut s.kind {
            deckcraft_model::ShapeKind::Chart(chart) => Some(chart), _ => None,
        }).unwrap();
        assert_eq!(chart.kind, expected_kind);
        assert_eq!(chart.series[0].values, first.to_vec());
        assert_eq!(chart.series[1].values, second.to_vec());
        assert_eq!(chart.categories, ["First", "Second", "Missing", "Zero", "Signed"]);
        chart.raw = None; // Exercise regenerated grouping instead of raw-part preservation.
        let saved = deckcraft_pptx::export(&parsed).unwrap();
        let saved = deckcraft_pptx::import(&saved).unwrap();
        let chart = saved.slides[0].shapes.iter().find_map(|s| match &s.kind {
            deckcraft_model::ShapeKind::Chart(chart) => Some(chart), _ => None,
        }).unwrap();
        assert_eq!(chart.kind, expected_kind);
        assert_eq!(chart.series[0].values, first.to_vec());
        assert_eq!(chart.series[1].values, second.to_vec());
        assert_eq!(chart.categories, ["First", "Second", "Missing", "Zero", "Signed"]);
    }
}

#[test]
fn pptx_black_shadow_coverage_preserves_occlusion_and_detail_coordinates() {
    // The original RGB is correct: a 35% black shadow on white paper. Only the
    // affine adaptive conversion used to turn that darkening into a pale halo.
    let mut encoded = Cursor::new(Vec::new());
    image::RgbaImage::from_fn(12, 12, |_, y|
        image::Rgba([255, 255, 255, [255, 128, 0][(y / 4) as usize]]))
        .write_to(&mut encoded, image::ImageFormat::Png).unwrap();
    let input = presentation(AUDIO, &encoded.into_inner());
    let shape_xml = r#"<p:sp><p:nvSpPr><p:cNvPr id="70" name="Black shadow"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="1828800" cy="914400"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:ln><a:noFill/></a:ln><a:effectLst><a:outerShdw blurRad="0" dist="646578" dir="2700000" sx="100000" sy="100000" rotWithShape="1"><a:srgbClr val="000000"><a:alpha val="35000"/></a:srgbClr></a:outerShdw></a:effectLst></p:spPr></p:sp>"#;
    let picture = r#"<p:pic><p:nvPicPr><p:cNvPr id="71" name="Actual alpha occluder"/><p:cNvPicPr/><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rIdPoster"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr><a:xfrm><a:off x="2895600" y="1981200"/><a:ext cx="304800" cy="304800"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:ln><a:noFill/></a:ln></p:spPr></p:pic>"#;
    let text = shape(72, "", "<a:noAutofit/>", "",
        &paragraph(&run("A", 2400), r#"algn="l""#, 3000))
        .replace(r#"x="914400""#, r#"x="1524000""#)
        .replace(r#"y="914400""#, r#"y="1905000""#);
    let shapes = format!("{shape_xml}{picture}{text}");
    let input = rewrite_parts(&input, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        replace_tree(&String::from_utf8(data).unwrap(), &shapes)
            .replace("<p:cSld>", r#"<p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>"#).into_bytes()
    });
    let pres = deckcraft_pptx::import(&input).unwrap();
    let opts = deckcraft_render::RenderOpts { scale: 1.0, size: Some((720, 540)), ..Default::default() };
    let original = deckcraft_render::render_slide(&pres, 0, &opts);
    let (role_rgb, role_png, _) = deckcraft_render::render_slide_with_shadow_coverage(&pres, 0, &opts, OUTPUT_LIMIT, &mut || Ok(())).unwrap();
    assert_exact_pixels(&role_rgb.pixels, &original.pixels, "semantic collection must not change the original render");
    let role = image::load_from_memory(&role_png.unwrap()).unwrap().into_rgba8();
    assert_eq!(role.dimensions(), (720, 540));
    assert!(role.pixels().all(|pixel| pixel.0[..3] == [0, 0, 0]));
    assert!(role.pixels().zip(original.pixels.chunks_exact(4)).all(|(role, pixel)| role[3] <= pixel[3]),
        "premultiplied shadow contribution must not exceed final scene alpha");
    let weight = role.get_pixel(220, 160)[3];
    assert!((87..=91).contains(&weight), "35% authored shadow must have actual coverage");
    assert_eq!(role.get_pixel(180, 120)[3], 0, "opaque shape must hide its own shadow");
    assert_eq!(role.get_pixel(232, 158)[3], 0, "opaque image pixels must occlude shadows");
    assert!((42..=47).contains(&role.get_pixel(232, 166)[3]), "half-alpha image must only partly occlude");
    assert!((87..=91).contains(&role.get_pixel(232, 174)[3]), "transparent image pixels must not erase a shadow");
    let pixel = original.pixel(220, 160);
    let paper = 25.0;
    let ink = 235.0;
    let old = paper + (ink - paper) * (1.0 - f64::from(pixel[0]) / 255.0);
    let corrected = old - f64::from(weight) / f64::from(pixel[3]) * ink;
    assert!(old > paper + 40.0, "the fixture must reproduce the old pale halo");
    assert!(corrected >= 0.0 && corrected < paper - 5.0, "semantic correction must preserve a dark shadow");
    let mut ink_pixels = 0;
    let mut edge_pixels = 0;
    for y in 150..180 { for x in 120..150 {
        if original.pixel(x, y)[0] <= 3 {
            ink_pixels += 1;
            assert!(role.get_pixel(x, y)[3] <= 2, "opaque glyph ink must clear shadow contribution");
        } else if (4..150).contains(&original.pixel(x, y)[0]) {
            edge_pixels += 1;
            let expected = f64::from(original.pixel(x, y)[0]) * f64::from(weight) / f64::from(pixel[0]);
            assert!((f64::from(role.get_pixel(x, y)[3]) - expected).abs() < 3.0,
                "glyph antialiasing must attenuate shadow coverage by actual alpha");
        }
    }}
    assert!(ink_pixels > 10, "the witness must actually render foreground glyphs");
    assert!(edge_pixels > 3, "the witness must include antialiased glyph edges");

    let region = Region { left: 200.0 / 720.0, top: 144.0 / 540.0,
        right: 256.0 / 720.0, bottom: 184.0 / 540.0, width: 224, height: 160 };
    let page = render_region(&input, 2, 0, region, || false).unwrap();
    let coverage = image::load_from_memory(page.shadow_coverage.as_ref().unwrap()).unwrap().into_rgba8();
    assert_eq!(coverage.dimensions(), (224, 160));
    assert!((87..=91).contains(&coverage.get_pixel(80, 64)[3]), "detail coverage must use the identical region transform");
    let receipt = wire_region(Ok(page), region);
    assert_eq!(&receipt[..4], b"ZFR6");
    assert!(receipt.len() <= OUTPUT_LIMIT);
    assert_eq!(f32::from_le_bytes(receipt[44..48].try_into().unwrap()), region.left as f32);
    let length = u32::from_le_bytes(receipt[40..44].try_into().unwrap()) as usize;
    let role = image::load_from_memory(&receipt[receipt.len() - length..]).unwrap().into_rgba8();
    assert_eq!(role.dimensions(), (224, 160));

    assert_eq!(deckcraft_render::render_slide_with_shadow_coverage(&pres, 0, &opts, OUTPUT_LIMIT,
        &mut || Err("CANCELLED".into())).unwrap_err(), "CANCELLED");
    // A role-budget failure must not be misreported as a successful RGB-only
    // render, and a following ordinary render must remain unaffected.
    assert!(deckcraft_render::render_slide_with_shadow_coverage(&pres, 0, &opts, 1, &mut || Ok(())).is_err());
    assert_exact_pixels(&deckcraft_render::render_slide(&pres, 0, &opts).pixels, &original.pixels, "cancelled shadow collection must leave the original render unchanged");
    let no_shadow = slide_fixture(&shape(73, "", "<a:noAutofit/>", "", &paragraph(&run("Plain", 2400), "", 3000)));
    assert!(render(&no_shadow, 2, 0, 720, || false).unwrap().shadow_coverage.is_none());
}

// Authored OOXML path-gradient regressions. These are independent of the
// rectangle sampler implementation and exercise import, rendering and receipts.
fn authored_path_gradient(kind: &str, focus: [i32;4], alpha: u32) -> String {
    let [l,t,r,b]=focus;
    format!(r#"<a:gradFill><a:gsLst><a:gs pos="0"><a:srgbClr val="FF0000"><a:alpha val="{alpha}"/></a:srgbClr></a:gs><a:gs pos="100000"><a:srgbClr val="0000FF"><a:alpha val="{alpha}"/></a:srgbClr></a:gs></a:gsLst><a:path path="{kind}"><a:fillToRect l="{l}" t="{t}" r="{r}" b="{b}"/></a:path></a:gradFill>"#)
}
fn authored_path_shape(fill: &str, preset: &str) -> Vec<u8> {
    slide_fixture(&format!(r#"<p:sp><p:nvSpPr><p:cNvPr id="70" name="Authored path gradient"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="6096000" cy="3810000"/></a:xfrm><a:prstGeom prst="{preset}"><a:avLst/></a:prstGeom>{fill}<a:ln><a:noFill/></a:ln></p:spPr></p:sp>"#))
}

#[test]
fn pptx_path_gradient_rect_focus_extents_and_rectangular_shape_are_distinct_from_circle() {
    let wide_fill=authored_path_gradient("rect",[25000;4],100000);
    let wide=authored_path_shape(&wide_fill,"rect");
    let point=authored_path_shape(&authored_path_gradient("rect",[50000;4],100000),"rect");
    let rectangle_shape=authored_path_shape(&authored_path_gradient("shape",[25000;4],100000),"rect");
    let circle=authored_path_shape(&authored_path_gradient("circle",[50000;4],100000),"rect");
    let a=render(&wide,2,0,1400,||false).unwrap();
    let b=render(&point,2,0,1400,||false).unwrap();
    let c=render(&rectangle_shape,2,0,1400,||false).unwrap();
    let d=render(&circle,2,0,1400,||false).unwrap();
    for page in [&a,&b,&c] {assert!(!page.note.contains("path gradient geometry is approximated"));}
    assert!(d.note.contains("Some path gradient geometry is approximated"), "circle radius remains an explicitly qualified radial approximation");
    let decode=|p:&Page|image::load_from_memory(&p.data).unwrap().into_rgba8();
    let (a_pixels,b_pixels,c_pixels,d_pixels)=(decode(&a),decode(&b),decode(&c),decode(&d));
    assert_eq!(a_pixels.dimensions(), c_pixels.dimensions());
    assert_exact_pixels(a_pixels.as_raw(), c_pixels.as_raw(), "verified rectangular shape uses rectangular contours");
    assert!(a_pixels != b_pixels, "focus extents must survive even when their centres agree");
    assert!(b_pixels != d_pixels, "rectangle edges cannot use the old circular field");
    let pres=deckcraft_pptx::import(&wide).unwrap();
    let sx=a.width as f64/pres.slide_size.width;
    let sy=a.height as f64/pres.slide_size.height;
    // This point lies strictly inside the authored 25%-inset focus rectangle.
    let px=((72.0+480.0*0.375)*sx) as u32;
    let py=((72.0+300.0*0.5)*sy) as u32;
    let focus_pixel=a_pixels.get_pixel(px,py);
    assert!(focus_pixel[0]>=253 && focus_pixel[2]<=2,"centre shade must fill the authored focus region");
    assert!(b_pixels.get_pixel(px,py)[2]>40,"point focus must vary at the same location");
    crop_matches(&wide,&a,a.width/8,a.height/8,a.width/2,a.height/2);
    crop_matches(&rectangle_shape,&c,c.width/8,c.height/8,c.width/2,c.height/2);
    crop_matches(&circle,&d,d.width/8,d.height/8,d.width/2,d.height/2);
}

#[test]
fn pptx_path_gradient_unimplemented_geometry_is_visible_with_specific_fidelity_note() {
    for (kind,focus,preset) in [
        ("shape",[50000;4],"triangle"),("circle",[25000;4],"rect"),
        ("rect",[-10000,0,0,0],"rect"),("rect",[80000,50000,80000,50000],"rect"),
    ] {
        let input=authored_path_shape(&authored_path_gradient(kind,focus,100000),preset);
        let page=render(&input,2,0,1000,||false).unwrap();
        assert!(page.note.contains("Some path gradient geometry is approximated"),"{kind}: {}",page.note);
        let pixels=image::load_from_memory(&page.data).unwrap().into_rgba8();
        assert!(pixels.pixels().any(|p|p[0].abs_diff(p[2])>30),"{kind}: approximation must keep visible colour");
        let region=Region {left:0.1,top:0.1,right:0.8,bottom:0.8,width:700,height:500};
        let detail=render_region(&input,2,0,region,||false).unwrap();
        assert!(detail.note.contains("Some path gradient geometry is approximated"));
    }
    let unknown=authored_path_shape(&authored_path_gradient("unknown",[50000;4],100000),"rect");
    assert!(render(&unknown,2,0,1000,||false).err().unwrap().contains("Path gradient kind"));
}

#[test]
fn pptx_path_gradient_text_decorations_alpha_selection_and_detail_stay_aligned() {
    let fill=authored_path_gradient("rect",[25000;4],50000);
    let input=rewrite_parts(&text_fill_fixture(&fill,false),|name,data|{
        if name!="ppt/slides/slide1.xml" {return data}
        String::from_utf8(data).unwrap().replace(r#"b="1" i="1""#,r#"b="1" i="1" u="sng" strike="sngStrike""#).into_bytes()
    });
    let full=render(&input,2,0,1400,||false).unwrap();
    assert_eq!(full.page_text.as_ref().unwrap().text,"MMMMMM");
    assert!(full.page_text.as_ref().unwrap().complete);
    crop_matches(&input,&full,full.width/8,full.height/8,full.width/2,full.height/2);
    let constant=fill.replace("0000FF","FF0000");
    let a=render(&text_fill_fixture(&constant,false),2,0,1400,||false).unwrap();
    let b=render(&text_fill_fixture(r#"<a:solidFill><a:srgbClr val="FF0000"><a:alpha val="50000"/></a:srgbClr></a:solidFill>"#,false),2,0,1400,||false).unwrap();
    let a=image::load_from_memory(&a.data).unwrap().into_rgba8();
    let b=image::load_from_memory(&b.data).unwrap().into_rgba8();
    let sum:u64=a.as_raw().iter().zip(b.as_raw()).map(|(a,b)|u64::from(a.abs_diff(*b))).sum();
    assert!(sum as f64/(a.as_raw().len() as f64)<1.0,"constant path-gradient alpha must agree with solid text");
}

#[test]
fn pptx_path_gradient_note_follows_used_theme_fill_and_not_unused_theme_entries() {
    let fill=authored_path_gradient("shape",[50000;4],100000);
    let theme=|input:&[u8]|rewrite_parts(input,|name,data| {
        if name!="ppt/theme/theme1.xml" {return data}
        let mut xml=String::from_utf8(data).unwrap();
        let start=xml.find("<a:fillStyleLst>").unwrap()+"<a:fillStyleLst>".len();
        let end=xml.find("</a:fillStyleLst>").unwrap();
        xml.replace_range(start..end,&format!("{fill}{fill}{fill}"));xml.into_bytes()
    });
    let direct=authored_path_shape(&authored_path_gradient("rect",[25000;4],100000),"rect");
    let unused=theme(&direct);
    let exact=render(&unused,2,0,1000,||false).unwrap();
    assert!(!exact.note.contains("path gradient geometry is approximated"),"unused theme geometry must not warn");
    let inherited=rewrite_parts(&authored_path_shape("","triangle"),|name,data| {
        if name!="ppt/slides/slide1.xml" {return data}
        String::from_utf8(data).unwrap().replace("</p:spPr>",
            r#"</p:spPr><p:style><a:fillRef idx="1"><a:schemeClr val="accent1"/></a:fillRef></p:style>"#).into_bytes()
    });
    let used=render(&theme(&inherited),2,0,1000,||false).unwrap();
    assert!(used.note.contains("Some path gradient geometry is approximated"),"resolved theme fill must warn when applied");
    let hidden=rewrite_parts(&theme(&inherited),|name,data| {
        if name!="ppt/slides/slide1.xml" {return data}
        String::from_utf8(data).unwrap().replace(r#"id="70" name="Authored path gradient""#,
            r#"id="70" name="Authored path gradient" hidden="1""#).into_bytes()
    });
    assert!(!render(&hidden,2,0,1000,||false).unwrap().note.contains("path gradient geometry is approximated"));
}

// Rendered radial-approximation behavior, not full OOXML conformance. The half-diagonal
// radius models this renderer; fillToRect alone does not establish that radius.
// An independent scalar calculation checks its raster/alpha/detail behavior.
// Three stops avoid the separate two-color ramp approximation. The fixture
// authors an opaque white slide and a 480 x 300pt rectangle at (72, 72).
fn authored_centered_point_circle_gray(alpha: u32) -> Vec<u8> {
    let stops = [(0,"000000"),(50000,"FFFFFF"),(100000,"000000")]
        .into_iter().map(|(position,color)| format!(
            r#"<a:gs pos="{position}"><a:srgbClr val="{color}"><a:alpha val="{alpha}"/></a:srgbClr></a:gs>"#))
        .collect::<String>();
    authored_path_shape(&format!(r#"<a:gradFill><a:gsLst>{stops}</a:gsLst><a:path path="circle"><a:fillToRect l="50000" t="50000" r="50000" b="50000"/></a:path></a:gradFill>"#),"rect")
}

#[test]
fn pptx_centered_point_circle_approximation_has_radial_alpha_and_detail_behavior() {
    for alpha in [100000,50000] {
        let input=authored_centered_point_circle_gray(alpha);
        let full=render(&input,2,0,1400,||false).unwrap();
        let pixels=image::load_from_memory(&full.data).unwrap().into_rgba8();
        let pres=deckcraft_pptx::import(&input).unwrap();
        let sx=full.width as f64/pres.slide_size.width;
        let sy=full.height as f64/pres.slide_size.height;
        let radius=480.0_f64.hypot(300.0)/2.0;
        for (x,y) in [(312.0,222.0),(347.0,222.0),(412.0,222.0),(512.0,222.0),(382.0,302.0)] {
            let px=(x*sx) as u32;
            let py=(y*sy) as u32;
            // Evaluate the independent continuous field at the sampled center.
            let dx=(px as f64+0.5)/sx-312.0;
            let dy=(py as f64+0.5)/sy-222.0;
            let t=(dx.hypot(dy)/radius).clamp(0.0,1.0);
            let gray=255.0*(1.0-(2.0*t-1.0).abs());
            let opacity=alpha as f64/100000.0;
            let expected=(255.0*(1.0-opacity)+gray*opacity).round() as u8;
            let actual=pixels.get_pixel(px,py);
            assert_eq!(actual[3],255,"white slide must remain opaque");
            for channel in 0..3 {
                assert!(actual[channel].abs_diff(expected)<=3,
                    "point circle alpha={alpha} probe=({px},{py}) channel={channel}: got {}, expected {expected}",actual[channel]);
            }
        }
        assert!(full.note.contains("Some path gradient geometry is approximated"), "the radial approximation remains explicitly qualified");
        crop_matches(&input,&full,full.width/8,full.height/8,full.width/2,full.height/2);
        let detail=render_region(&input,2,0,Region {left:0.1,top:0.1,right:0.8,bottom:0.8,width:700,height:500},||false).unwrap();
        assert!(detail.note.contains("Some path gradient geometry is approximated"), "detail must retain the same radial-approximation qualification");
    }
}


#[test]
fn pptx_chart_budget_notice_keeps_unaffected_slides_and_export_content() {
    let input = shared_x_fixture(false, true);
    let ordinary = deckcraft_pptx::import(&input).unwrap();
    assert!(!slide_note(&ordinary, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    let limited = deckcraft_pptx::import_with_chart_budget(&input, 0).unwrap();
    assert_eq!(limited.slides.len(), 2);
    assert!(slide_note(&limited, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart content"));
    assert!(!slide_note(&limited, 1, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    assert!(slide_note(&limited, 0, true, &mut || Ok(())).unwrap().contains("path gradient"));
    let saved = deckcraft_pptx::export(&limited).unwrap();
    let restored = deckcraft_pptx::import(&saved).unwrap();
    let chart = restored.slides[0].shapes.iter().find_map(|s| match &s.kind {
        deckcraft_model::ShapeKind::Chart(c) => Some(c), _ => None,
    }).unwrap();
    assert_eq!(chart.series.len(), 2);
    assert_eq!(chart.series[0].x_values, vec![Some(0.0), Some(1.0)]);
    assert!(!slide_note(&restored, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));

    // ChartEx's over-budget path remains the original opaque fallback rather
    // than manufacturing a Chart merely to carry the reader warning.
    let opaque = rewrite_parts(&input, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        String::from_utf8(data).unwrap().replace(
            "uri=\"http://schemas.openxmlformats.org/drawingml/2006/chart\"",
            "uri=\"http://schemas.openxmlformats.org/drawingml/2006/chartex\"").into_bytes()
    });
    let opaque = deckcraft_pptx::import_with_chart_budget(&opaque, 0).unwrap();
    assert!(opaque.slides[0].shapes.iter().any(|s| s.chart_omitted
        && matches!(&s.kind, deckcraft_model::ShapeKind::Opaque { .. })));
    assert!(slide_note(&opaque, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart content"));
    assert!(!slide_note(&opaque, 1, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
}

#[test]
fn pptx_chart_notice_follows_visible_inheritance_and_cancellation() {
    use deckcraft_model::{Shape, ShapeKind, Xfrm, Placeholder};
    use std::sync::Arc;
    let mut pres = deckcraft_pptx::import(BASE).unwrap();
    let layout_id = pres.slides[0].layout;
    let master_index = pres.masters.iter().position(|m| m.layouts.iter().any(|l| l.id == layout_id)).unwrap();
    let layout_index = pres.masters[master_index].layouts.iter().position(|l| l.id == layout_id).unwrap();
    Arc::make_mut(&mut pres.slides[0]).shapes.clear();
    for master in &mut pres.masters {
        let master = Arc::make_mut(master);
        master.shapes.clear();
        for layout in &mut master.layouts { layout.shapes.clear(); }
    }
    let marker = Shape { chart_omitted: true, xfrm: Some(Xfrm::new(10.0, 10.0, 40.0, 40.0)),
        ..Default::default() };
    Arc::make_mut(&mut pres.masters[master_index]).shapes.push(marker.clone());
    assert!(slide_note(&pres, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    Arc::make_mut(&mut pres.slides[0]).show_master_shapes = false;
    assert!(!slide_note(&pres, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    Arc::make_mut(&mut pres.slides[0]).show_master_shapes = true;
    Arc::make_mut(&mut pres.masters[master_index]).layouts[layout_index].show_master_shapes = false;
    assert!(!slide_note(&pres, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    Arc::make_mut(&mut pres.masters[master_index]).layouts[layout_index].show_master_shapes = true;
    Arc::make_mut(&mut pres.masters[master_index]).shapes[0].ph = Some(Placeholder::default());
    assert!(!slide_note(&pres, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    Arc::make_mut(&mut pres.masters[master_index]).shapes.clear();
    Arc::make_mut(&mut pres.masters[master_index]).layouts[layout_index].shapes.push(marker.clone());
    assert!(slide_note(&pres, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    // The layout flag hides the master, not the layout's own graphics.
    Arc::make_mut(&mut pres.masters[master_index]).layouts[layout_index].show_master_shapes = false;
    assert!(slide_note(&pres, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    Arc::make_mut(&mut pres.slides[0]).show_master_shapes = false;
    assert!(!slide_note(&pres, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    Arc::make_mut(&mut pres.slides[0]).show_master_shapes = true;
    Arc::make_mut(&mut pres.masters[master_index]).layouts[layout_index].shapes.clear();
    let mut hidden = marker.clone(); hidden.hidden = true;
    let mut invalid = marker.clone(); invalid.xfrm.as_mut().unwrap().w = f64::NAN;
    Arc::make_mut(&mut pres.slides[0]).shapes.extend([hidden, invalid]);
    assert!(!slide_note(&pres, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    Arc::make_mut(&mut pres.slides[0]).shapes.push(Shape { xfrm: Some(Xfrm::new(0.0, 0.0, 100.0, 100.0)),
        kind: ShapeKind::Group { children: vec![marker], child: Xfrm::new(0.0, 0.0, 100.0, 100.0) },
        ..Default::default() });
    assert!(slide_note(&pres, 0, false, &mut || Ok(())).unwrap().contains("Incomplete chart"));
    assert_eq!(slide_note(&pres, 0, false, &mut || Err("cancelled".into())).unwrap_err(), "cancelled");
}
