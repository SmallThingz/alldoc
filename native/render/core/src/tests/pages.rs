use super::*;
mod word_fields;
mod word_styles;
mod word_pagination;

// Imported packages exercise reader options and the real shaping/raster paths.
fn with_extra_parts(base: &[u8], parts: &[(&str, &[u8])]) -> Vec<u8> {
    let mut source = zip::ZipArchive::new(Cursor::new(base)).unwrap();
    let mut output = zip::ZipWriter::new(Cursor::new(Vec::new()));
    let options = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
    for i in 0..source.len() {
        let mut part = source.by_index(i).unwrap();
        let name = part.name().unwrap().into_owned();
        assert!(!parts.iter().any(|(p, _)| *p == name), "new fixture parts must not shadow existing parts");
        let mut data = Vec::new();
        part.read_to_end(&mut data).unwrap();
        output.start_file(name, options).unwrap();
        output.write_all(&data).unwrap();
    }
    for (name, data) in parts {
        output.start_file(*name, options).unwrap();
        output.write_all(data).unwrap();
    }
    output.finish().unwrap().into_inner()
}

fn story_paragraph(label: &str) -> String {
    format!(r#"<w:p><w:pPr><w:spacing w:before="0" w:after="0"/></w:pPr><w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:color w:val="000000"/><w:sz w:val="32"/></w:rPr><w:t>{label}</w:t></w:r><w:r><w:drawing><wp:inline><wp:extent cx="304800" cy="304800"/><wp:docPr id="90" name="Opaque reader logo"/><a:graphic xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:nvPicPr><pic:cNvPr id="0" name="Logo"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="rIdReaderLogo"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="304800" cy="304800"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>"#)
}

fn header_footer_fixture() -> Vec<u8> {
    let base = paragraph_selection_fixture(1, &["BODY"]);
    let base = rewrite_parts(&base, |name, data| {
        let insert = match name {
            "word/document.xml" => {
                let mut xml = String::from_utf8(data).unwrap();
                let start = xml.find("<w:body>").unwrap() + "<w:body>".len();
                let end = xml.find("<w:sectPr").unwrap();
                xml.replace_range(start..end, &story_paragraph("BODY"));
                let sect = xml.find("<w:sectPr").unwrap();
                let at = sect + xml[sect..].find('>').unwrap() + 1;
                xml.insert_str(at, r#"<w:headerReference w:type="default" r:id="rIdReaderHeader"/><w:footerReference w:type="default" r:id="rIdReaderFooter"/>"#);
                return xml.into_bytes();
            }
            "word/_rels/document.xml.rels" => Some(("</Relationships>", r#"<Relationship Id="rIdReaderHeader" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="readerHeader.xml"/><Relationship Id="rIdReaderFooter" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/footer" Target="readerFooter.xml"/><Relationship Id="rIdReaderLogo" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/readerLogo.png"/>"#)),
            "[Content_Types].xml" => Some(("</Types>", r#"<Override PartName="/word/readerHeader.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml"/><Override PartName="/word/readerFooter.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml"/><Override PartName="/word/media/readerLogo.png" ContentType="image/png"/>"#)),
            _ => None,
        };
        if let Some((end, text)) = insert {
            let xml = String::from_utf8(data).unwrap();
            assert_eq!(xml.matches(end).count(), 1);
            xml.replace(end, &format!("{text}{end}")).into_bytes()
        } else { data }
    });
    let namespaces = r#"xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing""#;
    let header = format!(r#"<w:hdr {namespaces}>{}</w:hdr>"#, story_paragraph("HEADER"));
    let footer = format!(r#"<w:ftr {namespaces}>{}</w:ftr>"#, story_paragraph("FOOTER"));
    let rels = br#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rIdReaderLogo" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/readerLogo.png"/></Relationships>"#;
    let logo = opaque_picture_bytes();
    with_extra_parts(&base, &[
        ("word/readerHeader.xml", header.as_bytes()), ("word/readerFooter.xml", footer.as_bytes()),
        ("word/_rels/readerHeader.xml.rels", rels), ("word/_rels/readerFooter.xml.rels", rels),
        ("word/media/readerLogo.png", &logo),
    ])
}

#[test]
fn word_bootstrap_wire_matches_authored_layout_and_selection_without_png() {
    let source = header_footer_fixture();
    let authored = render(&source, 1, 0, WORD_REFERENCE_SIDE, || false).unwrap();
    let text = selection::wire(Ok(authored.page_text.unwrap()), 0, authored.pages);
    let mut wire = Vec::new();
    assert!(reader_wire::write_word_bootstrap(&mut wire, word_bootstrap(&source, || false)).unwrap());
    let note = authored.note.as_bytes();
    let number = |at| u32::from_le_bytes(wire[at..at + 4].try_into().unwrap());
    assert_eq!(&wire[..4], b"WMB1");
    assert_eq!(number(4), 1);
    assert_eq!((number(8), number(12), number(16)), (authored.width, authored.height, authored.pages));
    assert_eq!((number(20), number(24), number(28)), (note.len() as u32, text.len() as u32, 0));
    assert_eq!(&wire[32..32 + note.len()], note);
    assert_eq!(&wire[32 + note.len()..], text.as_slice());
    assert!(!authored.data.is_empty());
}

#[test]
fn word_bootstrap_cancellation_is_an_error_receipt_without_layout_or_text() {
    let source = paragraph_selection_fixture(1, &["Cancelled layout"]);
    let mut wire = Vec::new();
    assert!(!reader_wire::write_word_bootstrap(&mut wire, word_bootstrap(&source, || true)).unwrap());
    assert_eq!(&wire[..4], b"WMB1");
    assert_eq!(&wire[4..20], &[0; 16]);
    assert_eq!(&wire[24..32], &[0; 8]);
    assert_eq!(&wire[32..], b"CANCELLED");
    assert!(word_bootstrap(&source, || false).is_ok());
}

#[test]
fn docx_reader_paints_header_body_footer_at_authored_opacity_and_reports_logo_regions() {
    let input = header_footer_fixture();
    let doc = wordcraft_docx::read(&input).unwrap();
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(),
        &wordcraft_layout::LayoutOptions::default());
    assert_eq!(layout.pages.len(), 1);
    assert!(!layout.pages[0].header.is_empty() && !layout.pages[0].footer.is_empty());
    // The reader changes its options, not the upstream editor's focus policy.
    assert!(wordcraft_layout::display::DisplayOptions::default().dim_header);
    assert!(!word_reader_display().dim_header && !word_reader_display().dim_body);
    assert!(word_reader_display().markup);
    let page = render(&input, 1, 0, 1400, || false).unwrap();
    let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
    let text = page.page_text.as_ref().unwrap();
    let words = selected_words(text);
    assert_eq!(words, ["HEADER", "BODY", "FOOTER"]);
    for label in ["HEADER", "BODY", "FOOTER"] {
        let bounds = text.boxes[words.iter().position(|w| w == label).unwrap()].bounds;
        let dark = pixels.enumerate_pixels().filter(|(x, y, pixel)| {
            let px = (*x as f32 + 0.5) / page.width as f32;
            let py = (*y as f32 + 0.5) / page.height as f32;
            px >= bounds[0] && px <= bounds[2] && py >= bounds[1] && py <= bounds[3]
                && pixel[0] < 20 && pixel[1] < 20 && pixel[2] < 20 && pixel[3] == 255
        }).count();
        assert!(dark > 20, "{label} must have opaque black glyph interiors, not editor dimming");
    }
    let regions = page.raster_regions.as_ref().expect("opaque header/footer logos have complete image metadata");
    assert_eq!(regions.len(), 3);
    for region in regions {
        let count = pixels.enumerate_pixels().filter(|(x, y, pixel)| {
            let px = (*x as f32 + 0.5) / page.width as f32;
            let py = (*y as f32 + 0.5) / page.height as f32;
            px >= region[0] && px <= region[2] && py >= region[1] && py <= region[3]
                && pixel.0 == [217, 17, 191, 255]
        }).count();
        assert!(count > 100, "each imported story must paint its opaque logo");
    }
    let header = regions.iter().min_by(|a, b| a[1].total_cmp(&b[1])).unwrap();
    let detail = render_region(&input, 1, 0, Region {
        left: f64::from((header[0] - 0.01).max(0.0)),
        top: f64::from((header[1] - 0.01).max(0.0)),
        right: f64::from((header[2] + 0.01).min(1.0)),
        bottom: f64::from((header[3] + 0.01).min(1.0)), width: 256, height: 256,
    }, || false).unwrap();
    assert_eq!(detail.raster_regions.as_ref().unwrap().len(), 1);
    assert!(image::load_from_memory(&detail.data).unwrap().into_rgba8().pixels()
        .filter(|p| p.0 == [217, 17, 191, 255]).count() > 1000);
}


#[test]
fn docx_wrapped_selection_separates_footer_and_cells_but_preserves_column_continuations() {
    let body_text = "A".repeat(800);
    let paragraph = |text: &str| format!(r#"<w:p><w:pPr><w:spacing w:before="0" w:after="0" w:line="400" w:lineRule="exact"/></w:pPr><w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:sz w:val="24"/></w:rPr><w:t>{text}</w:t></w:r></w:p>"#);
    for table in [false, true] {
        let body = if table {
            format!(r#"<w:tbl><w:tblPr/><w:tblGrid><w:gridCol w:w="2400"/><w:gridCol w:w="2400"/></w:tblGrid><w:tr><w:tc><w:tcPr/>{}</w:tc><w:tc><w:tcPr/>{}</w:tc></w:tr></w:tbl>"#,
                paragraph(&body_text), paragraph("SIDE"))
        } else { paragraph(&body_text) };
        let columns = if table { "" } else { r#"<w:cols w:num="2" w:space="200"/>"# };
        let section = format!(r#"<w:sectPr><w:headerReference w:type="default" r:id="rIdReaderHeader"/><w:footerReference w:type="default" r:id="rIdReaderFooter"/><w:pgSz w:w="6000" w:h="4000"/><w:pgMar w:top="400" w:bottom="400" w:left="400" w:right="400" w:header="100" w:footer="100"/>{columns}</w:sectPr>"#);
        let input = rewrite_parts(&header_footer_fixture(), |name, data| {
            if name != "word/document.xml" { return data; }
            let mut xml = String::from_utf8(data).unwrap();
            let from = xml.find("<w:body>").unwrap() + "<w:body>".len();
            let sect = xml.find("<w:sectPr").unwrap();
            let until = sect + xml[sect..].find("</w:sectPr>").unwrap() + "</w:sectPr>".len();
            xml.replace_range(from..until, &format!("{body}{section}"));
            xml.into_bytes()
        });
        let doc = wordcraft_docx::read_for_viewing(&input).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        assert!(layout.pages.len() > 1, "the imported paragraph must cross a page");
        let first_fragments = layout.pages[0].items.iter().filter_map(|item| match item {
            wordcraft_layout::Placed::Lines { story, path, para, l0, l1, .. }
                if doc.para(*story, path).is_some_and(|source| source.text == body_text) => Some((para, *l0, *l1)),
            _ => None,
        }).collect::<Vec<_>>();
        assert!(!first_fragments.is_empty());
        assert!(first_fragments.iter().all(|(para, _, l1)|
            para.lines[*l1 - 1].end == wordcraft_layout::para::LineEnd::Wrap), "exercise retained mid-paragraph fragments");
        if !table { assert!(first_fragments.len() >= 2, "same-paragraph column ranges must stay contiguous in copied text"); }
        let mut copied_body = String::new();
        let mut first_text = None;
        for (index, page) in layout.pages.iter().enumerate() {
            let selected = selection::word(&doc, page, &mut || Ok(())).unwrap();
            assert!(selected.complete);
            let text = selected.text.strip_prefix("HEADER\n").unwrap();
            let mut body = text.strip_suffix("\nFOOTER").expect("the footer has its own paragraph boundary");
            if table && index == 0 {
                body = body.strip_suffix("\nSIDE").expect("the sibling cell has its own paragraph boundary");
            }
            assert!(!body.is_empty() && body.chars().all(|ch| ch == 'A'), "soft wraps must add no spaces or blank lines");
            copied_body.push_str(body);
            let words = selected_words(&selected);
            let footer = &selected.boxes[words.iter().position(|word| word == "FOOTER").unwrap()];
            assert_eq!(footer.start as usize, selected.text.encode_utf16().count() - "FOOTER".len());
            if index == 0 { first_text = Some(selected.text); }
        }
        assert_eq!(copied_body, body_text, "every authored body character survives once");
        let (fallback, count) = page_text(&input, 1, 0, || false).unwrap();
        assert_eq!(count as usize, layout.pages.len());
        assert_eq!(fallback.text, first_text.unwrap());
    }
}

fn slide_runs_fixture(runs: &str) -> Vec<u8> {
    let base = paragraph_selection_fixture(2, &["REPLACE"]);
    rewrite_parts(&base, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        let xml = String::from_utf8(data).unwrap();
        let marker = r#"<a:r><a:rPr sz="1200"/><a:t xml:space="preserve">REPLACE</a:t></a:r>"#;
        assert_eq!(xml.matches(marker).count(), 1);
        xml.replace(marker, runs).replace("<p:cSld>", r#"<p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>"#).into_bytes()
    })
}

fn black_run(text: &str, size: u32, cap: &str, alpha: u32, color: &str) -> String {
    format!(r#"<a:r><a:rPr sz="{size}" cap="{cap}"><a:solidFill><a:srgbClr val="{color}"><a:alpha val="{alpha}"/></a:srgbClr></a:solidFill><a:latin typeface="Source Sans 3"/></a:rPr><a:t>{text}</a:t></a:r>"#)
}

#[test]
fn pptx_mixed_small_caps_keeps_per_glyph_size_and_matches_explicit_size_control() {
    for source in ["HhH", "hHh"] {
        let input = slide_runs_fixture(&black_run(source, 3200, "small", 100_000, "000000"));
        let reference: String = source.chars().map(|c|
            black_run("H", if c.is_lowercase() { 2560 } else { 3200 }, "none", 100_000, "000000")).collect();
        let reference = slide_runs_fixture(&reference);
        let pres = deckcraft_pptx::import(&input).unwrap();
        let placed = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
        let runs: Vec<_> = placed.texts.iter().flat_map(|p| &p.layout.runs)
            .filter(|r| !r.glyphs.is_empty()).collect();
        assert_eq!(runs.len(), 3, "a size change within one authored run starts a new glyph run");
        for (i, (run, ch)) in runs.iter().zip(source.chars()).enumerate() {
            assert_eq!(run.chars, (i, i + 1));
            assert!((run.size - if ch.is_lowercase() { 25.6 } else { 32.0 }).abs() < 1e-9);
        }
        let actual = render(&input, 2, 0, 1400, || false).unwrap();
        let expected = render(&reference, 2, 0, 1400, || false).unwrap();
        let actual_pixels = image::load_from_memory(&actual.data).unwrap().into_rgba8();
        let expected_pixels = image::load_from_memory(&expected.data).unwrap().into_rgba8();
        assert_eq!(actual_pixels.dimensions(), expected_pixels.dimensions());
        assert!(actual_pixels.as_raw() == expected_pixels.as_raw(),
            "mixed small caps must paint like independently authored uppercase glyphs at 100%/80% sizes");
        assert_eq!(actual.page_text.as_ref().unwrap().text, source, "Copy retains authored case");
        let (fallback, _) = page_text(&input, 2, 0, || false).unwrap();
        assert_eq!(fallback.text, source);
        assert_eq!(fallback.boxes.iter().map(|b| (b.start, b.end, b.bounds)).collect::<Vec<_>>(),
            actual.page_text.as_ref().unwrap().boxes.iter().map(|b| (b.start, b.end, b.bounds)).collect::<Vec<_>>());
    }
}

#[test]
fn pptx_solid_text_alpha_is_applied_once_in_import_layout_and_raster() {
    let label = "Opacity";
    for (alpha, byte, reference_color) in [(0, 0, "FFFFFF"), (50_000, 128, "7F7F7F"), (100_000, 255, "000000")] {
        let input = slide_runs_fixture(&black_run(label, 3200, "none", alpha, "000000"));
        let reference = slide_runs_fixture(&black_run(label, 3200, "none", 100_000, reference_color));
        let pres = deckcraft_pptx::import(&input).unwrap();
        let placed = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
        let run = placed.texts.iter().flat_map(|p| &p.layout.runs).find(|r| !r.glyphs.is_empty()).unwrap();
        assert_eq!(run.color.a, byte);
        assert_eq!(run.alpha, 1.0, "solid fill opacity is already resolved into RGBA");
        let actual = render(&input, 2, 0, 1400, || false).unwrap();
        let expected = render(&reference, 2, 0, 1400, || false).unwrap();
        let actual_pixels = image::load_from_memory(&actual.data).unwrap().into_rgba8();
        let expected_pixels = image::load_from_memory(&expected.data).unwrap().into_rgba8();
        assert_eq!(actual_pixels.dimensions(), expected_pixels.dimensions());
        // A black half-alpha glyph over white is independently authored opaque #7f7f7f.
        // Two levels allow premultiplication/antialias rounding; double alpha differs by ~64.
        assert!(actual_pixels.as_raw().iter().zip(expected_pixels.as_raw())
            .all(|(a, b)| a.abs_diff(*b) <= 2));
        let text = actual.page_text.as_ref().unwrap();
        if alpha == 0 {
            assert!(text.text.is_empty() && text.boxes.is_empty());
            assert!(actual_pixels.pixels().all(|p| p.0 == [255, 255, 255, 255]));
        } else {
            assert_eq!(text.text, label);
            let darkest = actual_pixels.pixels().map(|p| p[0]).min().unwrap();
            assert!(darkest.abs_diff(if alpha == 50_000 { 127 } else { 0 }) <= 2,
                "real glyph interiors must reach the authored opacity");
            assert_eq!(selected_words(text), [label]);
        }
        let (fallback, _) = page_text(&input, 2, 0, || false).unwrap();
        assert_eq!(fallback.text, text.text);
        assert_eq!(fallback.boxes.iter().map(|b| (b.start, b.end, b.bounds)).collect::<Vec<_>>(),
            text.boxes.iter().map(|b| (b.start, b.end, b.bounds)).collect::<Vec<_>>());
    }
}


// W01 imported-document regressions. Expected values come from authored XML,
// independently explicit controls, and actual glyph ink rather than missing glyphs.
fn word_fidelity_fixture(paragraphs: &str) -> Vec<u8> {
    let base = paragraph_selection_fixture(1, &["REPLACE"]);
    rewrite_parts(&base, |name, data| {
        if name != "word/document.xml" { return data; }
        let mut xml = String::from_utf8(data).unwrap();
        let from = xml.find("<w:body>").unwrap() + "<w:body>".len();
        let to = xml.find("<w:sectPr").unwrap();
        xml.replace_range(from..to, paragraphs);
        xml.into_bytes()
    })
}

fn word_fidelity_run(text: &str, extra: &str) -> String {
    format!(r#"<w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:sz w:val="40"/><w:color w:val="000000"/>{extra}</w:rPr><w:t>{text}</w:t></w:r>"#)
}

fn word_fidelity_paragraph(runs: &str) -> String {
    format!(r#"<w:p><w:pPr><w:spacing w:before="0" w:after="0"/><w:jc w:val="left"/></w:pPr>{runs}</w:p>"#)
}

fn dark_ink(pixels: &image::RgbaImage, left: u32, right: u32) -> (u32, u32, u32, u32) {
    let mut bounds: Option<(u32, u32, u32, u32)> = None;
    for (x, y, pixel) in pixels.enumerate_pixels() {
        if x >= left && x < right && pixel[0] < 64 && pixel[1] < 64 && pixel[2] < 64 {
            bounds = Some(match bounds {
                None => (x, y, x + 1, y + 1),
                Some((l, t, r, b)) => (l.min(x), t.min(y), r.max(x + 1), b.max(y + 1)),
            });
        }
    }
    bounds.expect("the imported bundled-font fixture must paint real dark ink")
}

#[test]
fn docx_run_style_identity_preserves_positions_and_distinct_decorations() {
    use wordcraft_layout::display::{Draw, Stroke};
    let runs = [0, 12, -12].map(|position|
        word_fidelity_run("H", &format!(r#"<w:position w:val="{position}"/>"#))).join("");
    let input = word_fidelity_fixture(&word_fidelity_paragraph(&runs));
    let doc = wordcraft_docx::read(&input).unwrap();
    let p = doc.body[0].as_para().unwrap();
    assert_eq!(p.runs.iter().map(|r| r.props.position).collect::<Vec<_>>(),
        [Some(0.0), Some(6.0), Some(-6.0)]);
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    assert_eq!(layout.pages.len(), 1);
    let display = wordcraft_layout::display::page_display(&doc, &layout.pages[0], &word_reader_display());
    let glyphs: Vec<_> = display.iter().filter_map(|d| match d {
        Draw::Glyphs { face, glyphs, text, .. } if text == "H" => {
            assert_eq!(face.family, "Source Sans 3");
            assert!(wordcraft_fonts::bundled().iter().any(|bytes| *bytes == face.data()));
            assert_eq!(glyphs.len(), 1);
            assert_ne!(glyphs[0].0, 0);
            Some(glyphs[0])
        }
        _ => None,
    }).collect();
    assert_eq!(glyphs.len(), 3, "different baseline shifts must not share one stored style");
    assert!((glyphs[0].2 - glyphs[1].2 - 6.0).abs() < 0.001);
    assert!((glyphs[2].2 - glyphs[0].2 - 6.0).abs() < 0.001);
    let page = render(&input, 1, 0, 1584, || false).unwrap();
    assert_eq!(page.height, 1584);
    let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
    let scale = page.height as f32 / layout.pages[0].h;
    let bands: Vec<_> = glyphs.iter().enumerate().map(|(i, g)| {
        let left = (g.1 * scale).floor() as u32;
        let right = glyphs.get(i + 1).map_or(left + 60, |next| (next.1 * scale).floor() as u32);
        dark_ink(&pixels, left, right)
    }).collect();
    let shift = (6.0 * scale).round() as i32;
    assert_eq!(bands[0].1 as i32 - bands[1].1 as i32, shift);
    assert_eq!(bands[2].1 as i32 - bands[0].1 as i32, shift);
    assert_eq!(page.page_text.as_ref().unwrap().text, "HHH");

    let runs = [
        word_fidelity_run("A", r#"<w:u w:val="single" w:color="FF0000"/>"#),
        word_fidelity_run("B", r#"<w:u w:val="single" w:color="0000FF"/>"#),
        word_fidelity_run("C", "<w:strike/>"),
        word_fidelity_run("D", "<w:dstrike/>"),
    ].join("");
    let doc = wordcraft_docx::read(&word_fidelity_fixture(&word_fidelity_paragraph(&runs))).unwrap();
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    let display = wordcraft_layout::display::page_display(&doc, &layout.pages[0], &word_reader_display());
    let decorations: Vec<_> = display.iter().filter_map(|d| match d {
        Draw::Line { color, stroke, .. } => Some((*color, *stroke)),
        _ => None,
    }).collect();
    assert_eq!(decorations, [
        (wordcraft_doc::props::Rgb(255, 0, 0), Stroke::Solid),
        (wordcraft_doc::props::Rgb(0, 0, 255), Stroke::Solid),
        (wordcraft_doc::props::Rgb(0, 0, 0), Stroke::Solid),
        (wordcraft_doc::props::Rgb(0, 0, 0), Stroke::Double),
    ]);
}

#[test]
fn docx_horizontal_character_scale_changes_real_ink_and_selection_together() {
    use wordcraft_layout::display::Draw;
    for (font, synthesized) in [("Source Sans 3", false), ("JetBrains Mono", true)] {
        let mut measurements = Vec::new();
        for percent in [50, 100, 200] {
            let extra = if synthesized { "<w:b/><w:i/>" } else { r#"<w:b w:val="0"/><w:i w:val="0"/>"# };
            let run = format!(r#"<w:r><w:rPr><w:rFonts w:ascii="{font}" w:hAnsi="{font}"/><w:sz w:val="160"/><w:color w:val="000000"/><w:w w:val="{percent}"/>{extra}</w:rPr><w:t>W</w:t></w:r>"#);
            let input = word_fidelity_fixture(&word_fidelity_paragraph(&run));
            let doc = wordcraft_docx::read(&input).unwrap();
            let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
            assert_eq!(layout.pages.len(), 1);
            let display = wordcraft_layout::display::page_display(&doc, &layout.pages[0], &word_reader_display());
            let runs: Vec<_> = display.iter().filter_map(|d| match d {
                Draw::Glyphs { face, glyphs, synth_bold, synth_italic, x_scale, text, .. } if text == "W" => {
                    assert_eq!(face.family, font);
                    assert!(wordcraft_fonts::bundled().iter().any(|bytes| *bytes == face.data()));
                    assert_eq!((*synth_bold, *synth_italic), (synthesized, synthesized));
                    assert_eq!(*x_scale, percent as f32 / 100.0);
                    assert_eq!(glyphs.len(), 1);
                    assert_ne!(glyphs[0].0, 0);
                    Some(glyphs[0])
                }
                _ => None,
            }).collect();
            assert_eq!(runs.len(), 1);
            let page = render(&input, 1, 0, 1584, || false).unwrap();
            let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
            let ink = dark_ink(&pixels, 0, page.width);
            let text = page.page_text.as_ref().unwrap();
            assert_eq!(text.text, "W");
            assert_eq!(text.boxes.len(), 1);
            let bounds = text.boxes[0].bounds;
            assert_eq!((text.boxes[0].start, text.boxes[0].end), (0, 1));
            let advance = (bounds[2] - bounds[0]) * page.width as f32;
            measurements.push((ink, advance, runs[0]));
        }
        let (normal, advance, origin) = measurements[1];
        assert!(normal.2 - normal.0 > 30);
        for ((ink, actual_advance, actual_origin), factor) in measurements.iter().zip([0.5, 1.0, 2.0]) {
            assert!(((*actual_advance as f64) - advance as f64 * factor).abs() < 0.01);
            assert_eq!((actual_origin.1, actual_origin.2), (origin.1, origin.2));
            assert!(((ink.2 - ink.0) as f64 - (normal.2 - normal.0) as f64 * factor).abs() <= 3.0,
                "horizontal scale must affect actual fill and synthetic-stroke ink");
            assert!((ink.1 as i32 - normal.1 as i32).abs() <= 1);
            assert!((ink.3 as i32 - normal.3 as i32).abs() <= 1);
        }
    }
}

fn slide_fidelity_fixture(shapes: &str) -> Vec<u8> {
    let base = paragraph_selection_fixture(2, &["REPLACE"]);
    rewrite_parts(&base, |name, data| {
        if name != "ppt/slides/slide1.xml" { return data; }
        let mut xml = String::from_utf8(data).unwrap();
        let from = xml.find("<p:grpSpPr/>").unwrap() + "<p:grpSpPr/>".len();
        let to = xml.find("</p:spTree>").unwrap();
        xml.replace_range(from..to, shapes);
        xml.into_bytes()
    })
}

fn fidelity_text_shape(id: u32, x: u32, width: u32, body: &str, paragraphs: &str) -> String {
    format!(r#"<p:sp><p:nvSpPr><p:cNvPr id="{id}" name="Native fidelity"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="{x}" y="914400"/><a:ext cx="{width}" cy="762000"/></a:xfrm></p:spPr><p:txBody><a:bodyPr lIns="0" rIns="0" tIns="0" bIns="0" {body}><a:noAutofit/></a:bodyPr><a:lstStyle/>{paragraphs}</p:txBody></p:sp>"#)
}

#[test]
fn pptx_two_column_bullets_follow_body_baselines_and_explicit_column_raster() {
    let paragraphs: Vec<_> = ["One", "Two", "Three", "Four"].iter().map(|label| format!(
        r#"<a:p><a:pPr marL="254000" indent="-190500"><a:lnSpc><a:spcPts val="2400"/></a:lnSpc><a:spcBef><a:spcPts val="0"/></a:spcBef><a:spcAft><a:spcPts val="0"/></a:spcAft><a:buFont typeface="Ubuntu"/><a:buChar char="•"/></a:pPr><a:r><a:rPr sz="1600"><a:solidFill><a:srgbClr val="000000"/></a:solidFill><a:latin typeface="Ubuntu"/></a:rPr><a:t>{label}</a:t></a:r><a:endParaRPr sz="1600"><a:latin typeface="Ubuntu"/></a:endParaRPr></a:p>"#
    )).collect();
    for anchor in ["t", "ctr", "b"] {
        let body = format!(r#"numCol="2" spcCol="254000" anchor="{anchor}""#);
        let input = slide_fidelity_fixture(&fidelity_text_shape(70, 914400, 6096000, &body, &paragraphs.join("")));
        let pres = deckcraft_pptx::import(&input).unwrap();
        let placed = deckcraft_render::place_slide(&pres, 0).expect("the Deck fixture must place successfully");
        assert_eq!(placed.texts.len(), 1);
        let layout = &placed.texts[0].layout;
        assert_eq!(layout.lines.len(), 4);
        assert_eq!(layout.lines.iter().map(|l| l.column).collect::<Vec<_>>(), [0, 0, 1, 1]);
        let bullets: Vec<_> = layout.runs.iter().filter(|r| r.chars == (0, 0) && !r.glyphs.is_empty()).collect();
        assert_eq!(bullets.len(), 4);
        for bullet in bullets {
            assert!(bullet.glyphs.iter().all(|g| g.0 != 0));
            let line = &layout.lines[bullet.para];
            assert!(bullet.glyphs.iter().all(|g| (g.2 - line.baseline).abs() < 0.001));
        }
        let reference_body = format!(r#"anchor="{anchor}""#);
        // Author independent single-column controls in the same shape coordinate
        // frame. A separate x=322pt transform rounds glyph-local f32 positions
        // differently from the actual 250pt column offset before rasterization.
        let second_column = fidelity_text_shape(71, 914400, 6096000, &reference_body,
            &paragraphs[2..].join(""))
            .replacen(r#"lIns="0""#, r#"lIns="3175000""#, 1);
        let reference = slide_fidelity_fixture(&format!("{}{}",
            fidelity_text_shape(70, 914400, 2921000, &reference_body, &paragraphs[..2].join("")),
            second_column));
        // 480pt body, 20pt gap -> two independent 230pt columns, second at x=322pt.
        let reference_pres = deckcraft_pptx::import(&reference).unwrap();
        let reference_placed = deckcraft_render::place_slide(&reference_pres, 0).expect("the Deck reference fixture must place successfully");
        assert_eq!(reference_placed.texts.len(), 2);
        for text in &reference_placed.texts {
            assert_eq!(text.transform.as_coeffs(), [1.0, 0.0, 0.0, 1.0, 72.0, 72.0]);
            assert_eq!(text.layout.inner.width(), 230.0);
        }
        assert_eq!(reference_placed.texts[0].layout.inner.x0, 0.0);
        assert_eq!(reference_placed.texts[1].layout.inner.x0, 250.0);
        let actual = render(&input, 2, 0, 1400, || false).unwrap();
        let expected = render(&reference, 2, 0, 1400, || false).unwrap();
        assert_exact_pixels(image::load_from_memory(&actual.data).unwrap().into_rgba8().as_raw(),
            image::load_from_memory(&expected.data).unwrap().into_rgba8().as_raw(), "two-column bullets must match explicit column raster");
        assert_eq!(actual.page_text.as_ref().unwrap().text, "One\nTwo\nThree\nFour");
    }
}

#[test]
fn pptx_paragraph_default_run_properties_inherit_below_explicit_runs_and_end_mark() {
    let defaults = r#"<a:defRPr sz="2800" b="1"><a:solidFill><a:srgbClr val="C00000"/></a:solidFill><a:latin typeface="Ubuntu"/></a:defRPr>"#;
    let explicit = r#"<a:rPr sz="2800" b="1"><a:solidFill><a:srgbClr val="C00000"/></a:solidFill><a:latin typeface="Ubuntu"/></a:rPr>"#;
    let override_run = r#"<a:rPr sz="1400" b="0"><a:solidFill><a:srgbClr val="0000C0"/></a:solidFill></a:rPr>"#;
    let inherited = format!(r#"<a:p><a:pPr><a:buNone/>{defaults}</a:pPr><a:r><a:t>A</a:t></a:r><a:r>{override_run}<a:t>B</a:t></a:r><a:br/><a:fld id="1" type="unchanged"><a:t>C</a:t></a:fld><a:endParaRPr i="1"/></a:p><a:p><a:pPr><a:buNone/></a:pPr><a:r><a:rPr sz="1000" b="0"/><a:t>D</a:t></a:r></a:p>"#);
    let fully_explicit = inherited.replace(defaults, "")
        .replace("<a:r><a:t>A", &format!("<a:r>{explicit}<a:t>A"))
        .replace(override_run, &override_run.replace("</a:rPr>", r#"<a:latin typeface="Ubuntu"/></a:rPr>"#))
        .replace("<a:br/>", &format!("<a:br>{explicit}</a:br>"))
        .replace(r#"type="unchanged"><a:t>C"#, &format!(r#"type="unchanged">{explicit}<a:t>C"#))
        .replace(r#"<a:endParaRPr i="1"/>"#, &explicit.replace("<a:rPr ", r#"<a:endParaRPr i="1" "#).replace("</a:rPr>", "</a:endParaRPr>"));
    let input = slide_fidelity_fixture(&fidelity_text_shape(70, 914400, 6096000, "", &inherited));
    let reference = slide_fidelity_fixture(&fidelity_text_shape(70, 914400, 6096000, "", &fully_explicit));
    let pres = deckcraft_pptx::import(&input).unwrap();
    let body = pres.slides[0].shapes[0].text.as_ref().unwrap();
    let p = &body.paragraphs[0];
    assert_eq!(p.runs.len(), 4);
    let ctx = deckcraft_model::resolve::Ctx::for_slide(&pres, &pres.slides[0]).unwrap();
    let shape = &pres.slides[0].shapes[0];
    let resolved: Vec<_> = p.runs.iter().map(|run| deckcraft_model::resolve::run(&ctx, shape, p, &run.props)).collect();
    assert_eq!(resolved.iter().map(|r| r.size).collect::<Vec<_>>(),
        [Some(28.0), Some(14.0), Some(28.0), Some(28.0)]);
    assert_eq!(resolved[1].bold, Some(false));
    assert_eq!(resolved[1].font.as_deref(), Some("Ubuntu"));
    let end = deckcraft_model::resolve::run(&ctx, shape, p, &p.end_props);
    assert_eq!((end.size, end.bold, end.italic), (Some(28.0), Some(true), Some(true)));
    assert_eq!(p.runs[0].props.size, None, "inherited defaults must remain editable paragraph properties");
    assert_eq!(p.def_props.size, Some(28.0));
    assert_eq!(body.paragraphs[1].runs[0].props.font, None, "defaults must not leak into the next paragraph");
    let actual = render(&input, 2, 0, 1400, || false).unwrap();
    let expected = render(&reference, 2, 0, 1400, || false).unwrap();
    let pixels = image::load_from_memory(&actual.data).unwrap().into_rgba8();
    assert!(pixels.pixels().filter(|p| p[0] > 100 && p[1] < 64 && p[2] < 64).count() > 10);
    assert!(pixels.pixels().filter(|p| p[2] > 100 && p[0] < 64 && p[1] < 64).count() > 10);
    assert_exact_pixels(pixels.as_raw(), image::load_from_memory(&expected.data).unwrap().into_rgba8().as_raw(), "paragraph defaults must match explicit text raster");
    assert_eq!(actual.page_text.as_ref().unwrap().text, expected.page_text.as_ref().unwrap().text);
}

#[test]
fn docx_completed_pagination_replaces_stale_body_and_footer_page_counts() {
    use wordcraft_layout::fields::{FieldCtx, field_text};
    // Latest Word evaluates page fields against each provisional count, then
    // repeats body layout until the actual totals settle. Cache identity follows
    // those numeric inputs; there is no separate provisional/final flag.
    let provisional = FieldCtx { page: 1, pages: 1, section_pages: 1, section: 1, ..Default::default() };
    let final_ctx = FieldCtx { page: 2, pages: 3, section_pages: 3, section: 1, ..Default::default() };
    let same_counts = provisional.clone();
    assert_eq!(provisional.page_key(), same_counts.page_key());
    assert_ne!(provisional.page_key(), final_ctx.page_key());
    for (input, changed) in [
        ("page", FieldCtx { page: 2, ..provisional.clone() }),
        ("pages", FieldCtx { pages: 2, ..provisional.clone() }),
        ("section_pages", FieldCtx { section_pages: 2, ..provisional.clone() }),
        ("section", FieldCtx { section: 2, ..provisional.clone() }),
        ("page_format", FieldCtx { page_format: wordcraft_doc::section::NumFormat::UpperRoman, ..provisional.clone() }),
        ("bookmarks_key", FieldCtx { bookmarks_key: 1, ..provisional.clone() }),
    ] {
        assert_ne!(provisional.page_key(), changed.page_key(), "changing {input} must invalidate page-field layout");
    }
    for (name, final_value) in [("PAGE", "2"), ("NUMPAGES", "3"), ("SECTIONPAGES", "3"), ("SECTION", "1")] {
        assert_eq!(field_text(name, "SAVED", &provisional), ("1".into(), true));
        assert_eq!(field_text(name, "", &provisional), ("1".into(), true));
        assert_eq!(field_text(name, "SAVED", &final_ctx), (final_value.into(), true));
    }
    assert_eq!(field_text("NUMPAGES", "9", &final_ctx), ("3".into(), true));
    assert_eq!(field_text("DATE", "SAVED", &provisional), ("SAVED".into(), false));
    let field = |saved: &str| format!(r#"<w:fldSimple w:instr="NUMPAGES">{}</w:fldSimple>"#, word_fidelity_run(saved, ""));
    let base = header_footer_fixture();
    let make = |fields: bool| rewrite_parts(&base, |name, data| {
        let mut xml = match name {
            "word/document.xml" | "word/readerFooter.xml" => String::from_utf8(data).unwrap(),
            _ => return data,
        };
        if name == "word/document.xml" {
            let first = word_fidelity_paragraph(&if fields { field("9") } else { word_fidelity_run("3", "") });
            let next = |label| word_fidelity_paragraph(&word_fidelity_run(label, ""))
                .replace("<w:pPr>", "<w:pPr><w:pageBreakBefore/>");
            let paragraphs = format!("{first}{}{}", next("SECOND"), next("THIRD"));
            let from = xml.find("<w:body>").unwrap() + "<w:body>".len();
            let to = xml.find("<w:sectPr").unwrap();
            xml.replace_range(from..to, &paragraphs);
        } else {
            let from = xml.find('>').unwrap() + 1;
            let to = xml.rfind("</w:ftr>").unwrap();
            xml.replace_range(from..to, &word_fidelity_paragraph(&if fields { field("9") } else { word_fidelity_run("3", "") }));
        }
        xml.into_bytes()
    });
    let input = make(true);
    let reference = make(false);
    let doc = wordcraft_docx::read(&input).unwrap();
    assert!(doc.body[0].as_para().unwrap().objects.iter().any(|o|
        matches!(o, wordcraft_doc::para::InlineObject::Field { instr, result, .. } if instr == "NUMPAGES" && result == "9")));
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    assert_eq!(layout.pages.len(), 3);
    let story_text = |page: &wordcraft_layout::Page, items: &[wordcraft_layout::Placed]| {
        let story = wordcraft_layout::Page {
            items: items.to_vec(), header: Vec::new(), footer: Vec::new(), ..page.clone()
        };
        wordcraft_layout::display::page_display(&doc, &story, &word_reader_display())
            .into_iter().filter_map(|draw| match draw {
                wordcraft_layout::display::Draw::Glyphs { text, .. } => Some(text),
                _ => None,
            }).collect::<String>()
    };
    assert_eq!(story_text(&layout.pages[0], &layout.pages[0].items), "3",
        "completed body layout must replace saved=9 and provisional=1 with final total=3");
    for index in 0..3 {
        assert_eq!(story_text(&layout.pages[index], &layout.pages[index].footer), "3",
            "every completed footer must use the actual total, not its saved result");
        let page_index = u32::try_from(index).expect("three-page fixture index fits u32");
        let actual = render(&input, 1, page_index, 1400, || false).unwrap();
        let expected = render(&reference, 1, page_index, 1400, || false).unwrap();
        assert_eq!(actual.pages, 3);
        let pixels = image::load_from_memory(&actual.data).unwrap().into_rgba8();
        assert_exact_pixels(pixels.as_raw(), image::load_from_memory(&expected.data).unwrap().into_rgba8().as_raw(),
            format_args!("stale body/footer results=9 must both settle to final total=3 and match explicit literal controls on page {index}"));
    }
}
