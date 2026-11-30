use super::*;

// These packages keep authored logical text separate from independent physical-order
// oracles. Hebrew exercises layout/Copy; the ink oracle uses covered Latin glyphs.
fn xml_text(text: &str) -> String {
    text.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;")
}

fn word_run(text: &str) -> String {
    format!(r#"<w:r><w:rPr><w:rFonts w:ascii="Source Serif 4" w:hAnsi="Source Serif 4"/><w:color w:val="000000"/><w:sz w:val="36"/></w:rPr><w:t xml:space="preserve">{}</w:t></w:r>"#, xml_text(text))
}

fn slide_run(text: &str) -> String {
    format!(r#"<a:r><a:rPr sz="1800"><a:solidFill><a:srgbClr val="000000"/></a:solidFill><a:latin typeface="Ubuntu"/></a:rPr><a:t xml:space="preserve">{}</a:t></a:r>"#, xml_text(text))
}

fn word_body(body: &str) -> Vec<u8> {
    let base = paragraph_selection_fixture(1, &["REPLACE"]);
    rewrite_parts(&base, |name, data| {
        if name != "word/document.xml" { return data; }
        let mut xml = String::from_utf8(data).unwrap();
        let start = xml.find("<w:body>").unwrap() + "<w:body>".len();
        let end = xml.find("<w:sectPr").unwrap();
        xml.replace_range(start..end, body);
        xml.into_bytes()
    })
}

fn bidi_fixture(kind: u32, source: &str, rtl: bool, table: bool) -> Vec<u8> {
    let direction = if rtl { 1 } else { 0 };
    if kind == 1 {
        let para = format!(r#"<w:p><w:pPr><w:bidi w:val="{direction}"/><w:jc w:val="left"/><w:spacing w:before="0" w:after="0"/></w:pPr>{}</w:p>"#, word_run(source));
        if table {
            // Author the final body paragraph required by the Word model instead of
            // relying on ensure_nonempty() to synthesize it after the table.
            word_body(&format!(r#"<w:tbl><w:tblPr><w:tblW w:w="8640" w:type="dxa"/><w:tblLayout w:type="fixed"/></w:tblPr><w:tblGrid><w:gridCol w:w="8640"/></w:tblGrid><w:tr><w:tc><w:tcPr><w:tcW w:w="8640" w:type="dxa"/></w:tcPr>{para}</w:tc></w:tr></w:tbl><w:p/>"#))
        } else { word_body(&para) }
    } else {
        let para = format!(r#"<a:p><a:pPr rtl="{direction}" algn="l"><a:buNone/></a:pPr>{}<a:endParaRPr sz="1800"/></a:p>"#, slide_run(source));
        let shape = if table {
            format!(r#"<p:graphicFrame><p:nvGraphicFramePr><p:cNvPr id="77" name="Bidi table"/><p:cNvGraphicFramePr/><p:nvPr/></p:nvGraphicFramePr><p:xfrm><a:off x="914400" y="914400"/><a:ext cx="6096000" cy="914400"/></p:xfrm><a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/table"><a:tbl><a:tblPr/><a:tblGrid><a:gridCol w="6096000"/></a:tblGrid><a:tr h="914400"><a:tc><a:txBody><a:bodyPr/><a:lstStyle/>{para}</a:txBody><a:tcPr/></a:tc></a:tr></a:tbl></a:graphicData></a:graphic></p:graphicFrame>"#)
        } else {
            format!(r#"<p:sp><p:nvSpPr><p:cNvPr id="70" name="Bidi paragraph"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="6096000" cy="4572000"/></a:xfrm></p:spPr><p:txBody><a:bodyPr wrap="square"><a:noAutofit/></a:bodyPr><a:lstStyle/>{para}</p:txBody></p:sp>"#)
        };
        rewrite_parts(BASE, |name, data| {
            if name != "ppt/slides/slide1.xml" { return data; }
            let mut xml = String::from_utf8(data).unwrap();
            let start = xml.find("<p:grpSpPr/>").unwrap() + "<p:grpSpPr/>".len();
            let end = xml.find("</p:spTree>").unwrap();
            xml.replace_range(start..end, &shape);
            xml.replace("<p:cSld>", r#"<p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>"#).into_bytes()
        })
    }
}

fn assert_selection_parity(input: &[u8], kind: u32, painted: &selection::PageText) {
    let (text, _) = page_text(input, kind, 0, || false).unwrap();
    assert_eq!(text.text, painted.text);
    assert_eq!(text.complete, painted.complete);
    assert_eq!(text.boxes.iter().map(|b| (b.start, b.end, b.bounds, b.resolved_rtl)).collect::<Vec<_>>(),
        painted.boxes.iter().map(|b| (b.start, b.end, b.bounds, b.resolved_rtl)).collect::<Vec<_>>());
}

#[test]
fn imported_bidi_keeps_logical_utf16_and_places_mixed_words_digits_and_table_cells() {
    let source = "LEFT אבג 123 RIGHT";
    for kind in [1, 2] {
        for rtl in [false, true] {
            for table in [false, true] {
                let input = bidi_fixture(kind, source, rtl, table);
                let page = render(&input, kind, 0, 1400, || false).unwrap();
                let text = page.page_text.as_ref().unwrap();
                assert_eq!(text.text, if kind == 1 && table { format!("{source}\n") } else { source.to_owned() },
                    "Copy order and the authored final empty paragraph must be preserved");
                assert!(text.complete);
                let words = selected_words(text);
                assert_eq!(words, ["LEFT", "אבג", "123", "RIGHT"]);
                let mut physical: Vec<_> = words.iter().zip(&text.boxes).collect();
                physical.sort_by(|a, b| a.1.bounds[0].total_cmp(&b.1.bounds[0]));
                let visual: Vec<_> = physical.iter().map(|(s, _)| s.as_str()).collect();
                assert_eq!(visual, if rtl { vec!["RIGHT", "123", "אבג", "LEFT"] }
                    else { vec!["LEFT", "123", "אבג", "RIGHT"] },
                    "physical word order: kind={kind}, rtl={rtl}, table={table}");
                for pair in physical.windows(2) {
                    assert!(pair[0].1.bounds[2] <= pair[1].1.bounds[0] + 0.00001,
                        "opposite-direction words must not share a false caret-derived enclosure");
                }
                let check_pens = |positions: Vec<f64>| {
                    assert_eq!(positions.len(), source.chars().count());
                    // Alef/Bet/Gimel reverse visually; the decimal run remains 1,2,3.
                    assert!(positions[5] > positions[6] && positions[6] > positions[7]);
                    assert!(positions[9] < positions[10] && positions[10] < positions[11]);
                };
                if kind == 1 {
                    let doc = wordcraft_docx::read(&input).unwrap();
                    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(),
                        &wordcraft_layout::LayoutOptions::default());
                    let mut checked = false;
                    for item in &layout.pages[0].items {
                        let wordcraft_layout::Placed::Lines { story, path, para, l0, l1, .. } = item else { continue };
                        if doc.para(*story, path).unwrap().text != source { continue; }
                        assert_eq!(*l1-*l0, 1);
                        let line = &para.lines[*l0];
                        check_pens(source.char_indices().map(|(byte, _)| {
                            let k = para.clusters.iter().position(|c| c.start == byte).unwrap();
                            f64::from(line.cl_left(k).unwrap())
                        }).collect());
                        checked = true;
                    }
                    assert!(checked);
                } else {
                    let pres = deckcraft_pptx::import(&input).unwrap();
                    let placed = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
                    assert_eq!(placed.texts.len(), 1);
                    assert_eq!(placed.texts[0].layout.lines.len(), 1);
                    check_pens(placed.texts[0].layout.lines[0].glyph_x.clone());
                }
                assert_selection_parity(&input, kind, text);
                assert!(render(&input, kind, 0, 1400, || true).is_err());
            }
        }
    }
    // Ordinary shape flips retain readable text. The declared expected text
    // orientations are unchanged for H and a half-turn for V/both/180 degrees.
    // Separate asymmetric geometry proves the shape really flips. These expectations
    // come from the authored frame and baseline receipt, not text_transform itself.
    let base = bidi_fixture(2, "AB", false, false);
    let base = rewrite_parts(&base, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        let xml = String::from_utf8(data).unwrap();
        let geometry = r#"<a:custGeom><a:avLst/><a:gdLst/><a:ahLst/><a:cxnLst/><a:rect l="0" t="0" r="w" b="h"/><a:pathLst><a:path w="480" h="360" stroke="0"><a:moveTo><a:pt x="24" y="300"/></a:moveTo><a:lnTo><a:pt x="64" y="300"/></a:lnTo><a:lnTo><a:pt x="64" y="320"/></a:lnTo><a:lnTo><a:pt x="24" y="320"/></a:lnTo><a:close/></a:path></a:pathLst></a:custGeom><a:solidFill><a:srgbClr val="00B4FF"/></a:solidFill><a:ln><a:noFill/></a:ln>"#;
        assert_eq!(xml.matches("</p:spPr>").count(), 1);
        xml.replace("</p:spPr>", &format!("{geometry}</p:spPr>")).into_bytes()
    });
    let baseline = render(&base, 2, 0, 1400, || false).unwrap();
    let baseline_pixels = image::load_from_memory(&baseline.data).unwrap().into_rgba8();
    let baseline_text = baseline.page_text.as_ref().unwrap();
    assert_eq!(baseline_text.text, "AB");
    assert!(baseline_text.complete);
    assert_eq!(baseline_text.glyphs.len(), 2);
    let is_marker = |p: &image::Rgba<u8>| p[0] < 8 && (172..=188).contains(&p[1]) && p[2] > 247;
    for (attrs, flip_h, flip_v, rotation, reverse_x, expected_shape, marker) in [
        (r#"flipH="1""#, true, false, 0.0, false, [-1.0,0.0,0.0,1.0,552.0,72.0], [508.0,382.0]),
        (r#"flipV="1""#, false, true, 0.0, true, [1.0,0.0,0.0,-1.0,72.0,432.0], [116.0,122.0]),
        (r#"flipH="1" flipV="1""#, true, true, 0.0, true, [-1.0,0.0,0.0,-1.0,552.0,432.0], [508.0,122.0]),
        (r#"rot="10800000""#, false, false, 180.0, true, [-1.0,0.0,0.0,-1.0,552.0,432.0], [508.0,122.0]),
    ] {
        let input = rewrite_parts(&base, |name, data| {
            if name != "ppt/slides/slide1.xml" { return data; }
            let xml = String::from_utf8(data).unwrap();
            assert_eq!(xml.matches("<a:xfrm>").count(), 1);
            xml.replace("<a:xfrm>", &format!("<a:xfrm {attrs}>")).into_bytes()
        });
        let pres = deckcraft_pptx::import(&input).unwrap();
        assert_eq!(pres.slides[0].shapes.len(), 1);
        let ctx = deckcraft_model::resolve::Ctx::for_slide(&pres, &pres.slides[0]).unwrap();
        let frame = deckcraft_model::resolve::xfrm(&ctx, &pres.slides[0].shapes[0]);
        assert_eq!((frame.x, frame.y, frame.w, frame.h), (72.0, 72.0, 480.0, 360.0));
        assert_eq!((frame.flip_h, frame.flip_v, frame.rot), (flip_h, flip_v, rotation));
        for (actual, expected) in frame.affine().as_coeffs().into_iter().zip(expected_shape) {
            assert!((actual - expected).abs() < 1e-9, "authored shape transform must survive: {attrs}");
        }
        let placed = deckcraft_render::place_slide(&pres, 0).expect("the flipped fixture must place successfully");
        assert_eq!(placed.texts.len(), 1);
        let expected_text = if reverse_x { [-1.0,0.0,0.0,-1.0,552.0,432.0] }
            else { [1.0,0.0,0.0,1.0,72.0,72.0] };
        for (actual, expected) in placed.texts[0].transform.as_coeffs().into_iter().zip(expected_text) {
            assert!((actual - expected).abs() < 1e-9, "readable text uses the declared orientation at the authored position: {attrs}");
        }
        let page = render(&input, 2, 0, 1400, || false).unwrap();
        let text = page.page_text.as_ref().unwrap();
        assert_eq!(text.text, "AB");
        assert!(text.complete);
        assert_eq!(text.glyphs.len(), 2);
        for (original, actual) in baseline_text.glyphs.iter().zip(&text.glyphs) {
            let b = original.bounds;
            let expected = if reverse_x {
                // Half-turn about (72+480/2,72+360/2) = (312,252).
                let cx2 = (624.0 / pres.slide_size.width) as f32;
                let cy2 = (504.0 / pres.slide_size.height) as f32;
                [cx2-b[2], cy2-b[3], cx2-b[0], cy2-b[1]]
            } else { b };
            assert_eq!((actual.start, actual.end), (original.start, original.end));
            assert!(actual.bounds.iter().zip(expected).all(|(a,b)| (*a-b).abs() < 1e-6),
                "selection must follow the independent baseline-coordinate map: {attrs}");
        }
        assert_eq!(text.glyphs[0].bounds[0] > text.glyphs[1].bounds[0], reverse_x);
        assert!(text.glyphs.iter().all(|g| g.resolved_rtl == Some(reverse_x)),
            "Physical caret direction follows the readable text orientation, preserving original Copy order");
        let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
        if !reverse_x {
            assert_eq!(pixels.dimensions(), baseline_pixels.dimensions());
            let text_bottom = (baseline_text.glyphs.iter().map(|g| g.bounds[3])
                .fold(0.0f32, f32::max) * baseline.height as f32).ceil() as u32 + 4;
            let marker_top = (372.0 / pres.slide_size.height * f64::from(page.height)).floor() as u32;
            assert!(text_bottom < marker_top && text_bottom <= page.height,
                "the exact text-raster witness must exclude the separately flipped marker");
            let stride = page.width as usize * 4;
            for row in 0..text_bottom as usize {
                let bytes = row * stride..(row + 1) * stride;
                assert_exact_pixels(&pixels.as_raw()[bytes.clone()], &baseline_pixels.as_raw()[bytes],
                    format_args!("ordinary flipH must keep actual glyph ink readable at its original position, row {row}"));
            }
        }
        let marker_x = (marker[0] / pres.slide_size.width * f64::from(page.width)).floor() as u32;
        let marker_y = (marker[1] / pres.slide_size.height * f64::from(page.height)).floor() as u32;
        assert!(is_marker(pixels.get_pixel(marker_x, marker_y)),
            "asymmetric cyan shape marker must move to its independently transformed position: {attrs}");
        let old_x = (116.0 / pres.slide_size.width * f64::from(page.width)).floor() as u32;
        let old_y = (382.0 / pres.slide_size.height * f64::from(page.height)).floor() as u32;
        assert!(!is_marker(pixels.get_pixel(old_x, old_y)), "the shape marker must not remain unflipped: {attrs}");
        for glyph in &text.glyphs {
            let [l, t, r, b] = glyph.bounds;
            let x0 = (l * page.width as f32).floor().max(0.0) as u32;
            let y0 = (t * page.height as f32).floor().max(0.0) as u32;
            let x1 = (r * page.width as f32).ceil().min(page.width as f32) as u32;
            let y1 = (b * page.height as f32).ceil().min(page.height as f32) as u32;
            assert!((y0..y1).any(|y| (x0..x1).any(|x| {
                let p = pixels.get_pixel(x, y); p[0] < 96 && p[1] < 96 && p[2] < 96
            })), "Each transformed measured interval must contain actual rendered ink");
        }
        let first = &text.glyphs[0];
        let last = &text.glyphs[1];
        let start = first.bounds[if first.resolved_rtl.unwrap() { 2 } else { 0 }];
        let end = last.bounds[if last.resolved_rtl.unwrap() { 0 } else { 2 }];
        assert_eq!(start > end, reverse_x);
        assert!((start - end).abs() > (first.bounds[2] - first.bounds[0]),
            "Whole-word handles must sit at the outer edges, not the shared interior edge");
        let points = [[f64::from(start), f64::from(first.bounds[1] + first.bounds[3]) / 2.0],
            [f64::from(end), f64::from(last.bounds[1] + last.bounds[3]) / 2.0]];
        let (context, _) = page_selection(&input, 2, 0, points, || false).unwrap();
        assert_eq!(context.page.text, "AB");
        assert!(context.page.complete);
        assert_eq!(context.page.glyphs.iter().map(|g| (g.start, g.end, g.bounds, g.resolved_rtl)).collect::<Vec<_>>(),
            text.glyphs.iter().map(|g| (g.start, g.end, g.bounds, g.resolved_rtl)).collect::<Vec<_>>());
        assert_selection_parity(&input, 2, text);
    }
}

#[test]
fn imported_bidi_supported_latin_override_matches_independent_visual_raster() {
    let source = "A \u{202e}D E F\u{202c} Z";
    let reference = "A F E D Z";
    for kind in [1, 2] {
        for table in [false, true] {
            let input = bidi_fixture(kind, source, false, table);
            let control = bidi_fixture(kind, reference, false, table);
            if kind == 1 {
                let doc = wordcraft_docx::read(&input).unwrap();
                let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(),
                    &wordcraft_layout::LayoutOptions::default());
                let mut supported = 0;
                for item in &layout.pages[0].items {
                    let wordcraft_layout::Placed::Lines { story, path, para, .. } = item else { continue };
                    let p = doc.para(*story, path).unwrap();
                    if p.text != source { continue; }
                    for c in &para.clusters {
                        if p.text[c.start..c.end].chars().any(|ch| ch.is_ascii_alphabetic()) {
                            let glyphs = &para.glyphs[c.g0 as usize..c.g1 as usize];
                            assert!(!glyphs.is_empty() && glyphs.iter().all(|g| g.gid != 0));
                            supported += 1;
                        }
                    }
                }
                assert_eq!(supported, 5, "paint witness must use covered Latin glyphs");
            } else {
                let pres = deckcraft_pptx::import(&input).unwrap();
                let full = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
                let only = deckcraft_render::place_slide_text(&pres, 0, &mut || Ok::<(), String>(())).unwrap();
                assert_eq!(full.texts.len(), only.texts.len());
                let mut supported = 0;
                for (a, b) in full.texts.iter().zip(&only.texts) {
                    for run in &a.layout.runs {
                        for ch in ['A', 'D', 'E', 'F', 'Z'] {
                            assert_ne!(deckcraft_fonts::first_glyph(&run.face, &[ch]), 0);
                        }
                        supported += run.glyphs.iter().filter(|g| g.0 != 0).count();
                    }
                    assert_eq!(a.layout.lines.len(), b.layout.lines.len());
                    for (x, y) in a.layout.lines.iter().zip(&b.layout.lines) {
                        assert_eq!(x.bounds, y.bounds);
                        assert_eq!(x.glyph_x, y.glyph_x);
                    }
                }
                assert!(supported >= 5);
            }
            let actual = render(&input, kind, 0, 1400, || false).unwrap();
            let expected = render(&control, kind, 0, 1400, || false).unwrap();
            let a = image::load_from_memory(&actual.data).unwrap().into_rgba8();
            let b = image::load_from_memory(&expected.data).unwrap().into_rgba8();
            assert_eq!(a.dimensions(), b.dimensions());
            assert!(a.pixels().filter(|p| p[0] < 40 && p[1] < 40 && p[2] < 40).count() > 100);
            // The same covered glyphs at the independently authored visual positions.
            assert!(a.as_raw().iter().zip(b.as_raw()).all(|(x, y)| x.abs_diff(*y) <= 2));
            let text = actual.page_text.as_ref().unwrap();
            assert_eq!(text.text, if kind == 1 && table { format!("{source}\n") } else { source.to_owned() },
                "authored RLO/PDF and the final empty paragraph remain in logical Copy");
            assert_eq!(selected_words(text), ["A", "D", "E", "F", "Z"]);
            assert_selection_parity(&input, kind, text);
        }
    }
}

#[test]
fn docx_right_aligned_rtl_trailing_space_keeps_visible_content_at_the_same_edge() {
    let geometry = |source: &str| {
        let input = word_body(&format!(r#"<w:p><w:pPr><w:bidi/><w:jc w:val="right"/></w:pPr>{}</w:p>"#, word_run(source)));
        let doc = wordcraft_docx::read(&input).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(),
            &wordcraft_layout::LayoutOptions::default());
        let mut points = Vec::new();
        for item in &layout.pages[0].items {
            let wordcraft_layout::Placed::Lines { story, path, para, l0, l1, .. } = item else { continue };
            if doc.para(*story, path).unwrap().text != source { continue; }
            assert_eq!(*l1 - *l0, 1);
            let line = &para.lines[*l0];
            for (k, c) in para.clusters.iter().enumerate().take(line.c1).skip(line.c0) {
                if source[c.start..c.end].chars().any(|ch| !ch.is_whitespace()) {
                    points.push((c.start, line.cl_left(k).unwrap(), (line.cl_left(k).unwrap(), line.cl_right(k).unwrap())));
                    assert!(line.cl_right(k).unwrap() <= line.right + 0.001);
                }
            }
        }
        assert_eq!(points.len(), 3);
        points
    };
    let ordinary = geometry("אבג");
    let hanging = geometry("אבג ");
    for (a, b) in ordinary.iter().zip(&hanging) {
        assert_eq!(a.0, b.0);
        assert!((a.1-b.1).abs() < 0.001);
        assert!((a.2.0-b.2.0).abs() < 0.001 && (a.2.1-b.2.1).abs() < 0.001);
    }
    assert!(ordinary[0].1 > ordinary[1].1 && ordinary[1].1 > ordinary[2].1);
}

#[test]
fn docx_inline_textbox_story_tracks_its_reordered_container_and_real_ink() {
    let object = r##"<w:r><w:pict><v:shape xmlns:v="urn:schemas-microsoft-com:vml" style="width:100pt;height:40pt" fillcolor="#FFFF00"><v:textbox><w:txbxContent><w:p><w:r><w:rPr><w:rFonts w:ascii="Source Serif 4" w:hAnsi="Source Serif 4"/><w:sz w:val="24"/></w:rPr><w:t>INNER</w:t></w:r></w:p></w:txbxContent></v:textbox></v:shape></w:pict></w:r>"##;
    let input = word_body(&format!(r#"<w:p><w:pPr><w:jc w:val="left"/></w:pPr>{}{object}{}</w:p>"#,
        word_run("AA \u{202e}BBBB"), word_run("C\u{202c} ZZ")));
    let doc = wordcraft_docx::read(&input).unwrap();
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(),
        &wordcraft_layout::LayoutOptions::default());
    let page = &layout.pages[0];
    let display = wordcraft_layout::display::page_display(&doc, page, &word_reader_display());
    let shape = display.iter().find_map(|draw| match draw {
        wordcraft_layout::display::Draw::Shape { rect, .. } => Some(*rect), _ => None,
    }).expect("imported inline shape must paint");
    let mut moved = false;
    let mut inner = None;
    for item in &page.items {
        let wordcraft_layout::Placed::Lines { story, path, para, l0, l1, x, .. } = item else { continue };
        let p = doc.para(*story, path).unwrap();
        if p.text == "INNER" { inner = Some(*x); }
        for line in &para.lines[*l0..*l1] {
            for k in line.c0..line.c1 {
                if matches!(para.clusters[k].kind, wordcraft_layout::para::ClKind::Object(_)) {
                    let physical = line.cl_left(k).unwrap();
                    assert!((shape.x-(*x+physical)).abs() < 0.001);
                    // Latest Word replaces xs with visual positions after UAX #9.
                    // Reconstruct the independent pre-reorder pen from source-order
                    // advances; the fixed AA prefix anchors this unpositioned fixture.
                    assert!(p.text.starts_with("AA "));
                    assert_eq!(line.c0, 0);
                    assert_eq!(para.clusters[line.c0].start, 0);
                    assert!(!line.cl_rtl(line.c0));
                    assert_eq!(para.rp.align, wordcraft_doc::props::Align::Left);
                    assert_eq!(para.rp.indent_first, 0.0);
                    assert!(line.hyphen.is_none());
                    assert!(para.clusters[line.c0..line.c1].iter()
                        .all(|c| c.kind != wordcraft_layout::para::ClKind::Tab));
                    assert!(para.styles.iter().all(|style| style.rc.spacing == 0.0));
                    let origin = line.cl_left(line.c0).unwrap();
                    assert!((origin - line.left).abs() < 0.001);
                    let logical = origin + para.clusters[line.c0..k].iter().map(|c| c.adv).sum::<f32>();
                    moved |= (physical-logical).abs() > 1.0;
                }
            }
        }
    }
    assert!(moved, "fixture must move the inline object away from its old logical pen");
    assert!((inner.expect("owned textbox story must be laid out")-(shape.x+7.2)).abs() < 0.001);
    let painted = render(&input, 1, 0, 1400, || false).unwrap();
    let pixels = image::load_from_memory(&painted.data).unwrap().into_rgba8();
    let mut yellow = 0;
    let mut black = 0;
    for (x, y, p) in pixels.enumerate_pixels() {
        let px = (x as f32+0.5)*page.w/painted.width as f32;
        let py = (y as f32+0.5)*page.h/painted.height as f32;
        if px > shape.x+2.0 && px < shape.x+shape.w-2.0 &&
            py > shape.y+2.0 && py < shape.y+shape.h-2.0 {
            if p[0] > 240 && p[1] > 240 && p[2] < 20 { yellow += 1; }
            if p[0] < 40 && p[1] < 40 && p[2] < 40 { black += 1; }
        }
    }
    assert!(yellow > 500 && black > 30, "real owned-story ink must lie inside the moved yellow container");
    let text = painted.page_text.as_ref().unwrap();
    assert!(text.text.contains("INNER"));
    assert_selection_parity(&input, 1, text);
}

#[test]
fn pptx_wrapping_moves_a_multi_advance_grapheme_as_one_group() {
    let source = "XXXX👩\u{200d}👩Z";
    let base = bidi_fixture(2, source, false, false);
    // The style boundary forces two independently shaped advancing members within
    // one authored ZWJ grapheme; no emoji-font coverage claim is needed for this
    // native ownership/wrapping witness.
    let input = rewrite_parts(&base, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        let original = slide_run(source);
        let parts = format!("{}{}{}", slide_run("XXXX👩"),
            slide_run("\u{200d}👩").replace(r#"sz="1800""#, r#"sz="2200""#), slide_run("Z"));
        let xml = String::from_utf8(data).unwrap();
        assert_eq!(xml.matches(&original).count(), 1);
        xml.replace(&original, &parts).into_bytes()
    });
    let pres = deckcraft_pptx::import(&input).unwrap();
    let wide = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
    let layout = &wide.texts[0].layout;
    assert_eq!(layout.lines.len(), 1);
    let line = &layout.lines[0];
    assert_eq!((line.start, line.end), (0, source.chars().count()));
    assert_eq!(line.bounds[4], line.bounds[5]);
    assert_eq!(line.bounds[4], line.bounds[6]);
    let prefix = line.caret_x[4]-line.caret_x[0];
    let first = line.caret_x[5]-line.caret_x[4];
    let group = line.caret_x[7]-line.caret_x[4];
    assert!(first > 0.0 && group > first+1.0 && line.glyph_x[6] > line.glyph_x[4]+1.0,
        "must actually shape a multi-advance grapheme");
    let remaining = (first+group)/2.0;
    let content_width = prefix+remaining;
    assert!(content_width > group+1.0, "whole grapheme fits on an empty next line");
    let insets = 480.0-layout.inner.width();
    let outer_emu = ((content_width+insets)*12700.0).round() as i64;
    let narrow = rewrite_parts(&input, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        let xml = String::from_utf8(data).unwrap();
        let original = r#"<a:ext cx="6096000" cy="4572000"/>"#;
        assert_eq!(xml.matches(original).count(), 1);
        xml.replace(original, &format!(r#"<a:ext cx="{outer_emu}" cy="4572000"/>"#)).into_bytes()
    });
    let pres = deckcraft_pptx::import(&narrow).unwrap();
    let placed = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
    let lines = &placed.texts[0].layout.lines;
    assert!(lines.len() >= 2);
    let owner = lines.iter().position(|l| l.start <= 4 && l.end > 4).unwrap();
    assert!(owner > 0, "first glyph fitting the remainder must not strand the rest on that line");
    assert!(lines[owner].start <= 4 && lines[owner].end >= 7);
    assert!(lines.iter().all(|l| !matches!(l.start, 5|6) && !matches!(l.end, 5|6)));
    let local = 4-lines[owner].start;
    assert_eq!(lines[owner].bounds[local], lines[owner].bounds[local+1]);
    assert_eq!(lines[owner].bounds[local], lines[owner].bounds[local+2]);
    let painted = render(&narrow, 2, 0, 1400, || false).unwrap();
    let text = painted.page_text.as_ref().unwrap();
    assert_eq!(text.text, source);
    let units: Vec<_> = source.encode_utf16().collect();
    for b in &text.boxes {
        assert!(b.start < b.end && b.end as usize <= units.len());
        assert!(String::from_utf16(&units[b.start as usize..b.end as usize]).is_ok());
    }
    assert_selection_parity(&narrow, 2, text);
}

#[test]
fn imported_bidi_decorations_split_at_the_plain_number_run_without_duplicate_ligature_alpha() {
    let source = "LEFT אבג 123 RIGHT";
    for kind in [1, 2] {
        let base = bidi_fixture(kind, source, false, false);
        let input = rewrite_parts(&base, |name, data| {
            if (kind == 1 && name != "word/document.xml") ||
                (kind == 2 && name != "ppt/slides/slide1.xml") { return data; }
            let (original, marked, plain) = if kind == 1 {
                (word_run(source), word_run("LEFT אבג").replace("</w:rPr>",
                    r#"<w:highlight w:val="yellow"/><w:u w:val="single"/></w:rPr>"#), word_run(" 123 RIGHT"))
            } else {
                (slide_run(source), slide_run("LEFT אבג").replace(r#"sz="1800""#, r#"sz="1800" u="sng""#)
                    .replace("</a:rPr>", r#"<a:highlight><a:srgbClr val="FFFF00"><a:alpha val="50000"/></a:srgbClr></a:highlight></a:rPr>"#),
                    slide_run(" 123 RIGHT"))
            };
            let xml = String::from_utf8(data).unwrap();
            assert_eq!(xml.matches(&original).count(), 1);
            xml.replace(&original, &(marked+&plain)).into_bytes()
        });
        if kind == 1 {
            let doc = wordcraft_docx::read(&input).unwrap();
            let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(),
                &wordcraft_layout::LayoutOptions::default());
            let page = &layout.pages[0];
            let mut number = None;
            for item in &page.items {
                let wordcraft_layout::Placed::Lines { story, path, para, l0, x, .. } = item else { continue };
                if doc.para(*story, path).unwrap().text != source { continue; }
                let line = &para.lines[*l0];
                let byte = source.find("123").unwrap();
                let k = para.clusters.iter().position(|c| c.start == byte).unwrap();
                number = Some(*x+(line.cl_left(k).unwrap()+line.cl_right(k).unwrap())/2.0);
            }
            let number = number.unwrap();
            let display = wordcraft_layout::display::page_display(&doc, page, &word_reader_display());
            let backgrounds: Vec<_> = display.iter().filter_map(|d| match d {
                wordcraft_layout::display::Draw::Fill { rect, color, .. }
                    if color.0 == 255 && color.1 == 255 && color.2 == 0 => Some(*rect),
                _ => None,
            }).collect();
            assert_eq!(backgrounds.len(), 2, "one logical highlight has two separated physical spans");
            assert!(backgrounds.iter().all(|r| number < r.x || number > r.x+r.w));
            let underlines: Vec<_> = display.iter().filter_map(|d| match d {
                wordcraft_layout::display::Draw::Line { x0, x1, .. } => Some((*x0, *x1)),
                _ => None,
            }).collect();
            assert_eq!(underlines.len(), 2);
            assert!(underlines.iter().all(|(a,b)| number < *a || number > *b));
        } else {
            let pres = deckcraft_pptx::import(&input).unwrap();
            let placed = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
            let layout = &placed.texts[0].layout;
            let line = &layout.lines[0];
            let at = source[..source.find("123").unwrap()].chars().count();
            let number = (line.bounds[at].0+line.bounds[at].1)/2.0;
            assert_eq!(layout.decos.iter().filter(|d| d.behind).count(), 2);
            assert_eq!(layout.decos.iter().filter(|d| !d.behind).count(), 2);
            assert!(layout.decos.iter().all(|d| number < d.rect.x0 || number > d.rect.x1));
        }
        let painted = render(&input, kind, 0, 1400, || false).unwrap();
        assert_eq!(painted.page_text.as_ref().unwrap().text, source);
        assert_selection_parity(&input, kind, painted.page_text.as_ref().unwrap());
        let first = &painted.page_text.as_ref().unwrap().glyphs[0];
        let point = [f64::from(first.bounds[0] + first.bounds[2]) / 2.0,
            f64::from(first.bounds[1] + first.bounds[3]) / 2.0];
        let (context, _) = page_selection(&input, kind, 0, [point; 2], || false).unwrap();
        assert_eq!(context.page.text, source);
        assert!(context.page.complete);
        assert_eq!(context.origin, 0);
        let hebrew: Vec<_> = context.page.glyphs.iter().filter(|g| g.start >= 5 && g.end <= 8).collect();
        assert_eq!(hebrew.len(), 3);
        assert!(hebrew.iter().all(|g| g.resolved_rtl == Some(true)),
            "local windows retain native full-paragraph direction");
        assert!(page_selection(&input, kind, 0, [point; 2], || true).is_err());
    }
    // PowerPoint disables optional Latin ligatures. Keep that real production
    // control, then cover indivisible native sharing with a supported decomposed
    // grapheme. Ubuntu's shipped cmap contains a, U+0311, U+0203 and b; no system
    // fallback or global font registration supplies this witness. This grapheme
    // does not claim the old office fixture's cross-grapheme ffi coverage.
    for (source, shared) in [("office", false), ("a\u{0311}b", true)] {
        let base = bidi_fixture(2, source, false, false);
        let input = rewrite_parts(&base, |name, data| {
            if name != "ppt/slides/slide1.xml" { return data; }
            String::from_utf8(data).unwrap().replace("</a:rPr>",
                r#"<a:highlight><a:srgbClr val="FFFF00"><a:alpha val="50000"/></a:srgbClr></a:highlight></a:rPr>"#).into_bytes()
        });
        let pres = deckcraft_pptx::import(&input).unwrap();
        let placed = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
        assert_eq!(placed.texts.len(), 1);
        let layout = &placed.texts[0].layout;
        assert_eq!(layout.lines.len(), 1);
        let bounds = &layout.lines[0].bounds;
        let face = &layout.runs[0].face;
        assert_eq!(face.family, "Ubuntu");
        assert!(deckcraft_fonts::bundled().iter().any(|bytes| *bytes == face.data()),
            "the fixture must use compiled-in bytes, never a platform fallback");
        assert!(source.chars().all(|ch| face.glyph_for(ch) != 0), "every source scalar must be covered");
        // Match shape_cells/shaping_features: Latn, LTR, no authored language,
        // no kerning threshold, no emoji. Optional ligatures are disabled.
        let features = ["-kern", "-liga", "-clig"].map(|f| deckcraft_fonts::feature(f).unwrap());
        let native = deckcraft_fonts::shape_range(face, source, 0..source.len(),
            &deckcraft_fonts::ShapeParams { features: &features, rtl: false, script: Some(*b"Latn"), language: None }, |ch| ch)
            .expect("the compiled-in fixture must shape successfully");
        assert!(!native.is_empty() && native.iter().all(|g| g.gid != 0));
        assert_eq!(layout.runs.iter().flat_map(|run| run.glyphs.iter().map(|g| g.0)).collect::<Vec<_>>(),
            native.iter().map(|g| g.gid).collect::<Vec<_>>(),
            "independent matched-feature shaping must be the glyph sequence production actually paints");
        let mut starts: Vec<_> = native.iter().map(|g| g.cluster).collect();
        starts.sort_unstable(); starts.dedup(); starts.push(source.len());
        assert!(starts.iter().all(|&b| source.is_char_boundary(b)));
        let groups: Vec<_> = starts.windows(2).filter_map(|b| {
            let text = &source[b[0]..b[1]];
            (text.chars().count() > 1).then(|| {
                let from = source[..b[0]].chars().count();
                (from, from + text.chars().count())
            })
        }).collect();
        if shared {
            assert_eq!(groups, [(0, 2)], "the actual native cluster must own both decomposed scalars");
        } else {
            assert!(groups.is_empty(), "the production office control must remain unligated");
            assert_eq!(native.len(), source.chars().count());
        }
        for &(from, until) in &groups {
            assert!(until > from + 1);
            for at in from..until {
                assert_eq!(bounds[at], bounds[from], "actual shared-cluster scalars retain the owner's complete physical interval");
            }
        }
        if !shared {
            assert!(bounds.windows(2).all(|b| b[0].1 <= b[1].0 && b[0] != b[1]),
                "optional Latin ligatures must not invent shared ownership");
        }
        let backgrounds: Vec<_> = layout.decos.iter().filter(|d| d.behind).collect();
        assert_eq!(backgrounds.len(), 1, "one merged background covers the native intervals once");
        assert_eq!(backgrounds[0].color.a, 128);
        let painted = render(&input, 2, 0, 1400, || false).unwrap();
        let pixels = image::load_from_memory(&painted.data).unwrap().into_rgba8();
        assert!(pixels.pixels().filter(|p| p[0] > 250 && p[1] > 250 && (125..=129).contains(&p[2])).count() > 100,
            "real half-alpha yellow background must remain half-alpha over white");
        let selected = painted.page_text.as_ref().unwrap();
        assert_eq!(selected.text, source);
        assert!(selected.complete);
        assert_eq!(selected_words(selected), [source]);
        let utf16: Vec<_> = source.char_indices().map(|(byte, ch)| {
            let from = source[..byte].encode_utf16().count() as u32;
            (from, from + ch.len_utf16() as u32)
        }).collect();
        assert_eq!(selected.glyphs.iter().map(|g| (g.start, g.end)).collect::<Vec<_>>(), utf16,
            "every source scalar keeps its exact UTF-16 offsets, including native aliases");
        for (at, glyph) in selected.glyphs.iter().enumerate() {
            let (left, right) = bounds[at];
            let line = &layout.lines[0];
            let rect = placed.texts[0].transform.transform_rect_bbox(deckcraft_geom::Rect::new(left, line.top, right, line.bottom));
            let expected = [(rect.x0 / pres.slide_size.width) as f32, (rect.y0 / pres.slide_size.height) as f32,
                (rect.x1 / pres.slide_size.width) as f32, (rect.y1 / pres.slide_size.height) as f32];
            assert!(glyph.bounds.iter().zip(expected).all(|(actual, expected)| (*actual - expected).abs() < 0.000001),
                "fine selection must retain the measured native interval");
        }
        for &(from, until) in &groups {
            for at in from..until {
                assert_eq!(selected.glyphs[at].bounds, selected.glyphs[from].bounds,
                    "native aliases share measured bounds while retaining separate source offsets");
            }
        }
        let (queried, pages) = page_text(&input, 2, 0, || false).unwrap();
        let values = |text: &selection::PageText| text.glyphs.iter()
            .map(|g| (g.start, g.end, g.bounds, g.resolved_rtl)).collect::<Vec<_>>();
        assert_eq!(queried.text, source);
        assert_eq!(queried.complete, selected.complete);
        assert_eq!(values(&queried), values(selected), "render and text-only routes retain the same measured source scalars");
        let point = [f64::from(selected.glyphs[0].bounds[0] + selected.glyphs[0].bounds[2]) / 2.0,
            f64::from(selected.glyphs[0].bounds[1] + selected.glyphs[0].bounds[3]) / 2.0];
        let (context, _) = page_selection(&input, 2, 0, [point; 2], || false).unwrap();
        assert_eq!(context.page.text, source);
        assert!(context.page.complete);
        if shared {
            // Context windows intentionally group authored graphemes; the full
            // page receipt above keeps individual scalar offsets. Both must keep
            // exactly the same measured shared bounds, not estimated subdivisions.
            assert_eq!(context.page.glyphs.iter().map(|g| (g.start, g.end)).collect::<Vec<_>>(), [(0, 2), (2, 3)]);
            assert_eq!(context.page.glyphs[0].bounds, selected.glyphs[0].bounds);
            assert_eq!(context.page.glyphs[1].bounds, selected.glyphs[2].bounds);
            assert!(context.page.glyphs.iter().all(|g| g.resolved_rtl == Some(false)));
        } else {
            assert_eq!(values(&context.page), values(selected));
        }
        assert!(selection::context_wire(Ok(context), 0, 1).len() <= selection::WIRE_LIMIT);
        let wire = selection::wire(Ok(queried), 0, pages);
        assert_eq!(&wire[..4], b"ZFT3");
        assert!(wire.len() <= selection::WIRE_LIMIT);
    }

}

// Test-only fragment for native/render/core/src/tests/bidi.rs, after its `use super::*;`.
// Imports an ordinary DOCX; no fabricated Cluster/Line values or new font assets.
fn word_tracking_fixture(runs: &[(&str, i32)]) -> wordcraft_doc::Document {
    let base = paragraph_selection_fixture(1, &["TRACKING_FIXTURE"]);
    let run_xml: String = runs.iter().map(|(text, spacing)| format!(
        r#"<w:r><w:rPr><w:rFonts w:ascii="Source Serif 4" w:hAnsi="Source Serif 4"/><w:sz w:val="32"/><w:spacing w:val="{spacing}"/></w:rPr><w:t xml:space="preserve">{text}</w:t></w:r>"#
    )).collect();
    let paragraph = format!(
        r#"<w:p><w:pPr><w:jc w:val="left"/><w:bidi w:val="0"/><w:ind w:left="0" w:right="0" w:firstLine="0"/><w:suppressAutoHyphens/></w:pPr>{run_xml}</w:p>"#
    );
    let input = rewrite_parts(&base, |name, data| {
        if name != "word/document.xml" { return data; }
        let mut xml = String::from_utf8(data).unwrap();
        let start = xml.find("<w:body>").unwrap() + "<w:body>".len();
        let end = xml.find("<w:sectPr").unwrap();
        xml.replace_range(start..end, &paragraph);
        xml.into_bytes()
    });
    let doc = wordcraft_docx::read(&input).unwrap();
    let expected: String = runs.iter().map(|(text, _)| *text).collect();
    assert_eq!(doc.body.len(), 1);
    assert_eq!(doc.body[0].as_para().unwrap().text, expected);
    doc
}

fn word_tracking_layout(doc: &wordcraft_doc::Document, width: f32) -> wordcraft_layout::para::ParaLayout {
    let paragraph = doc.body[0].as_para().unwrap();
    wordcraft_layout::para::layout_para(paragraph, &wordcraft_layout::para::ParaEnv {
        doc,
        width,
        label: None,
        fields: &wordcraft_layout::fields::FieldCtx::default(),
        show_hidden: false,
        field_codes: false,
        hide_deleted: Default::default(),
        table: None,
        proofing: None,
        typing_word: None,
        numeral: Default::default(),
        exclusions: &[],
        eq_number: 0,
        read_line_spacing: None,
        grid: Default::default(),
        fit_objects: false,
        fitted: &[],
    })
}

fn word_tracking_bundled_face(layout: &wordcraft_layout::para::ParaLayout) -> wordcraft_fonts::FaceRef {
    let face = layout.styles[layout.clusters[0].style as usize].face;
    assert_eq!(face.family, "Source Serif 4");
    assert_eq!(face.style, "Regular");
    assert!(wordcraft_fonts::bundled().iter().any(|bytes| *bytes == face.data()),
        "The regression must use the bundled face bytes, not an installed substitute");
    assert_eq!(layout.styles[layout.clusters[0].style as usize].size, 16.0);
    assert!(layout.glyphs.iter().all(|glyph| glyph.gid != 0),
        "Missing-glyph boxes are not a shaping witness");
    face
}

fn word_tracking_close(actual: f32, expected: f32, what: &str) {
    assert!(actual.is_finite() && expected.is_finite() && (actual - expected).abs() < 0.002,
        "{what}: actual={actual} expected={expected}");
}

#[test]
fn docx_ligature_owners_survive_positive_tracking_and_narrow_wrap() {
    let source = "officeoffice";
    // OOXML spacing is in twentieths of a point: every grapheme receives +2pt,
    // including the f/i caret shares of each ffi glyph. Latest Word keeps glyph
    // ownership separate from the per-letter advances introduced upstream (#1974).
    let doc = word_tracking_fixture(&[(source, 40)]);
    let paragraph = doc.body[0].as_para().unwrap();
    assert_eq!(paragraph.runs.len(), 1);
    assert_eq!(paragraph.runs[0].props.spacing, Some(2.0));
    let wide = word_tracking_layout(&doc, 500.0);
    assert_eq!(wide.lines.len(), 1);
    let face = word_tracking_bundled_face(&wide);
    // The fixture omits w:kern; match Word's resolved kern=0 shaping policy.
    let native = wordcraft_fonts::shape_with_direction(&face, source, &[wordcraft_fonts::feature_value(b"kern", 0)], |c| c, false).expect("the bundled Word fixture must shape successfully");
    assert!(!native.is_empty() && native.iter().all(|glyph| glyph.gid != 0));
    assert!(native.iter().any(|glyph| glyph.cluster == 1)
        && native.iter().all(|glyph| glyph.cluster != 2 && glyph.cluster != 3),
        "Actual bundled-font shaping must have one owner for the first ffi");

    // Check ownership against the native shaper, not against the new owners array itself.
    for (index, cluster) in wide.clusters.iter().enumerate() {
        let owner_byte = native.iter().rev().find(|glyph| glyph.cluster <= cluster.start).unwrap().cluster;
        let owner = wide.clusters.iter().position(|candidate| candidate.start == owner_byte).unwrap();
        assert_eq!(cluster.shaper_start, owner_byte);
        assert_eq!(wide.owners[index], owner);
        if owner != index {
            assert_eq!(cluster.g0, cluster.g1);
            assert!(cluster.adv > 0.0, "Tracking must make the native continuation nonzero");
            let members = wide.clusters.iter().filter(|c| c.shaper_start == owner_byte).count();
            let native_advance: f32 = native.iter().filter(|g| g.cluster == owner_byte)
                .map(|g| g.x_advance as f32 * 16.0 / face.upem as f32).sum();
            word_tracking_close(cluster.adv, native_advance / members as f32 + 2.0,
                "Continuation receives its native caret share plus imported tracking");
        } else {
            let actual: Vec<_> = wide.glyphs[cluster.g0 as usize..cluster.g1 as usize]
                .iter().map(|glyph| glyph.gid).collect();
            let expected: Vec<_> = native.iter().filter(|glyph| glyph.cluster == owner_byte)
                .map(|glyph| glyph.gid).collect();
            assert_eq!(actual, expected);
        }
    }

    let owner = wide.clusters.iter().position(|cluster| cluster.start == 1).unwrap();
    let group_end = wide.clusters.iter().position(|cluster| cluster.start == 4).unwrap();
    assert_eq!(group_end - owner, 3);
    let prefix: f32 = wide.clusters[..owner].iter().map(|cluster| cluster.adv).sum();
    let continuation: f32 = wide.clusters[owner + 1..group_end].iter().map(|cluster| cluster.adv).sum();
    assert!(prefix > 0.0 && continuation > 0.0);
    // The old per-cluster fit decision admits the ffi owner then breaks inside it.
    let width = prefix + wide.clusters[owner].adv + continuation * 0.5;
    let group_width: f32 = wide.clusters[owner..group_end].iter().map(|cluster| cluster.adv).sum();
    assert!(group_width < width && prefix + group_width > width);
    let narrow = word_tracking_layout(&doc, width);
    assert_eq!(narrow.owners, wide.owners);
    assert!(narrow.lines.len() >= 2);
    assert_eq!(narrow.lines[0].c1, owner,
        "The entire native ffi owner must move to the next line before its first glyph is placed");
    assert!(narrow.lines.iter().any(|line| line.c0 == owner && line.c1 >= group_end));
    let reconstructed: String = narrow.lines.iter().map(|line| &source[line.start..line.stop]).collect();
    assert_eq!(reconstructed, source);
    for line in &narrow.lines {
        assert_eq!(line.xs.len(), line.c1 - line.c0 + 1);
        assert!(line.vis.is_empty(), "The tracking fixture has plain LTR physical pens");
        for boundary in [line.c0, line.c1] {
            if boundary > 0 && boundary < narrow.clusters.len() {
                assert_ne!(narrow.clusters[boundary - 1].shaper_start,
                    narrow.clusters[boundary].shaper_start,
                    "A real wrapped line boundary must not split a native owner");
            }
        }
        for index in line.c0..line.c1 {
            let first = narrow.owners[index];
            if first != index {
                assert!(first >= line.c0);
                let preceding: f32 = narrow.clusters[line.c0..index].iter().map(|c| c.adv).sum();
                let left = line.cl_left(index).unwrap();
                let right = line.cl_right(index).unwrap();
                word_tracking_close(left, line.cl_left(line.c0).unwrap() + preceding,
                    "Caret share starts at the accumulated native advances");
                word_tracking_close(right - left, narrow.clusters[index].adv,
                    "Each ligature continuation keeps its own measured caret share");
                assert!(right > left);
            }
        }
    }

    for base_text in ["a", " "] {
        // One authored grapheme crosses imported style segments exactly at each
        // point-context window edge. Shaping clusters alone are not Unicode boundaries.
        let prefix = "x ".repeat(100);
        let leading = format!("{prefix}{base_text}");
        let suffix = "z".repeat(128);
        let split = word_tracking_fixture(&[(&leading, 0), ("\u{301}", 20), (&suffix, 0)]);
        let source = split.body[0].as_para().unwrap().text.as_str();
        assert_eq!(source.encode_utf16().count(), 330);
        let shaped = word_tracking_layout(&split, 500.0);
        let base = shaped.clusters.iter().position(|c| c.start == 200).unwrap();
        let mark = shaped.clusters.iter().position(|c| c.start == 201).unwrap();
        assert_eq!(mark, base + 1);
        assert_ne!(shaped.clusters[base].style, shaped.clusters[mark].style);
        assert_eq!(shaped.owners[base], shaped.owners[mark],
            "real imported native layout must join the cross-style combining grapheme");
        let layout = wordcraft_layout::layout(&split, &mut wordcraft_layout::LayoutCache::new(),
            &wordcraft_layout::LayoutOptions::default());
        assert_eq!(layout.pages.len(), 1);
        let page = &layout.pages[0];
        let ordinary = selection::word(&split, page, &mut || Ok(())).unwrap();
        assert_eq!(ordinary.text, source);
        let point_at = |offset| {
            let glyph = ordinary.glyphs.iter().find(|g| g.start == offset).unwrap();
            [f64::from(glyph.bounds[0] + glyph.bounds[2]) / 2.0,
                f64::from(glyph.bounds[1] + glyph.bounds[3]) / 2.0]
        };
        // Hit329 has lower window edge201; hit72 has upper edge201. Neither may
        // leave a bare combining mark at the start or lose it at the end of Copy.
        let late = selection::word_context(&split, page, [point_at(329); 2], &mut || Ok(())).unwrap();
        assert_eq!(late.origin, 200);
        assert_eq!(late.page.text, format!("{base_text}\u{301}{suffix}"));
        assert_eq!((late.page.glyphs[0].start, late.page.glyphs[0].end), (0, 2));
        let early = selection::word_context(&split, page, [point_at(72); 2], &mut || Ok(())).unwrap();
        assert_eq!(early.origin, 0);
        assert_eq!(early.page.text, format!("{leading}\u{301}"));
        let last = early.page.glyphs.last().unwrap();
        assert_eq!((last.start, last.end), (200, 202));
        assert_eq!(late.total, early.total);
        assert_eq!(late.total, 330);
        assert!(!late.page.complete && !early.page.complete);
        assert!(selection::context_wire(Ok(late), 0, 1).len() <= selection::WIRE_LIMIT);
        assert!(selection::context_wire(Ok(early), 0, 1).len() <= selection::WIRE_LIMIT);
    }

}

#[test]
fn docx_signed_tracking_with_normal_trailing_space_preserves_the_native_pen() {
    // A narrow i at -32pt makes the first pen displacement negative. Two ordinary
    // positive-advance W glyphs follow, then an independently formatted normal space.
    // Uniform negative tracking would miss the old hanging > 0 compensation branch.
    let doc = word_tracking_fixture(&[("i", -640), ("WW", 20), (" ", 0)]);
    let paragraph = doc.body[0].as_para().unwrap();
    assert_eq!(paragraph.runs.iter().map(|run| (run.len, run.props.spacing)).collect::<Vec<_>>(),
        [(1, Some(-32.0)), (2, Some(1.0)), (1, Some(0.0))]);
    let layout = word_tracking_layout(&doc, 200.0);
    assert_eq!(layout.lines.len(), 1);
    assert_eq!(layout.clusters.len(), 4);
    let face = word_tracking_bundled_face(&layout);
    let i = wordcraft_fonts::shape_with_direction(&face, "i", &[wordcraft_fonts::feature_value(b"kern", 0)], |c| c, false).expect("the bundled Word fixture must shape successfully");
    let ww = wordcraft_fonts::shape_with_direction(&face, "WW", &[wordcraft_fonts::feature_value(b"kern", 0)], |c| c, false).expect("the bundled Word fixture must shape successfully");
    let space = wordcraft_fonts::shape_with_direction(&face, " ", &[wordcraft_fonts::feature_value(b"kern", 0)], |c| c, false).expect("the bundled Word fixture must shape successfully");
    assert_eq!((i.len(), ww.len(), space.len()), (1, 2, 1));
    assert!(i.iter().chain(&ww).chain(&space).all(|glyph| glyph.gid != 0));
    assert_eq!(ww.iter().map(|glyph| glyph.cluster).collect::<Vec<_>>(), [0, 1]);
    let scale = 16.0 / face.upem as f32;
    let advances = [i[0].x_advance as f32 * scale - 32.0,
        ww[0].x_advance as f32 * scale + 1.0,
        ww[1].x_advance as f32 * scale + 1.0,
        space[0].x_advance as f32 * scale];
    assert!(advances[0] < -1.0 && advances[1..].iter().all(|advance| *advance > 0.0));
    let line = &layout.lines[0];
    assert_eq!((line.c0, line.c1), (0, 4));
    assert!(line.hyphen.is_none());
    assert_eq!(layout.clusters[3].kind, wordcraft_layout::para::ClKind::Space);
    assert!(line.xs[4] - line.xs[3] > 0.0, "The trailing normal space must exercise positive hanging width");
    word_tracking_close(line.xs[0], 0.0, "Explicit left-aligned paragraph starts at zero");
    let mut pen = 0.0;
    for (index, advance) in advances.iter().copied().enumerate() {
        word_tracking_close(layout.clusters[index].adv, advance, "Imported tracking plus native advance");
        word_tracking_close(line.xs[index], pen, "Logical signed pen");
        word_tracking_close(line.cl_left(index).unwrap(), pen, "Physical pen must not clamp or translate signed tracking");
        word_tracking_close(line.cl_left(index).unwrap(), pen, "Physical interval starts at the signed pen");
        word_tracking_close(line.cl_right(index).unwrap(), pen + advance, "Physical interval retains the signed advance");
        pen += advance;
    }
    word_tracking_close(line.end_x(), pen, "Trailing caret retains the complete signed displacement");
    assert!(line.cl_left(1).unwrap() < line.cl_left(0).unwrap() - 1.0,
        "Positive following text must begin to the left of the negative-tracked initial glyph");

    // Removing only the final normal space cannot translate the preceding ink.
    let no_tail = word_tracking_fixture(&[("i", -640), ("WW", 20)]);
    let control = word_tracking_layout(&no_tail, 200.0);
    assert_eq!(control.lines.len(), 1);
    for index in 0..3 {
        word_tracking_close(line.cl_left(index).unwrap(), control.lines[0].cl_left(index).unwrap(),
            "Appending a normal trailing space must not apply hanging compensation to LTR ink");
    }
}


#[test]
fn docx_continuation_selection_retains_native_cluster_direction() {
    for (opener, word, rtl) in [('\u{202e}', "ABC", true), ('\u{202d}', "אבג", false)] {
        let source = format!("{opener}{}\u{202c}", format!("{word} ").repeat(900));
        let input = bidi_fixture(1, &source, false, false);
        // Explicitly size complex-script letters so both cases exercise pagination.
        let input = rewrite_parts(&input, |name, data| {
            if name != "word/document.xml" { return data; }
            let xml = String::from_utf8(data).unwrap();
            let normal_size = r#"<w:sz w:val="36"/>"#;
            assert_eq!(xml.matches(normal_size).count(), 1,
                "continuation fixture must author exactly one run size");
            xml.replacen(normal_size, r#"<w:sz w:val="36"/><w:szCs w:val="36"/>"#, 1).into_bytes()
        });
        let doc = wordcraft_docx::read(&input).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(),
            &wordcraft_layout::LayoutOptions::default());
        assert!(layout.pages.len() > 1,
            "actual imported paragraph must span pages: word={word:?}, opener={opener:?}, pages={}",
            layout.pages.len());
        let page = &layout.pages[1];
        let mut witnessed = false;
        for item in &page.items {
            let wordcraft_layout::Placed::Lines { story, path, para, l0, l1, .. } = item else { continue };
            let original = doc.para(*story, path).unwrap();
            if original.text != source { continue; }
            for line in &para.lines[*l0..*l1] {
                let n = word.chars().count();
                for k in line.c0..line.c1.saturating_sub(n - 1) {
                    let end = k + n;
                    if original.text.get(para.clusters[k].start..para.clusters[end - 1].end) != Some(word) { continue; }
                    assert!(para.clusters[k..end].iter().all(|c| (para.bidi_levels[c.start] % 2 == 1) == rtl));
                    let first = (line.cl_left(k).unwrap(), line.cl_right(k).unwrap());
                    let last = (line.cl_left(end - 1).unwrap(), line.cl_right(end - 1).unwrap());
                    assert_eq!(first.0 + first.1 > last.0 + last.1, rtl,
                        "independent physical cluster order must agree with the retained native levels");
                    witnessed = true;
                    break;
                }
                if witnessed { break; }
            }
        }
        assert!(witnessed, "must inspect a real continuation line, not fabricated boxes");
        let selected = selection::word(&doc, page, &mut || Ok(())).unwrap();
        assert!(!selected.text.contains(opener), "page slice must have lost the opener");
        let units: Vec<_> = selected.text.encode_utf16().collect();
        assert!(selected.boxes.iter().any(|b| String::from_utf16(&units[b.start as usize..b.end as usize]).unwrap() == word));
        assert!(selected.boxes.iter().all(|b| b.resolved_rtl == Some(rtl)));
        let bundled = render(&input, 1, 1, 1400, || false).unwrap().page_text.unwrap();
        let (queried, count) = page_text(&input, 1, 1, || false).unwrap();
        assert_eq!(count as usize, layout.pages.len());
        assert_eq!(selected.text, bundled.text);
        assert_eq!(selected.text, queried.text);
        let values = |text: &selection::PageText| text.boxes.iter()
            .map(|b| (b.start, b.end, b.bounds, b.resolved_rtl)).collect::<Vec<_>>();
        assert_eq!(values(&selected), values(&bundled));
        assert_eq!(values(&selected), values(&queried));
        let receipt = selection::wire(Ok(queried), 1, count);
        assert_eq!(&receipt[..4], b"ZFT3");
        assert!(receipt.len() <= selection::WIRE_LIMIT);
    }
}

#[test]
fn docx_selection_directions_follow_each_native_run_not_paragraph_base() {
    let source = "A \u{202e}ABC\u{202c} DEF \u{202d}אבג\u{202c} אבג";
    let input = bidi_fixture(1, source, false, false);
    let (text, _) = page_text(&input, 1, 0, || false).unwrap();
    assert_eq!(text.text, source);
    assert_eq!(selected_words(&text), ["A", "ABC", "DEF", "אבג", "אבג"]);
    assert_eq!(text.boxes.iter().map(|b| b.resolved_rtl).collect::<Vec<_>>(),
        [Some(false), Some(true), Some(false), Some(false), Some(true)]);
    let (mixed, _) = page_text(&bidi_fixture(1, "abcאבג", false, false), 1, 0, || false).unwrap();
    assert_eq!(mixed.boxes.len(), 1);
    assert_eq!(mixed.boxes[0].resolved_rtl, None, "mixed native runs retain the coarse endpoint convention");
}


#[test]
fn imported_docx_colored_zero_advance_mark_keeps_complete_text_and_grapheme() {
    use wordcraft_layout::display::{Draw, page_display};
    use deckcraft_geom::{Affine, KurboShape, Rect};
    let source = "BEFORE\nXa\u{301}B END";
    let mark = "\u{301}";
    let mark_run = word_run(mark).replace("000000", "D00000");
    let input = word_body(&format!("<w:p>{}<w:r><w:br/></w:r>{}{mark_run}{}</w:p>",
        word_run("BEFORE"), word_run("Xa"), word_run("B END")));
    let doc = wordcraft_docx::read_for_viewing(&input).unwrap();
    assert_eq!(doc.body[0].as_para().unwrap().text, source);
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(),
        &wordcraft_layout::LayoutOptions::default());
    assert_eq!(layout.shaping_errors, 0);
    assert_eq!(layout.pages.len(), 1);
    let page = &layout.pages[0];
    let mark_byte = source.find(mark).unwrap();
    let mark_start = source[..mark_byte].encode_utf16().count() as u32;
    let mut reached = 0;
    for item in &page.items {
        let wordcraft_layout::Placed::Lines { story, path, para, l0, l1, .. } = item else { continue };
        if doc.para(*story, path).is_none_or(|p| p.text != source) { continue; }
        for (li, line) in para.lines.iter().enumerate().take(*l1).skip(*l0) {
            for k in line.c0..line.c1 {
                let c = &para.clusters[k];
                if c.start != mark_byte { continue; }
                assert_eq!(c.end, mark_byte + mark.len());
                assert_eq!(c.kind, wordcraft_layout::para::ClKind::Text);
                assert_eq!(c.adv, 0.0, "exercise the real zero-advance path, not just colored text");
                assert_eq!(line.cl_left(k), line.cl_right(k));
                assert!(c.g0 < c.g1, "the mark must own actual shaped glyphs");
                assert_ne!(c.style, para.clusters[k - 1].style);
                assert!(li > *l0, "the mark must exercise a later line's baseline");
                reached += 1;
            }
        }
    }
    assert_eq!(reached, 1, "the imported fixture must reach exactly one own-glyph zero-advance mark");
    // Independent geometry witness: the actual display-list glyph origins, not
    // a borrowed base caret box or a second call to the selection helper.
    let mut expected: Option<Rect> = None;
    let mut displayed = 0;
    for draw in page_display(&doc, page, &crate::word_reader_display()) {
        let Draw::Glyphs { face, size, glyphs, text, alpha, synth_bold, synth_italic, x_scale, .. } = draw else { continue };
        if text != mark { continue; }
        assert!(alpha > 0.0 && !synth_bold && !face.has_color_glyphs());
        assert!(size > 0.0 && x_scale > 0.0);
        let skew = if synth_italic { Affine::new([1.0, 0.0, -0.21, 1.0, 0.0, 0.0]) } else { Affine::IDENTITY };
        for (gid, x, y) in glyphs {
            assert_ne!(gid, 0, "a missing-glyph box is not a combining-mark witness");
            let outline = wordcraft_fonts::FontDb::global().outline(&face, gid);
            assert!(!outline.elements().is_empty());
            let at = Affine::translate((f64::from(x), f64::from(y)))
                * Affine::scale_non_uniform(f64::from(x_scale), 1.0) * skew
                * Affine::scale(f64::from(size) / face.upem.max(1.0));
            let ink = at.transform_rect_bbox(outline.bounding_box());
            assert!(ink.width() > 0.0 && ink.height() > 0.0);
            expected = Some(expected.map_or(ink, |old| old.union(ink)));
            displayed += 1;
        }
    }
    assert!(displayed > 0);
    let selected = selection::word(&doc, page, &mut || Ok(())).unwrap();
    assert_eq!(selected.text, source, "Find must retain the mark and downstream END text");
    assert!(selected.complete, "measurable attached ink must not make the page unavailable");
    assert_eq!(selected_words(&selected), ["BEFORE", "Xa\u{301}B", "END"]);
    let actual = selected.glyphs.iter().find(|g| (g.start, g.end) == (mark_start, mark_start + 1)).unwrap();
    let ink = expected.unwrap();
    let expected = [ink.x0 / f64::from(page.w), ink.y0 / f64::from(page.h),
        ink.x1 / f64::from(page.w), ink.y1 / f64::from(page.h)];
    assert!(actual.bounds.iter().zip(expected).all(|(a, b)| (f64::from(*a) - b).abs() < 0.000001));
    assert!(actual.bounds[0] < actual.bounds[2] && actual.bounds[1] < actual.bounds[3]);
    let point = [f64::from(actual.bounds[0] + actual.bounds[2]) / 2.0,
        f64::from(actual.bounds[1] + actual.bounds[3]) / 2.0];
    let context = selection::word_context(&doc, page, [point; 2], &mut || Ok(())).unwrap();
    assert_eq!(context.origin, 0);
    assert_eq!(context.total, source.encode_utf16().count() as u32);
    assert_eq!(context.page.text, source);
    assert!(context.page.complete);
    assert!(context.page.glyphs.iter().any(|g| (g.start, g.end) == (mark_start - 1, mark_start + 1)),
        "point selection keeps the base and colored mark in one authored grapheme");
    assert!(!context.page.glyphs.iter().any(|g| g.start == mark_start));
    let (queried, pages) = page_text(&input, 1, 0, || false).unwrap();
    assert_eq!(pages, 1);
    assert_eq!(queried.text, source);
    assert!(queried.complete);
    assert_eq!(queried.glyphs.iter().map(|g| (g.start, g.end, g.bounds)).collect::<Vec<_>>(),
        selected.glyphs.iter().map(|g| (g.start, g.end, g.bounds)).collect::<Vec<_>>());
    assert_eq!(selection::word(&doc, page, &mut || Err("cancelled".into())).err().as_deref(), Some("cancelled"));
    for invalid in ["missing outline", "invalid geometry", "missing glyph"] {
        let mut unavailable = page.clone();
        let mut changed = 0;
        for item in &mut unavailable.items {
            let wordcraft_layout::Placed::Lines { para, .. } = item else { continue };
            let para = std::sync::Arc::make_mut(para);
            let Some(c) = para.clusters.iter().find(|c| c.start == mark_byte).cloned() else { continue };
            let face = &para.styles[c.style as usize].face;
            let blank = face.glyph_for(' ');
            assert!(wordcraft_fonts::FontDb::global().outline(face, blank).elements().is_empty());
            if invalid == "missing glyph" {
                assert!(!wordcraft_fonts::FontDb::global().outline(face, 0).elements().is_empty(),
                    "the .notdef witness must distinguish missing glyphs from absent outlines");
            }
            for g in &mut para.glyphs[c.g0 as usize..c.g1 as usize] {
                match invalid {
                    "invalid geometry" => g.dx = f32::NAN,
                    "missing glyph" => g.gid = 0,
                    _ => g.gid = blank,
                }
            }
            changed += 1;
        }
        assert_eq!(changed, 1);
        let partial = selection::word(&doc, &unavailable, &mut || Ok(())).unwrap();
        assert!(!partial.complete, "{invalid} must remain unavailable");
        assert_eq!(partial.text, "BEFORE\nXaB END");
    }
}
