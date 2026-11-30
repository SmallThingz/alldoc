use super::*;
use wordcraft_layout::Placed;

fn paragraph(text: &str, extra: &str, height: u32) -> String {
    format!(r#"<w:p><w:pPr><w:spacing w:before="0" w:after="0" w:line="{}" w:lineRule="exact"/>{extra}</w:pPr><w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:sz w:val="24"/><w:color w:val="000000"/></w:rPr><w:t>{text}</w:t></w:r></w:p>"#, height * 20)
}

fn with_section(body: &str, section: &str) -> Vec<u8> {
    rewrite_parts(&word_fidelity_fixture(body), |name, data| {
        if name != "word/document.xml" { return data; }
        let mut xml = String::from_utf8(data).unwrap();
        let from = xml.rfind("<w:sectPr").unwrap();
        let to = xml[from..].find("</w:sectPr>").unwrap() + from + "</w:sectPr>".len();
        xml.replace_range(from..to, section);
        xml.into_bytes()
    })
}

fn shape_anchor(square: bool) -> String {
    // The moved-wrap witness explicitly authors the 9pt gap its 33pt oracle needs.
    shape_anchor_with_distance(square, square.then_some(114_300))
}

// None retains the original absent-distance XML for a separate default-policy witness.
fn shape_anchor_with_distance(square: bool, distance_emu: Option<u32>) -> String {
    let wrap = if square { "<wp:wrapSquare/>" } else { "<wp:wrapNone/>" };
    let distance = distance_emu.map(|emu| format!(r#" distL="{emu}" distR="{emu}""#)).unwrap_or_default();
    format!(r#"<w:r><w:drawing><wp:anchor xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"{distance}><wp:positionH relativeFrom="column"><wp:posOffset>0</wp:posOffset></wp:positionH><wp:positionV relativeFrom="paragraph"><wp:posOffset>0</wp:posOffset></wp:positionV><wp:extent cx="304800" cy="304800"/>{wrap}<a:graphic xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><a:graphicData uri="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"><wps:wsp xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"><wps:spPr><a:prstGeom prst="rect"/><a:solidFill><a:srgbClr val="D911BF"/></a:solidFill></wps:spPr></wps:wsp></a:graphicData></a:graphic></wp:anchor></w:drawing></w:r>"#)
}

fn anchor_fixture(mode: &str, square: bool) -> Vec<u8> {
    let height = match mode { "overflow" | "column" => 190, "keep" | "orphan" => 170, _ => 40 };
    let props = match mode { "break" => "<w:pageBreakBefore/>", "keep" => "<w:keepNext/>", _ => "" };
    let mut anchor = paragraph("Anchor", props, 20);
    let at = anchor.find("<w:r>").unwrap();
    anchor.insert_str(at, &shape_anchor(square));
    if mode == "orphan" { anchor = anchor.replace("</w:t>", "</w:t><w:br/><w:t>Second</w:t>"); }
    let body = format!("{}{}{}", paragraph("Before", "", height), anchor, paragraph("After", "", 40));
    let cols = if mode == "column" { r#"<w:cols w:num="2" w:space="200"/>"# } else { "" };
    with_section(&body, &format!(r#"<w:sectPr><w:pgSz w:w="6000" w:h="4800"/><w:pgMar w:top="400" w:bottom="400" w:left="400" w:right="400"/>{cols}</w:sectPr>"#))
}

fn body_origin(page: &wordcraft_layout::Page, block: u32) -> (f32, f32, f32) {
    page.items.iter().find_map(|item| match item {
        Placed::Lines { story: wordcraft_doc::StoryRef::Body, path, para, l0: 0, x, y, .. }
            if path.0 == [block] => Some((*x, *y, para.lines[0].left)),
        _ => None,
    }).expect("the anchor paragraph must actually be placed")
}

#[test]
fn docx_floating_anchor_tracks_unplaced_paragraph_page_and_column_moves() {
    for mode in ["stable", "break", "overflow", "keep", "orphan", "column"] {
        let input = anchor_fixture(mode, false);
        let doc = wordcraft_docx::read(&input).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        let page_index = if matches!(mode, "stable" | "column") { 0 } else { 1 };
        let page = &layout.pages[page_index];
        let (x, y, _) = body_origin(page, 1);
        let rect = page.items.iter().find_map(|item| match item { Placed::Shape { rect, .. } => Some(*rect), _ => None }).unwrap();
        assert!((rect.x - x).abs() < 0.001 && (rect.y - y).abs() < 0.001, "{mode}: anchor uses its destination origin");
        if mode == "stable" { assert!((y - 60.0).abs() < 0.01); }
        else { assert!((y - 20.0).abs() < 0.01); }
        if mode == "column" { assert!((x - 155.0).abs() < 0.01); }
        if page_index == 1 { assert!(!layout.pages[0].items.iter().any(|item| matches!(item, Placed::Shape { .. }))); }
        let rendered = render(&input, 1, page_index as u32, 1400, || false).unwrap();
        let pixels = image::load_from_memory(&rendered.data).unwrap().into_rgba8();
        let cx = ((rect.x + rect.w / 2.0) / page.w * rendered.width as f32) as u32;
        let cy = ((rect.y + rect.h / 2.0) / page.h * rendered.height as f32) as u32;
        assert_eq!(pixels.get_pixel(cx, cy).0, [217, 17, 191, 255], "{mode}: the moved shape paints at its real destination");
    }
}

#[test]
fn docx_moved_square_float_rebuilds_wrapping_and_preserves_list_numbers() {
    for mode in ["break", "overflow", "column"] {
        let input = anchor_fixture(mode, true);
        let doc = wordcraft_docx::read(&input).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        let page = &layout.pages[usize::from(mode != "column")];
        let (x, y, left) = body_origin(page, 1);
        let rect = page.items.iter().find_map(|item| match item { Placed::Shape { rect, .. } => Some(*rect), _ => None }).unwrap();
        assert_eq!((rect.x, rect.y), (x, y));
        assert!(left >= 33.0, "text must reserve the moved square and its wrap distance");
        let selected = selection::word(&doc, page, &mut || Ok(())).unwrap();
        let words = selected_words(&selected);
        let bounds = selected.boxes[words.iter().position(|w| w == "Anchor").unwrap()].bounds;
        assert!(bounds[0] * page.w >= rect.x + rect.w + 8.9);
    }
    let mut doc = wordcraft_docx::read(&anchor_fixture("keep", true)).unwrap();
    let list = std::sync::Arc::make_mut(&mut doc.numbering).add_list(wordcraft_doc::ListKind::Numbered);
    // A nonempty formatting range ending at the next paragraph's start excludes
    // that paragraph. Apply to each caret so both intended list items participate.
    for block in 1..=2 {
        let at = wordcraft_doc::Pos::body(block, 0);
        doc.format_paragraphs(&at, &at, &|p| {
            p.numbering = Some(wordcraft_doc::props::NumRef { num: list, level: 0 });
        }).unwrap();
    }
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    let labels: Vec<_> = layout.pages.iter().flat_map(|p| &p.items).filter_map(|item| match item {
        Placed::Lines { para, l0: 0, .. } => para.label.as_ref().map(|l| l.text.as_str()), _ => None,
    }).collect();
    assert_eq!(labels, ["1.", "2."], "reflow reuses the assigned list label");

    // Distinct ordinary floats must retain a stable exclusion order for the
    // following paragraph's warm cache key, independently of map hash seeds.
    let input = rewrite_parts(&anchor_fixture("stable", true), |name, data| {
        if name != "word/document.xml" { return data; }
        let xml = String::from_utf8(data).unwrap();
        let anchor = shape_anchor(true);
        let floats: String = (0..12).map(|i| anchor.replace(
            "<wp:positionH relativeFrom=\"column\"><wp:posOffset>0",
            &format!("<wp:positionH relativeFrom=\"column\"><wp:posOffset>{}", i * 12700))).collect();
        assert!(xml.contains(&anchor));
        xml.replace(&anchor, &floats).into_bytes()
    });
    let doc = wordcraft_docx::read(&input).unwrap();
    assert_eq!(doc.body[1].as_para().unwrap().objects.len(), 12);
    let mut cache = wordcraft_layout::LayoutCache::new();
    wordcraft_layout::layout(&doc, &mut cache, &Default::default());
    let misses = cache.misses;
    for _ in 0..3 {
        wordcraft_layout::layout(&doc, &mut cache, &Default::default());
        assert_eq!(cache.misses, misses, "stable floating exclusions retain warm paragraph layouts");
    }
}

fn header_fixture(inherited: bool) -> Vec<u8> {
    let setup = r#"<w:pgSz w:w="6000" w:h="8000"/><w:pgMar w:top="1200" w:bottom="400" w:left="400" w:right="400" w:header="200"/>"#;
    let references = r#"<w:headerReference w:type="default" r:id="rIdII02Default"/><w:headerReference w:type="even" r:id="rIdII02Even"/><w:headerReference w:type="first" r:id="rIdII02First"/>"#;
    let body = if inherited {
        format!("{}{}", paragraph("Previous", &format!("<w:sectPr>{setup}{references}</w:sectPr>"), 20), paragraph("Next", "", 20))
    } else {
        [paragraph("First", "", 20), paragraph("Odd", "<w:pageBreakBefore/>", 20), paragraph("Even", "<w:pageBreakBefore/>", 20)].join("")
    };
    let section = if inherited { format!("<w:sectPr>{setup}</w:sectPr>") }
        else { format!(r#"<w:sectPr>{setup}{references}<w:titlePg/><w:pgNumType w:start="2"/></w:sectPr>"#) };
    let base = rewrite_parts(&with_section(&body, &section), |name, data| {
        if name == "word/_rels/document.xml.rels" {
            let extra: String = ["Default", "Even", "First"].iter().map(|kind| format!(r#"<Relationship Id="rIdII02{kind}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="II02{kind}.xml"/>"#)).collect();
            String::from_utf8(data).unwrap().replace("</Relationships>", &format!("{extra}</Relationships>")).into_bytes()
        } else if name == "[Content_Types].xml" {
            let extra: String = ["Default", "Even", "First"].iter().map(|kind| format!(r#"<Override PartName="/word/II02{kind}.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml"/>"#)).collect();
            String::from_utf8(data).unwrap().replace("</Types>", &format!("{extra}</Types>")).into_bytes()
        } else if name == "word/settings.xml" {
            String::from_utf8(data).unwrap().replace("</w:settings>", "<w:evenAndOddHeaders/></w:settings>").into_bytes()
        } else { data }
    });
    let story = |count: usize| format!(r#"<w:hdr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">{}</w:hdr>"#,
        (0..count).map(|i| paragraph(&format!("Header{i}"), "", 20)).collect::<String>());
    let default = story(if inherited { 6 } else { 1 });
    let even = story(6); let first = story(3);
    with_extra_parts(&base, &[("word/II02Default.xml", default.as_bytes()), ("word/II02Even.xml", even.as_bytes()), ("word/II02First.xml", first.as_bytes())])
}

#[test]
fn docx_inherited_tall_header_reserves_space_before_body_and_selection() {
    let input = header_fixture(true);
    let doc = wordcraft_docx::read(&input).unwrap();
    assert!(doc.last_section.headers.default.is_none(), "the second section must use inheritance");
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    assert_eq!(layout.pages.len(), 2);
    // ECMA-376-1 §17.6.11 pgMar/top: max(top margin, header text extent).
    // This zero-spacing fixture has 10pt header offset + six 20pt lines = 130pt;
    // the standard specifies no additional implicit 6pt header/body gap.
    for page in &layout.pages { assert!((page.body.y - 130.0).abs() < 0.01); }
    assert!(layout.pages[1].header_story.is_some());
    let rendered = render(&input, 1, 1, 1400, || false).unwrap();
    let selected = rendered.page_text.as_ref().unwrap();
    let words = selected_words(selected);
    let body = &selected.boxes[words.iter().position(|w| w == "Next").unwrap()];
    let header = &selected.boxes[words.iter().position(|w| w == "Header5").unwrap()];
    // Selection receipts cover full line boxes. With the standard's zero implicit
    // gap their edges may touch; positive-area overlap remains forbidden exactly.
    assert!(body.bounds[1] >= header.bounds[3], "inherited header and body selection boxes do not overlap");

    // Header size probes are not document-order list consumption. Share one
    // list across all header stories and body paragraphs to expose replay.
    let mut numbered = doc.clone();
    let list = std::sync::Arc::make_mut(&mut numbered.numbering).add_list(wordcraft_doc::ListKind::Numbered);
    let apply = |p: &mut wordcraft_doc::props::ParaProps| {
        p.numbering = Some(wordcraft_doc::props::NumRef { num: list, level: 0 });
    };
    let parts: Vec<_> = numbered.parts.iter().filter(|(_, part)| part.kind == wordcraft_doc::PartKind::Header)
        .map(|(id, part)| (*id, part.blocks.len() - 1)).collect();
    for (id, last) in parts {
        let pos = |block| wordcraft_doc::Pos { story: wordcraft_doc::StoryRef::Part(id), path: wordcraft_doc::Path::top(block), off: 0 };
        for block in 0..=last {
            let at = pos(block);
            numbered.format_paragraphs(&at, &at, &apply).unwrap();
        }
    }
    for block in 0..=1 {
        let at = wordcraft_doc::Pos::body(block, 0);
        numbered.format_paragraphs(&at, &at, &apply).unwrap();
    }
    let layout = wordcraft_layout::layout(&numbered, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    let body_labels: Vec<_> = layout.pages.iter().flat_map(|p| &p.items).filter_map(|item| match item {
        Placed::Lines { story: wordcraft_doc::StoryRef::Body, para, l0: 0, .. } => para.label.as_ref().map(|l| l.text.as_str()),
        _ => None,
    }).collect();
    assert_eq!(body_labels, ["1.", "2."], "header measurement leaves body numbering untouched");
}

#[test]
fn docx_header_reservation_matches_title_even_and_restarted_page_numbers() {
    let input = header_fixture(false);
    let doc = wordcraft_docx::read(&input).unwrap();
    assert!(doc.settings.even_odd_headers);
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    assert_eq!(layout.pages.len(), 3);
    for (page, (number, top, header)) in layout.pages.iter().zip([
        // ECMA-376-1 §17.6.11: three/six header lines extend past the 60pt
        // top margin to 10+3*20=70pt and 10+6*20=130pt; one line stays at60pt.
        (2, 70.0, doc.last_section.headers.first), (3, 60.0, doc.last_section.headers.default),
        (4, 130.0, doc.last_section.headers.even),
    ]) {
        assert_eq!(page.number, number);
        assert_eq!(page.header_story, header);
        assert!((page.body.y - top).abs() < 0.01, "the selected header alone sets body top");
    }
}

fn tab_fixture(value: &str, align: &str, ending: &str) -> Vec<u8> {
    let suffix = match ending { "tab" => "<w:tab/><w:t>X</w:t>", "line" => "<w:br/><w:t>X</w:t>", _ => "" };
    word_fidelity_fixture(&format!(r#"<w:p><w:pPr><w:spacing w:before="0" w:after="0"/><w:tabs><w:tab w:val="{align}" w:pos="4000"/></w:tabs></w:pPr><w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:sz w:val="24"/></w:rPr><w:tab/><w:t>{value}</w:t>{suffix}</w:r></w:p>"#))
}

#[test]
fn docx_decimal_tabs_finalize_at_separator_for_paragraph_line_and_next_tab() {
    for ending in ["paragraph", "line", "tab"] {
        for value in ["1.2", "123.456", "1,2", "123,456"] {
            let input = tab_fixture(value, "decimal", ending);
            let doc = wordcraft_docx::read(&input).unwrap();
            assert_eq!(doc.body[0].as_para().unwrap().props.tabs.as_ref().unwrap()[0].align, wordcraft_doc::props::TabAlign::Decimal);
            let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
            let page = &layout.pages[0];
            let (para, x) = page.items.iter().find_map(|item| match item {
                Placed::Lines { para, x, .. } => Some((para, *x)), _ => None,
            }).unwrap();
            let offset = 1 + value.find(['.', ',']).unwrap();
            assert!((para.x_of(0, offset).unwrap() - 200.0).abs() < 0.01, "{value} / {ending}: separator reaches the authored stop");
            let selected = selection::word(&doc, page, &mut || Ok(())).unwrap();
            assert!(selected.text.contains(value));
            let words = selected_words(&selected);
            let bounds = selected.boxes[words.iter().position(|w| w == value).unwrap()].bounds;
            assert!((bounds[0] * page.w - (x + para.x_of(0, 1).unwrap())).abs() < 0.01);
        }
    }
}

#[test]
fn docx_decimal_without_separator_keeps_right_fallback_and_center_control() {
    for (align, end) in [("decimal", 200.0), ("right", 200.0)] {
        let doc = wordcraft_docx::read(&tab_fixture("123", align, "paragraph")).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        let para = layout.pages[0].items.iter().find_map(|item| match item { Placed::Lines { para, .. } => Some(para), _ => None }).unwrap();
        assert!((para.x_of(0, 4).unwrap() - end).abs() < 0.01);
    }
    let doc = wordcraft_docx::read(&tab_fixture("123", "center", "paragraph")).unwrap();
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    let para = layout.pages[0].items.iter().find_map(|item| match item { Placed::Lines { para, .. } => Some(para), _ => None }).unwrap();
    assert!(((para.x_of(0, 1).unwrap() + para.x_of(0, 4).unwrap()) / 2.0 - 200.0).abs() < 0.01);
}

#[test]
fn docx_repeated_numbered_headers_and_footers_keep_story_local_labels() {
    fn labels(items: &[Placed]) -> Vec<String> {
        items.iter().filter_map(|item| match item {
            Placed::Lines { para, l0: 0, .. } => para.label.as_ref().map(|label| label.text.clone()),
            _ => None,
        }).collect()
    }
    for inherited in [true, false] {
        let mut authored = wordcraft_docx::read(&header_fixture(inherited)).unwrap();
        if inherited { authored.settings.even_odd_headers = false; }
        let num = std::sync::Arc::make_mut(&mut authored.numbering).add_list(wordcraft_doc::ListKind::Numbered);
        let apply = |p: &mut wordcraft_doc::props::ParaProps| {
            p.numbering = Some(wordcraft_doc::props::NumRef { num, level: 0 });
        };
        let last = authored.body.len() - 1;
        for block in 0..=last {
            let at = wordcraft_doc::Pos::body(block, 0);
            authored.format_paragraphs(&at, &at, &apply).unwrap();
        }
        let parts: Vec<_> = authored.parts.iter().filter(|(_, p)| p.kind == wordcraft_doc::PartKind::Header)
            .map(|(id, p)| (*id, p.blocks.len() - 1)).collect();
        for (id, last) in parts {
            let pos = |block| wordcraft_doc::Pos { story: wordcraft_doc::StoryRef::Part(id), path: wordcraft_doc::Path::top(block), off: 0 };
            for block in 0..=last {
                let at = pos(block);
                authored.format_paragraphs(&at, &at, &apply).unwrap();
            }
        }
        let footer: Vec<_> = (0..2).map(|i| {
            let mut p = wordcraft_doc::Paragraph::with_text(&format!("Footer{i}"), wordcraft_doc::props::CharProps {
                font: Some("Source Sans 3".into()), size: Some(12.0), ..Default::default()
            });
            apply(&mut p.props);
            p.props.space_before = Some(0.0);
            p.props.space_after = Some(0.0);
            wordcraft_doc::para_block(p)
        }).collect();
        let footer = authored.add_part(wordcraft_doc::PartKind::Footer, footer);
        let footers = wordcraft_doc::section::HeaderSet { default: Some(footer), first: Some(footer), even: Some(footer) };
        if inherited {
            authored.para_mut(wordcraft_doc::StoryRef::Body, &wordcraft_doc::Path::top(0)).unwrap()
                .section.as_mut().unwrap().footers = footers;
            assert_eq!(authored.last_section.footers, Default::default());
        } else { authored.last_section.footers = footers; }

        // Re-import a real package so the same numbered parts reach the production reader.
        let input = wordcraft_docx::write(&authored).unwrap();
        let doc = wordcraft_docx::read(&input).unwrap();
        let mut cache = wordcraft_layout::LayoutCache::new();
        for _ in 0..2 {
            let layout = wordcraft_layout::layout(&doc, &mut cache, &Default::default());
            let expected_counts: &[usize] = if inherited { &[6, 6] } else { &[3, 1, 6] };
            assert_eq!(layout.pages.len(), expected_counts.len());
            let body_labels: Vec<_> = layout.pages.iter().flat_map(|p| labels(&p.items)).collect();
            let body_expected: Vec<_> = (1..=expected_counts.len()).map(|n| format!("{n}.")).collect();
            assert_eq!(body_labels, body_expected, "body numbering continues across sections");
            for (page, count) in layout.pages.iter().zip(expected_counts) {
                let expected: Vec<_> = (1..=*count).map(|n| format!("{n}.")).collect();
                assert_eq!(labels(&page.header), expected, "repeating a header must not consume its list again");
                assert_eq!(labels(&page.footer), ["1.", "2."], "footer numbering is independent of header and body");
                let selected = selection::word(&doc, page, &mut || Ok(())).unwrap();
                assert!(selected.text.contains("1. Header0"), "Copy uses the header's displayed label");
                assert!(selected.text.contains("1. Footer0") && selected.text.contains("2. Footer1"));
            }
        }
    }
}


#[test]
fn docx_reader_preserves_authored_trailing_paragraphs_without_editor_padding() {
    let table = format!(r#"<w:tbl><w:tblPr/><w:tblGrid><w:gridCol w:w="4000"/></w:tblGrid><w:tr><w:trPr><w:trHeight w:val="2800" w:hRule="atLeast"/></w:trPr><w:tc><w:tcPr/>{}</w:tc></w:tr></w:tbl>"#, paragraph("Cell", "", 20));
    let section = r#"<w:sectPr><w:pgSz w:w="6000" w:h="3200"/><w:pgMar w:top="200" w:bottom="200" w:left="200" w:right="200"/></w:sectPr>"#;
    for (suffix, blocks) in [("", 1), ("<w:p/>", 2)] {
        let input = with_section(&format!("{table}{suffix}"), section);
        let editor = wordcraft_docx::read(&input).unwrap();
        assert_eq!(editor.body.len(), 2, "the editor retains its caret paragraph");
        assert!(editor.body.last().unwrap().as_para().is_some());
        let reader = wordcraft_docx::read_for_viewing(&input).unwrap();
        assert_eq!(reader.body.len(), blocks, "only the synthesized suffix is absent");
        let layout = wordcraft_layout::layout(&reader, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        assert_eq!(layout.pages.len(), blocks, "an authored trailing paragraph still gets its page");
    }
    let empty = wordcraft_docx::read_for_viewing(&with_section("", section)).unwrap();
    assert_eq!(empty.body.len(), 1, "a genuinely empty document remains normalized");
    assert!(empty.body[0].as_para().is_some_and(|p| p.text.is_empty()));
}

#[test]
fn docx_repeated_table_headers_do_not_retry_unfittable_rows() {
    let row = |content: &str, header: bool, cant_split: bool| format!(
        "<w:tr><w:trPr>{}{}</w:trPr><w:tc><w:tcPr/>{content}</w:tc></w:tr>",
        if header { "<w:tblHeader/>" } else { "" },
        if cant_split { "<w:cantSplit/>" } else { "" });
    let section = |columns: bool| format!(r#"<w:sectPr><w:pgSz w:w="6000" w:h="4800"/><w:pgMar w:top="400" w:bottom="400" w:left="400" w:right="400"/>{}</w:sectPr>"#,
        if columns { r#"<w:cols w:num="2" w:space="200"/>"# } else { "" });
    // Body height is 200 pt; the repeated header takes 30 pt. The 190 pt
    // first line cannot fit below it, even after moving to an empty column.
    for (before, columns, cant_split, expected_pages) in [
        (0, false, true, 1), (180, false, true, 2), (180, true, true, 1),
        (0, false, false, 1), (180, false, false, 2),
    ] {
        let prefix = if before == 0 { String::new() } else { paragraph("Before", "", before) };
        let table = format!("<w:tbl><w:tblPr/><w:tblGrid><w:gridCol w:w=\"2400\"/></w:tblGrid>{}{}</w:tbl>",
            row(&paragraph("Header", "", 30), true, false),
            row(&paragraph("Tall", "", 190), false, cant_split));
        let input = with_section(&format!("{prefix}{table}"), &section(columns));
        let doc = wordcraft_docx::read_for_viewing(&input).unwrap();
        let mut cache = wordcraft_layout::LayoutCache::new();
        for _ in 0..2 {
            let layout = wordcraft_layout::layout(&doc, &mut cache, &Default::default());
            assert_eq!(layout.pages.len(), expected_pages, "unfittable row must not manufacture header-only pages");
            let page = layout.pages.last().unwrap();
            let text = selection::word(&doc, page, &mut || Ok(())).unwrap();
            assert!(text.text.contains("Header") && text.text.contains("Tall"));
            let tall = page.items.iter().filter_map(|item| match item {
                Placed::Lines { story, path, x, y, .. } if doc.para(*story, path).is_some_and(|p| p.text == "Tall") => Some((*x, *y)),
                _ => None,
            }).collect::<Vec<_>>();
            assert_eq!(tall.len(), 1, "the entire unsplittable first line is placed once");
            assert!((tall[0].1 - 50.0).abs() < 0.01, "row remains below its header");
            if columns { assert!(tall[0].0 > 150.0, "table moves into the next column"); }
        }
    }
    // A real split must progress normally, including when its next line cannot
    // fit on the continuation. Ordinary fitting rows must still move as needed.
    for (before, heights, cant_split, expected_pages) in [
        (0, vec![100, 190], false, 2),
        (0, vec![100, 100, 100], false, 3),
        (100, vec![100], true, 2),
    ] {
        let prefix = if before == 0 { String::new() } else { paragraph("Before", "", before) };
        let content: String = heights.iter().enumerate().map(|(i, height)| paragraph(&format!("Item{i}"), "", *height)).collect();
        let table = format!("<w:tbl><w:tblPr/><w:tblGrid><w:gridCol w:w=\"2400\"/></w:tblGrid>{}{}</w:tbl>",
            row(&paragraph("Header", "", 30), true, false), row(&content, false, cant_split));
        let input = with_section(&format!("{prefix}{table}"), &section(false));
        let doc = wordcraft_docx::read_for_viewing(&input).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        assert_eq!(layout.pages.len(), expected_pages);
        let texts: Vec<_> = layout.pages.iter().map(|page| selection::word(&doc, page, &mut || Ok(())).unwrap().text).collect();
        // ECMA-376 Part 1 §17.4.49 repeats the header on pages displaying
        // the table. A fitting cantSplit first row moves with its header;
        // the preceding paragraph must not acquire an orphan table header.
        for (page_index, (page, text)) in layout.pages.iter().zip(&texts).enumerate() {
            let has_table = page.items.iter().any(|item| matches!(item, Placed::Cell { .. }));
            let prefix_only = before == 100 && cant_split && page_index == 0;
            assert_eq!(has_table, !prefix_only,
                "before={before}, heights={heights:?}, cantSplit={cant_split}, page={page_index}: table placement");
            if has_table {
                assert!(text.contains("Header") && text.contains("Item"),
                    "before={before}, heights={heights:?}, cantSplit={cant_split}, page={page_index}: complete table header and body");
            } else {
                assert_eq!(text.trim(), "Before", "the first page contains only the authored prefix");
            }
        }
        if before == 100 && cant_split {
            assert!(!texts[0].contains("Header") && !texts[0].contains("Item0"));
            assert!(texts[1].contains("Header") && texts[1].contains("Item0"));
            assert!(!texts[1].contains("Before"), "the prefix must not move with the table");
        }
        let copied = texts.join("\n");
        for i in 0..heights.len() { assert_eq!(copied.matches(&format!("Item{i}")).count(), 1); }
    }
}

#[test]
fn docx_vertical_merge_crossing_pages_preserves_visible_selectable_text() {
    let words = ["First", "Second", "Third", "Fourth", "Tail"];
    let content: String = words.iter().map(|word| paragraph(word, "", 40)).collect();
    let body = format!(r#"<w:tbl><w:tblPr/><w:tblGrid><w:gridCol w:w="4000"/></w:tblGrid><w:tr><w:trPr><w:trHeight w:val="2200" w:hRule="atLeast"/></w:trPr><w:tc><w:tcPr><w:vMerge w:val="restart"/></w:tcPr>{content}</w:tc></w:tr><w:tr><w:trPr><w:trHeight w:val="2200" w:hRule="atLeast"/></w:trPr><w:tc><w:tcPr><w:vMerge/></w:tcPr><w:p/></w:tc></w:tr></w:tbl>"#);
    let bytes = with_section(&body, r#"<w:sectPr><w:pgSz w:w="6000" w:h="3200"/><w:pgMar w:top="200" w:bottom="200" w:left="200" w:right="200"/></w:sectPr>"#);
    let doc = wordcraft_docx::read(&bytes).unwrap();
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    assert!(layout.pages.len() > 1, "The 220pt merged region must cross a 140pt body");
    let pages: Vec<_> = layout.pages.iter().map(|page| crate::selection::word(&doc, page, &mut || Ok(())).unwrap()).collect();
    let copied = pages.iter().map(|page| page.text.as_str()).collect::<Vec<_>>().join("\n");
    for word in words { assert_eq!(copied.matches(word).count(), 1, "{word} must remain selectable exactly once"); }
    for page in &layout.pages {
        for item in &page.items {
            if let Placed::Lines { para, l0, l1, y, .. } = item {
                let base = para.lines[*l0].top;
                for line in &para.lines[*l0..*l1] {
                    assert!(y + line.top - base >= 10.0 - 0.01);
                    assert!(y + line.top - base + line.height <= page.h - 10.0 + 0.01,
                        "Merged cell lines must be paginated, not clipped outside the body");
                }
            }
        }
    }
}

#[test]
fn docx_vertical_merge_pagination_keeps_headers_cells_alignment_and_row_controls() {
    for mode in ["paired", "bottom", "header", "header-crossing", "cant-split"] {
        let words: &[&str] = if mode == "bottom" { &["MergedTail"] }
            else { &["MergedA", "MergedB", "MergedC", "MergedD", "MergedTail"] };
        let content: String = words.iter().map(|word| paragraph(word, "", 40)).collect();
        let prefix = if mode == "header" || mode == "header-crossing" {
            format!(r#"<w:tr><w:trPr><w:tblHeader/></w:trPr><w:tc><w:tcPr/><w:p><w:pPr><w:spacing w:line="400" w:lineRule="exact"/></w:pPr><w:r><w:t>RepeatedHeader</w:t></w:r></w:p></w:tc></w:tr>"#)
        } else { String::new() };
        let header = if mode == "header-crossing" { "<w:tblHeader/>" } else { "" };
        let valign = if mode == "bottom" { r#"<w:vAlign w:val="bottom"/>"# } else { "" };
        let paired = mode == "paired" || mode == "cant-split";
        let side = |text: &str, color: &str| if paired {
            format!(r#"<w:tc><w:tcPr><w:shd w:fill="{color}"/></w:tcPr>{}</w:tc>"#, paragraph(text, "", 40))
        } else { String::new() };
        let cant_split = if mode == "cant-split" { "<w:cantSplit/>" } else { "" };
        let grid = if paired { r#"<w:gridCol w:w="2000"/><w:gridCol w:w="2000"/>"# }
            else { r#"<w:gridCol w:w="4000"/>"# };
        let borders = if paired { r#"<w:tblBorders><w:top w:val="single" w:sz="8"/><w:bottom w:val="single" w:sz="8"/><w:left w:val="single" w:sz="8"/><w:right w:val="single" w:sz="8"/><w:insideH w:val="single" w:sz="8"/><w:insideV w:val="single" w:sz="8"/></w:tblBorders>"# } else { "" };
        let body = format!(r#"<w:tbl><w:tblPr>{borders}</w:tblPr><w:tblGrid>{grid}</w:tblGrid>{prefix}<w:tr><w:trPr><w:trHeight w:val="2200" w:hRule="atLeast"/>{header}</w:trPr><w:tc><w:tcPr><w:vMerge w:val="restart"/>{valign}<w:shd w:fill="FFFFCC"/></w:tcPr>{content}</w:tc>{}</w:tr><w:tr><w:trPr><w:trHeight w:val="2200" w:hRule="atLeast"/>{cant_split}</w:trPr><w:tc><w:tcPr><w:vMerge/></w:tcPr><w:p/></w:tc>{}</w:tr></w:tbl>"#, side("SideFirst", "CCEEFF"), side("SideLast", "FFCCCC"));
        let bytes = with_section(&body, r#"<w:sectPr><w:pgSz w:w="6000" w:h="3200"/><w:pgMar w:top="200" w:bottom="200" w:left="200" w:right="200"/></w:sectPr>"#);
        let doc = wordcraft_docx::read(&bytes).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        assert!(layout.pages.len() >= 2 && layout.pages.len() < 8, "{mode}: bounded progress");
        let pages: Vec<_> = layout.pages.iter().map(|page| crate::selection::word(&doc, page, &mut || Ok(())).unwrap()).collect();
        let copied = pages.iter().map(|page| page.text.as_str()).collect::<Vec<_>>().join("\n");
        for word in words { assert_eq!(copied.matches(word).count(), 1, "{mode}: {word} must remain selectable exactly once"); }
        if paired {
            for word in ["SideFirst", "SideLast"] { assert_eq!(copied.matches(word).count(), 1, "{mode}: {word}"); }
        }
        if !prefix.is_empty() {
            assert_eq!(copied.matches("RepeatedHeader").count(), layout.pages.len(), "{mode}: repeat complete headers only");
        }
        for (page_index, page) in layout.pages.iter().enumerate() {
            for item in &page.items {
                match item {
                    Placed::Lines { para, l0, l1, y, .. } => {
                        let base = para.lines[*l0].top;
                        for line in &para.lines[*l0..*l1] {
                            assert!(y + line.top - base >= 10.0 - 0.01, "{mode}");
                            assert!(y + line.top - base + line.height <= page.h - 10.0 + 0.01, "{mode}: clipped text");
                        }
                    }
                    Placed::Fill { rect, .. } if rect.h > 0.0 => {
                        assert!(rect.y >= 10.0 - 0.01 && rect.bottom() <= page.h - 10.0 + 0.01,
                            "{mode}: page={page_index}, fill=({}, {}, {}, {}), body_y=10..{}: clipped/shifted fill",
                            rect.x, rect.y, rect.w, rect.h, page.h - 10.0);
                    }
                    _ => {}
                }
            }
        }
        if mode == "cant-split" {
            // The first companion cell retains a suffix after the merged line
            // moves before the cut. Its own side/bottom borders must follow it.
            for page in &layout.pages {
                for item in &page.items {
                    let Placed::Cell { row: 0, cell: 1, rect, .. } = item else { continue };
                    if rect.h <= 0.01 { continue; }
                    for x in [rect.x, rect.right()] {
                        assert!(page.items.iter().any(|item| matches!(item,
                            Placed::Rule { x0, y0, x1, y1, .. } if (x0 - x).abs() < 0.01 && (x1 - x).abs() < 0.01
                                && *y0 <= rect.y + 0.01 && *y1 >= rect.bottom() - 0.01)), "continued cell side border");
                    }
                    assert!(page.items.iter().any(|item| matches!(item,
                        Placed::Rule { x0, y0, x1, y1, .. } if (y0 - rect.bottom()).abs() < 0.01 && (y1 - rect.bottom()).abs() < 0.01
                            && *x0 <= rect.x + 0.01 && *x1 >= rect.right() - 0.01)), "continued cell bottom border");
                }
            }
            let containing = layout.pages.iter().filter(|page| page.items.iter().any(|item|
                matches!(item, Placed::Cell { row: 1, rect, .. } if rect.h > 0.01))).count();
            assert_eq!(containing, 1, "an ordinary cantSplit continuation row stays on one page");
        }
    }
}

#[test]
fn docx_connected_merge_preserves_rows_past_old_retry_count_and_rejects_page_limit() {
    let fixture = |count: usize| {
        let rows: String = (0..count).map(|row| {
            let merge = if row == 0 { r#"<w:vMerge w:val="restart"/>"# } else { "<w:vMerge/>" };
            let text = if row + 1 == count { "LastRow".to_owned() } else { format!("Row{row}") };
            format!(r#"<w:tr><w:trPr><w:trHeight w:val="2800" w:hRule="atLeast"/></w:trPr><w:tc><w:tcPr>{merge}<w:shd w:fill="FFFFCC"/></w:tcPr><w:p/></w:tc><w:tc><w:tcPr><w:shd w:fill="CCEEFF"/></w:tcPr>{}</w:tc></w:tr>"#, paragraph(&text, "", 20))
        }).collect();
        let body = format!(r#"<w:tbl><w:tblPr/><w:tblGrid><w:gridCol w:w="2000"/><w:gridCol w:w="2000"/></w:tblGrid>{rows}</w:tbl>"#);
        with_section(&body, r#"<w:sectPr><w:pgSz w:w="6000" w:h="3200"/><w:pgMar w:top="200" w:bottom="200" w:left="200" w:right="200"/></w:sectPr>"#)
    };
    let (last, pages) = crate::page_text(&fixture(1002), 1, 1001, || false).unwrap();
    assert_eq!(pages, 1002);
    assert!(last.complete && last.text.contains("LastRow"), "the old per-region retry cap must not clip the final companion row");
    {
        let doc = wordcraft_docx::read_for_viewing(&fixture(1002)).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        assert_eq!(layout.pages.len(), 1002);
        let (mut cell_count, mut fill_count) = (0usize, 0usize);
        for (page_index, page) in layout.pages.iter().enumerate() {
            let (mut page_cells, mut page_fills) = (0usize, 0usize);
            for item in &page.items {
                let rect = match item {
                    Placed::Cell { rect, row, cell, .. } => {
                        assert_eq!(*row, page_index, "only the current row has a cell area on this page");
                        assert!(*cell < 2);
                        page_cells += 1;
                        rect
                    }
                    Placed::Fill { rect, .. } => { page_fills += 1; rect }
                    _ => continue,
                };
                assert!(rect.w > 0.0 && rect.h > 0.0, "empty fragments must not enter the retained layout");
                assert!((rect.y - 10.0).abs() < 0.01 && (rect.bottom() - (page.h - 10.0)).abs() < 0.01,
                    "each retained cell/fill must cover its one 140pt row fragment");
            }
            assert_eq!((page_cells, page_fills), (2, 2), "one merged cell and one companion per page");
            cell_count += page_cells;
            fill_count += page_fills;
        }
        assert_eq!((cell_count, fill_count), (2004, 2004), "retained fragments grow with rows, not rows times pages");
    }
    let error = crate::page_text(&fixture(crate::MAX_PAGES + 2), 1, 0, || false).unwrap_err();
    assert!(error.contains("page limit"), "over-limit connected regions must fail before returning truncated selection: {error}");
}


#[test]
fn docx_repeated_table_row_moves_from_tall_first_header_to_roomier_default_page() {
    // Existing header fixture: 400pt page, 20pt bottom margin, 60pt top margin,
    // 10pt header offset, first page number2. Page3 therefore uses default, not even.
    let table = format!(
        "<w:tbl><w:tblPr/><w:tblGrid><w:gridCol w:w=\"2400\"/></w:tblGrid><w:tr><w:trPr><w:tblHeader/></w:trPr><w:tc><w:tcPr/>{}</w:tc></w:tr><w:tr><w:trPr><w:cantSplit/></w:trPr><w:tc><w:tcPr/>{}</w:tc></w:tr></w:tbl>",
        paragraph("TableHeader", "", 30), paragraph("MovedTall", "", 260));
    let input = rewrite_parts(&header_fixture(false), |name, data| {
        if name == "word/II02First.xml" {
            return format!(r#"<w:hdr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">{}</w:hdr>"#,
                (0..6).map(|i| paragraph(&format!("FirstHeader{i}"), "", 20)).collect::<String>()).into_bytes();
        }
        if name != "word/document.xml" { return data; }
        let mut xml = String::from_utf8(data).unwrap();
        let start = xml.find("<w:body>").unwrap() + "<w:body>".len();
        let end = xml.rfind("<w:sectPr").unwrap();
        xml.replace_range(start..end, &table);
        xml.into_bytes()
    });
    let doc = wordcraft_docx::read_for_viewing(&input).unwrap();
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    assert_eq!(layout.pages.len(), 2, "a roomier default page must receive the unsplittable row");
    let first = &layout.pages[0];
    let next = &layout.pages[1];
    assert_eq!((first.number, next.number), (2, 3));
    assert_eq!(first.header_story, doc.last_section.headers.first);
    assert_eq!(next.header_story, doc.last_section.headers.default);
    assert!((first.body.y - 130.0).abs() < 0.01 && (next.body.y - 60.0).abs() < 0.01,
        "actual first/default header reservations must differ");
    // Fresh space under the table header is220pt on the first page,290pt on the next.
    let rows = |page: &wordcraft_layout::Page| page.items.iter().filter_map(|item| match item {
        Placed::Cell { row, cell: 0, .. } => Some(*row), _ => None,
    }).collect::<Vec<_>>();
    assert_eq!(rows(first), vec![0]);
    assert_eq!(rows(next), vec![0, 1]);
    let document = &doc;
    let moved = layout.pages.iter().enumerate().flat_map(|(index, page)| page.items.iter().filter_map(move |item| match item {
        Placed::Lines { story, path, y, .. } if document.para(*story, path).is_some_and(|p| p.text == "MovedTall") => Some((index, *y)),
        _ => None,
    })).collect::<Vec<_>>();
    assert_eq!(moved.len(), 1, "the complete first line is placed once");
    assert_eq!(moved[0].0, 1);
    assert!((moved[0].1 - 90.0).abs() < 0.01, "the moved line starts below the repeated table header");
    let first_text = selection::word(&doc, first, &mut || Ok(())).unwrap().text;
    let next_text = selection::word(&doc, next, &mut || Ok(())).unwrap().text;
    assert!(!first_text.contains("MovedTall"));
    assert!(next_text.contains("TableHeader") && next_text.contains("MovedTall"));
}


#[test]
fn docx_authored_hyphenation_uses_run_languages_without_proofing() {
    // Fixed language witnesses: ty-pog-ra-phy, Sil-ben-tren-nung, kon-sty-tu-cja,
    // com-pu-ta-dor and fi-ne-stra. Expected offsets never come from the hyphenator.
    let cases: [(&str, &str, &[usize]); 5] = [
        ("en-US", "typography", &[2, 5, 7]),
        ("de-DE", "Silbentrennung", &[3, 6, 10]),
        ("pl-PL", "konstytucja", &[3, 6, 8]),
        ("pt-PT", "computador", &[3, 5, 7]),
        ("it-IT", "finestra", &[2, 4]),
    ];
    let mut text = String::new();
    let mut runs = String::new();
    let mut expected = Vec::new();
    for (lang, word, breaks) in cases {
        if !text.is_empty() {
            text.push(' ');
            runs.push_str(&word_fidelity_run(" ", ""));
        }
        let start = text.len();
        expected.extend(breaks.iter().map(|offset| start + offset));
        text.push_str(word);
        runs.push_str(&word_fidelity_run(word, &format!(r#"<w:lang w:val="{lang}"/>"#)));
    }
    let body = word_fidelity_paragraph(&runs.replace("<w:t>", r#"<w:t xml:space="preserve">"#));
    let base = word_fidelity_fixture(&body);
    for (label, auto, options) in [
        ("default", true, wordcraft_layout::LayoutOptions::default()),
        ("explicit proofing off", true, wordcraft_layout::LayoutOptions { proofing: false, ..Default::default() }),
        ("authored auto off", false, wordcraft_layout::LayoutOptions::default()),
    ] {
        assert!(!options.proofing, "{label}: reader proofing must stay disabled");
        let mut settings_parts = 0;
        let input = rewrite_parts(&base, |name, data| {
            if name != "word/settings.xml" { return data; }
            settings_parts += 1;
            let xml = String::from_utf8(data).unwrap();
            assert!(!xml.contains("autoHyphenation"), "fixture already authors hyphenation");
            assert_eq!(xml.matches("</w:settings>").count(), 1);
            xml.replace("</w:settings>", &format!(
                r#"<w:autoHyphenation w:val="{}"/></w:settings>"#, u8::from(auto),
            )).into_bytes()
        });
        assert_eq!(settings_parts, 1);
        let doc = wordcraft_docx::read_for_viewing(&input).unwrap();
        assert_eq!(doc.settings.auto_hyphenation, auto, "{label}: imported authored setting");
        assert_eq!(doc.para(wordcraft_doc::StoryRef::Body, &wordcraft_doc::Path::top(0)).unwrap().text, text);
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &options);
        assert_eq!(layout.pages.len(), 1, "{label}: the small fixture must stay on one page");
        let paragraphs: Vec<_> = layout.pages[0].items.iter().filter_map(|item| match item {
            Placed::Lines { story: wordcraft_doc::StoryRef::Body, path, l0: 0, para, .. }
                if path.0 == [0] => Some(para),
            _ => None,
        }).collect();
        assert_eq!(paragraphs.len(), 1);
        let para = paragraphs[0];
        assert_eq!(para.shaping_errors, 0, "{label}: no incomplete shaping may satisfy the oracle");
        assert!(para.issues.is_empty(), "{label}: hyphenation must not enable proofing issues");
        let actual: Vec<_> = para.hyph_after.iter().map(|&index| {
            let index = index as usize;
            let cluster = para.clusters.get(index).expect("hyphen point must name a retained cluster");
            assert_eq!(cluster.kind, wordcraft_layout::para::ClKind::Text);
            assert!(cluster.start < cluster.end && text.is_char_boundary(cluster.end));
            // owners retains whole native glyph/grapheme groups, including ligatures;
            // a break may precede a new group, never a continuation inside the old one.
            assert!(para.clusters.get(index + 1).is_some(), "all authored points are inside words");
            assert_eq!(para.owners.get(index + 1), Some(&(index + 1)), "{label}: split inside a retained group");
            cluster.end
        }).collect();
        if auto {
            assert_eq!(actual, expected, "{label}: authored run languages retain their fixed break positions");
        } else {
            assert!(actual.is_empty(), "authored auto-off control must have no automatic break positions");
        }
    }
}
