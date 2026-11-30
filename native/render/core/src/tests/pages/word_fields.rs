use super::*;
use wordcraft_layout::display::Draw;

fn props(font: &str, size: u32, extra: &str) -> String {
    format!(r#"<w:rPr><w:rFonts w:ascii="{font}" w:hAnsi="{font}"/><w:sz w:val="{}"/><w:color w:val="000000"/>{extra}</w:rPr>"#, size * 2)
}

fn run(text: &str, font: &str, size: u32, extra: &str) -> String {
    format!(r#"<w:r>{}<w:t xml:space="preserve">{text}</w:t></w:r>"#, props(font, size, extra))
}

fn field(instr: &str, saved: &str, locked: bool, complex: bool, font: &str, size: u32, extra: &str) -> String {
    let lock = u8::from(locked);
    let cached = run(saved, font, size, extra);
    if complex {
        format!(r#"<w:r>{}<w:fldChar w:fldCharType="begin" w:fldLock="{lock}"/></w:r><w:r><w:instrText>{instr}</w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r>{cached}<w:r><w:fldChar w:fldCharType="end"/></w:r>"#, props(font, size, extra))
    } else {
        format!(r#"<w:fldSimple w:instr="{instr}" w:fldLock="{lock}">{cached}</w:fldSimple>"#)
    }
}

#[track_caller]
fn assert_pixels(input: &[u8], reference: &[u8], context: impl std::fmt::Display) -> Page {
    let actual = render(input, 1, 0, 1400, || false).unwrap();
    let expected = render(reference, 1, 0, 1400, || false).unwrap();
    assert_eq!((actual.width, actual.height, actual.pages), (expected.width, expected.height, expected.pages));
    let a = image::load_from_memory(&actual.data).unwrap().into_rgba8();
    let b = image::load_from_memory(&expected.data).unwrap().into_rgba8();
    assert!(a.pixels().any(|p| p[0] < 64 && p[1] < 64 && p[2] < 64));
    assert_exact_pixels(a.as_raw(), b.as_raw(), format_args!("{context}: detached text must match independently authored literal glyph sizes/faces"));
    actual
}

#[test]
fn docx_atomic_fields_preserve_small_caps_ink_metrics_and_wrapping() {
    for complex in [false, true] {
        for saved in ["AbC", "aBc"] {
            let decoration = r#"<w:u w:val="single"/><w:strike/>"#;
            let extra = format!("<w:smallCaps/>{decoration}");
            let middle = field("TITLE", saved, false, complex, "Source Sans 3", 20, &extra);
            let literal: String = saved.chars().map(|c| run(&c.to_ascii_uppercase().to_string(),
                "Source Sans 3", if c.is_ascii_lowercase() { 16 } else { 20 }, decoration)).collect();
            let para = |middle: &str| word_fidelity_paragraph(&format!("{}{}{}",
                run("MMMM ", "Source Sans 3", 20, ""), middle, run(" END", "Source Sans 3", 12, "")));
            let input = word_fidelity_fixture(&para(&middle));
            let reference = word_fidelity_fixture(&para(&literal));
            let page = assert_pixels(&input, &reference, format_args!("small caps: complex={complex}, saved={saved:?}, decoration={decoration}"));
            let selected = page.page_text.as_ref().unwrap();
            assert_eq!(selected.text, "MMMM  END");
            assert!(!selected.complete, "atomic cached text retains the reader's partial-selection contract");
            let doc = wordcraft_docx::read(&input).unwrap();
            let p = doc.body[0].as_para().unwrap();
            let offset = p.text.find(wordcraft_doc::para::OBJ).unwrap();
            let fields = wordcraft_layout::FieldCtx::default();
            let layout = |width| wordcraft_layout::para::layout_para(p, &wordcraft_layout::para::ParaEnv {
                doc: &doc, width, label: None, fields: &fields, show_hidden: false,
                field_codes: false, hide_deleted: Default::default(), table: None,
            proofing: None, typing_word: None, numeral: Default::default(), exclusions: &[],
            eq_number: 0, read_line_spacing: None, grid: Default::default(), fit_objects: false, fitted: &[],
            });
            let wide = layout(500.0);
            let at = wide.clusters.iter().position(|c| c.start == offset).unwrap();
            assert_eq!(wide.clusters.iter().filter(|c| c.start == offset).count(), 1,
                "the field keeps a single source and wrapping cluster");
            let atomic = &wide.clusters[at];
            assert_eq!(atomic.end, offset + wordcraft_doc::para::OBJ.len_utf8());
            let prefix: f32 = wide.clusters[..at].iter().map(|c| c.adv).sum();
            let width = prefix + atomic.adv * 0.5;
            assert!(width > atomic.adv && width < prefix + atomic.adv);
            let narrow = layout(width);
            let line = narrow.lines.iter().position(|l| l.c0 <= at && l.c1 > at).unwrap();
            assert!(line > 0, "an atomic field that does not fit moves intact to the next line");
            let following = narrow.clusters.iter().find(|c| c.start > offset).unwrap();
            assert!(following.start >= atomic.end, "detached letters must not manufacture source offsets");
        }
    }

    // Cached field tails use the same line-end decoration rule as literal text.
    // A following visible run keeps the authored internal gap decorated.
    for complex in [false, true] {
        for decoration in [r#"<w:u w:val="single"/>"#, r#"<w:u w:val="double"/>"#, "<w:strike/>"] {
            let body = |atomic| {
                let fragment = |saved: &str, extra: &str| if atomic {
                    field("TITLE", saved, false, complex, "Source Sans 3", 20, extra)
                } else { run(saved, "Source Sans 3", 20, extra) };
                [
                    word_fidelity_paragraph(&fragment("A  ", decoration)),
                    word_fidelity_paragraph(&fragment("Ab C  ", &format!("<w:smallCaps/>{decoration}"))),
                    word_fidelity_paragraph(&format!("{}{}", run("X  ", "Source Sans 3", 20, decoration),
                        fragment("   ", decoration))),
                    word_fidelity_paragraph(&format!("{}{}", fragment("A  ", decoration),
                        run("END", "Source Sans 3", 20, ""))),
                    word_fidelity_paragraph(&format!("{}{}{}", run("X  ", "Source Sans 3", 20, decoration),
                        fragment("   ", ""), run(" ", "Source Sans 3", 20, ""))),
                ].concat()
            };
            let page = assert_pixels(&word_fidelity_fixture(&body(true)), &word_fidelity_fixture(&body(false)), format_args!("atomic trailing decorations: complex={complex}, decoration={decoration}"));
            assert!(!page.page_text.as_ref().unwrap().complete,
                "decoration trimming does not manufacture selectable field offsets");
        }
    }

    // Case expansion changes painted letters and advance, never the authored Copy text.
    for small_caps in [false, true] {
        let extra = if small_caps { "<w:smallCaps/>" } else { "<w:caps/>" };
        let expected = run("STRASSE", "Source Sans 3", if small_caps { 16 } else { 20 }, "");
        let reference = word_fidelity_fixture(&word_fidelity_paragraph(&expected));
        let input = word_fidelity_fixture(&word_fidelity_paragraph(&run("straße", "Source Sans 3", 20, extra)));
        let page = assert_pixels(&input, &reference, format_args!("literal case expansion: small_caps={small_caps}"));
        let copied = page.page_text.as_ref().unwrap();
        assert!(copied.complete);
        assert_eq!(copied.text, "straße");
        let doc = wordcraft_docx::read(&input).unwrap();
        let p = doc.body[0].as_para().unwrap();
        let layout = wordcraft_layout::para::layout_para(p, &wordcraft_layout::para::ParaEnv {
            doc: &doc, width: 500.0, label: None, fields: &Default::default(), show_hidden: false,
            field_codes: false, hide_deleted: Default::default(), table: None,
            proofing: None, typing_word: None, numeral: Default::default(), exclusions: &[],
            eq_number: 0, read_line_spacing: None, grid: Default::default(), fit_objects: false, fitted: &[],
        });
        let offset = p.text.find('ß').unwrap();
        let cluster = layout.clusters.iter().find(|c| c.start == offset).unwrap();
        assert_eq!(cluster.end, offset + 'ß'.len_utf8());
        assert_eq!(cluster.g1 - cluster.g0, 2, "both painted S glyphs keep one source and wrapping cluster");
        for complex in [false, true] {
            let input = word_fidelity_fixture(&word_fidelity_paragraph(&field("TITLE", "straße",
                false, complex, "Source Sans 3", 20, extra)));
            let page = assert_pixels(&input, &reference, format_args!("atomic case expansion: small_caps={small_caps}, complex={complex}"));
            assert!(!page.page_text.as_ref().unwrap().complete,
                "case expansion does not invent selectable field offsets");
        }
    }

    // Decomposed accents stay with their base through small-caps shaping.
    for (source, literal, size) in [
        ("a\u{0301}", "A\u{0301}", 16),
        ("a\u{0301}\u{0323}", "A\u{0301}\u{0323}", 16),
        ("A\u{0301}", "A\u{0301}", 20),
    ] {
        let extra = "<w:smallCaps/>";
        let reference = word_fidelity_fixture(&word_fidelity_paragraph(&run(literal, "Source Sans 3", size, "")));
        let input = word_fidelity_fixture(&word_fidelity_paragraph(&run(source, "Source Sans 3", 20, extra)));
        let page = assert_pixels(&input, &reference, format_args!("literal decomposed accent: source={source:?}, literal={literal:?}, size={size}"));
        let copied = page.page_text.as_ref().unwrap();
        assert!(copied.complete);
        assert_eq!(copied.text, source, "Copy retains decomposed source text");
        let doc = wordcraft_docx::read(&input).unwrap();
        let p = doc.body[0].as_para().unwrap();
        let fields = wordcraft_layout::FieldCtx::default();
        let layout = |width| wordcraft_layout::para::layout_para(p, &wordcraft_layout::para::ParaEnv {
            doc: &doc, width, label: None, fields: &fields, show_hidden: false,
            field_codes: false, hide_deleted: Default::default(), table: None,
            proofing: None, typing_word: None, numeral: Default::default(), exclusions: &[],
            eq_number: 0, read_line_spacing: None, grid: Default::default(), fit_objects: false, fitted: &[],
        });
        for width in [500.0, 12.0] {
            let laid = layout(width);
            assert_eq!(laid.clusters.len(), 1, "one authored grapheme remains one native shaping cluster");
            let cluster = &laid.clusters[0];
            assert_eq!((cluster.start, cluster.end), (0, source.len()));
            assert_eq!(laid.styles[cluster.style as usize].size, size as f32);
            assert!(laid.glyphs.iter().all(|g| g.gid != 0));
            assert_eq!(laid.lines.len(), 1);
        }
        for complex in [false, true] {
            let input = word_fidelity_fixture(&word_fidelity_paragraph(&field("TITLE", source,
                false, complex, "Source Sans 3", 20, extra)));
            let page = assert_pixels(&input, &reference, format_args!("atomic decomposed accent: source={source:?}, literal={literal:?}, size={size}, complex={complex}"));
            assert!(!page.page_text.as_ref().unwrap().complete,
                "grapheme sizing does not invent selectable field offsets");
        }
    }
}

#[test]
fn docx_atomic_field_preserves_bundled_fallback_glyph_faces() {
    let db = wordcraft_fonts::FontDb::global();
    let primary = db.face("JetBrains Mono", "Regular");
    let fallback = db.face("Source Sans 3", "Regular");
    assert!(wordcraft_fonts::bundled().iter().any(|bytes| *bytes == primary.data()));
    assert!(wordcraft_fonts::bundled().iter().any(|bytes| *bytes == fallback.data()));
    // Select a real coverage difference from the pinned bundled faces; no .notdef
    // or optional installed font can satisfy this witness.
    let scalar = (0x00a1..=0x2fff).filter_map(char::from_u32).find(|c|
        c.is_alphabetic() && !primary.covers(*c) && fallback.covers(*c)).expect("bundled faces must have a coverage difference");
    let source = format!("A{scalar}A");
    let input = word_fidelity_fixture(&word_fidelity_paragraph(&field("TITLE", &source,
        false, false, "JetBrains Mono", 20, "")));
    let reference = word_fidelity_fixture(&word_fidelity_paragraph(&run(&source, "JetBrains Mono", 20, "")));
    let doc = wordcraft_docx::read(&input).unwrap();
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    let display = wordcraft_layout::display::page_display(&doc, &layout.pages[0], &word_reader_display());
    let glyphs: Vec<_> = display.iter().filter_map(|d| match d {
        Draw::Glyphs { face, glyphs, .. } => Some((*face, glyphs)), _ => None,
    }).collect();
    assert!(glyphs.iter().any(|(f, _)| f.id() == primary.id()));
    assert!(glyphs.iter().any(|(f, gs)| f.id() != primary.id() && gs.iter().any(|g| g.0 == f.glyph_for(scalar))));
    assert!(glyphs.iter().all(|(f, gs)| wordcraft_fonts::bundled().iter().any(|bytes| *bytes == f.data())
        && gs.iter().all(|g| g.0 != 0)));
    assert_pixels(&input, &reference, format_args!("bundled fallback: scalar={scalar:?}"));
}

#[test]
fn docx_list_label_preserves_small_caps_and_largest_segment_height() {
    let body = run("X", "Source Sans 3", 12, "");
    let numbered = word_fidelity_paragraph(&body).replace("<w:pPr>",
        r#"<w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="99"/></w:numPr><w:ind w:left="0" w:hanging="0"/>"#);
    let input = rewrite_parts(&word_fidelity_fixture(&numbered), |name, data| {
        if name != "word/numbering.xml" { return data; }
        format!(r#"<w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:abstractNum w:abstractNumId="99"><w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="Ab"/><w:suff w:val="nothing"/><w:pPr><w:ind w:left="0" w:hanging="0"/></w:pPr>{}</w:lvl></w:abstractNum><w:num w:numId="99"><w:abstractNumId w:val="99"/></w:num></w:numbering>"#,
            props("Source Sans 3", 20, "<w:smallCaps/>")).into_bytes()
    });
    let reference = word_fidelity_fixture(&word_fidelity_paragraph(&format!("{}{}{}",
        run("A", "Source Sans 3", 20, ""), run("B", "Source Sans 3", 16, ""), body)));
    let page = assert_pixels(&input, &reference, "mixed small-caps list label");
    assert_eq!(page.page_text.as_ref().unwrap().text, "Ab X");
    let doc = wordcraft_docx::read(&input).unwrap();
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    let sizes: Vec<_> = wordcraft_layout::display::page_display(&doc, &layout.pages[0], &word_reader_display())
        .into_iter().filter_map(|d| match d { Draw::Glyphs { size, .. } => Some(size), _ => None }).collect();
    assert_eq!(sizes, [20.0, 16.0, 12.0]);
}

#[test]
fn docx_simple_and_complex_locked_header_footer_fields_keep_saved_results() {
    for complex in [false, true] {
        for locked in [false, true] {
            let base = header_footer_fixture();
            let make = |literal: bool| rewrite_parts(&base, |name, data| {
                let end = match name { "word/readerHeader.xml" => "</w:hdr>", "word/readerFooter.xml" => "</w:ftr>", _ => return data };
                let runs: String = [("PAGE", "7"), ("NUMPAGES", "8"), ("SECTIONPAGES", "9"), ("SECTION", "6")]
                    .into_iter().map(|(instr, saved)| {
                        let content = if literal { run(if locked { saved } else { "1" }, "Source Sans 3", 20, "") }
                            else { field(instr, saved, locked, complex, "Source Sans 3", 20, "") };
                        content + &run(" ", "Source Sans 3", 20, "")
                    }).collect();
                let mut xml = String::from_utf8(data).unwrap();
                let start = xml.find('>').unwrap() + 1;
                let stop = xml.rfind(end).unwrap();
                xml.replace_range(start..stop, &word_fidelity_paragraph(&runs));
                xml.into_bytes()
            });
            let input = make(false);
            let doc = wordcraft_docx::read(&input).unwrap();
            let locks: Vec<_> = doc.parts.values().flat_map(|part| part.blocks.iter())
                .filter_map(|block| block.as_para()).flat_map(|p| p.objects.iter())
                .filter_map(|o| match o { wordcraft_doc::para::InlineObject::Field { locked, .. } => Some(*locked), _ => None }).collect();
            assert_eq!(locks, vec![locked; 8], "the real importer must retain each field lock");
            assert_pixels(&input, &make(true), format_args!("header/footer fields: complex={complex}, locked={locked}"));
        }
    }
}

#[test]
fn docx_atomic_field_mixed_bidi_styles_match_plain_visual_text() {
    let source = "A \u{202e}bC\u{202c} Z";
    let extra = r#"<w:smallCaps/><w:u w:val="single"/>"#;
    let input = word_fidelity_fixture(&word_fidelity_paragraph(&field("TITLE", source,
        false, false, "Source Sans 3", 20, extra)));
    let reference = word_fidelity_fixture(&word_fidelity_paragraph(&run(source, "Source Sans 3", 20, extra)));
    assert_pixels(&input, &reference, "atomic mixed bidi styles");
    let doc = wordcraft_docx::read(&input).unwrap();
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    let display = wordcraft_layout::display::page_display(&doc, &layout.pages[0], &word_reader_display());
    let face = wordcraft_fonts::word::resolve("Source Sans 3", false, false).face;
    let b_gid = face.glyph_for('B');
    let c_gid = face.glyph_for('C');
    assert_ne!(b_gid, 0, "the fixture face must cover B");
    assert_ne!(c_gid, 0, "the fixture face must cover C");
    assert_ne!(b_gid, c_gid, "the fixture must distinguish B and C");
    let mut positions = Vec::new();
    for item in display {
        if let Draw::Glyphs { face: run_face, glyphs, size, .. } = item {
            // Glyph IDs are face-local; fallback controls can share the same IDs.
            if run_face.id() != face.id() { continue; }
            for (gid, x, _) in glyphs {
                if gid == b_gid || gid == c_gid { positions.push((gid, x, size)); }
            }
        }
    }
    assert_eq!(positions.iter().filter(|(gid, _, _)| *gid == b_gid).count(), 1,
        "the fixture must draw exactly one B in its authored face: {positions:?}");
    assert_eq!(positions.iter().filter(|(gid, _, _)| *gid == c_gid).count(), 1,
        "the fixture must draw exactly one C in its authored face: {positions:?}");
    let &(_, b, b_size) = positions.iter().find(|(gid, _, _)| *gid == b_gid).unwrap();
    let &(_, c, c_size) = positions.iter().find(|(gid, _, _)| *gid == c_gid).unwrap();
    assert_eq!(b_size, 16.0, "lowercase b must retain its small-cap size: {positions:?}");
    assert_eq!(c_size, 20.0, "uppercase C must retain its authored size: {positions:?}");
    assert!(b.is_finite() && c.is_finite(), "glyph positions must be finite: {positions:?}");
    assert!(c < b,
        "the detached mixed-size result must retain its local RTL override: {positions:?}");
}

#[test]
fn docx_atomic_fields_keep_word_only_underlines_out_of_spaces() {
    let intervals = |input: &[u8]| {
        let doc = wordcraft_docx::read(input).unwrap();
        let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        assert_eq!(layout.pages.len(), 1);
        wordcraft_layout::display::page_display(&doc, &layout.pages[0], &word_reader_display())
            .into_iter().filter_map(|item| match item {
                Draw::Line { x0, y0, x1, y1, width, stroke, .. } => {
                    assert_eq!(stroke, wordcraft_layout::display::Stroke::Solid);
                    Some((x0, y0, x1, y1, width))
                }
                _ => None,
            }).collect::<Vec<_>>()
    };
    for complex in [false, true] {
        for small_caps in [false, true] {
            let extra = format!(r#"{}<w:u w:val="words"/>"#, if small_caps { "<w:smallCaps/>" } else { "" });
            for saved in ["One Two", " One  Two "] {
                let input = word_fidelity_fixture(&word_fidelity_paragraph(&field(
                    "TITLE", saved, false, complex, "Source Sans 3", 20, &extra)));
                let reference = word_fidelity_fixture(&word_fidelity_paragraph(&run(
                    saved, "Source Sans 3", 20, &extra)));
                let expected = intervals(&reference);
                assert_eq!(expected.len(), if small_caps { 4 } else { 2 });
                assert!(expected.windows(2).any(|pair| pair[0].2 < pair[1].0),
                    "literal words must have a visible unpainted space between underline intervals");
                assert_eq!(intervals(&input), expected,
                    "simple and complex fields must preserve word-only underline gaps, including mixed styles");
            }
        }
    }
}


#[test]
fn docx_literal_trailing_spaces_do_not_extend_line_end_decorations() {
    let lines = |doc: &wordcraft_doc::Document, width| {
        let p = doc.body[0].as_para().unwrap();
        wordcraft_layout::para::layout_para(p, &wordcraft_layout::para::ParaEnv {
            doc, width, label: None, fields: &Default::default(), show_hidden: false,
            field_codes: false, hide_deleted: Default::default(), table: None,
            proofing: None, typing_word: None, numeral: Default::default(), exclusions: &[],
            eq_number: 0, read_line_spacing: None, grid: Default::default(), fit_objects: false, fitted: &[],
        })
    };
    let visible_positions = |layout: &wordcraft_layout::para::ParaLayout| {
        layout.lines.iter().enumerate().flat_map(|(line_index, line)| {
            (line.c0..line.c1).filter_map(move |index| {
                let c = &layout.clusters[index];
                (c.kind == wordcraft_layout::para::ClKind::Text)
                    .then_some((line_index, c.start, c.end, line.cl_left(index).unwrap(), c.adv))
            })
        }).collect::<Vec<_>>()
    };
    let decoration_intervals = |doc: &wordcraft_doc::Document| {
        let layout = wordcraft_layout::layout(doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
        assert_eq!(layout.pages.len(), 1);
        wordcraft_layout::display::page_display(doc, &layout.pages[0], &word_reader_display())
            .into_iter().filter_map(|item| match item {
                Draw::Line { x0, y0, x1, y1, width, stroke, .. } => Some((x0, y0, x1, y1, width, stroke)),
                _ => None,
            }).collect::<Vec<_>>()
    };
    for extra in [r#"<w:u w:val="single"/>"#, r#"<w:u w:val="double"/>"#, "<w:strike/>"] {
        let reference = word_fidelity_fixture(&word_fidelity_paragraph(&run("A B", "Source Sans 3", 20, extra)));
        let reference_doc = wordcraft_docx::read(&reference).unwrap();
        let expected = decoration_intervals(&reference_doc);
        assert_eq!(expected.len(), 1, "the internal space remains part of one continuous decoration");
        let wide = lines(&reference_doc, 500.0);
        let b = wide.clusters.iter().position(|c| c.start == 2).unwrap();
        let prefix: f32 = wide.clusters[..b].iter().map(|c| c.adv).sum();
        let width = prefix + wide.clusters[b].adv * 0.5;
        let narrow_reference = lines(&reference_doc, width);
        assert_eq!(narrow_reference.lines.len(), 2, "the width must exercise real wrapping before B");
        for count in [1, 2, 4] {
            let source = format!("A B{}", " ".repeat(count));
            let input = word_fidelity_fixture(&word_fidelity_paragraph(&run(&source, "Source Sans 3", 20, extra)));
            let doc = wordcraft_docx::read(&input).unwrap();
            assert_eq!(doc.body[0].as_para().unwrap().text, source, "the importer must preserve authored trailing spaces");
            assert_eq!(decoration_intervals(&doc), expected,
                "all trailing spaces must be excluded while the internal space remains decorated");
            let rendered = assert_pixels(&input, &reference, format_args!("literal trailing spaces: decoration={extra}, count={count}"));
            let copied = rendered.page_text.as_ref().unwrap();
            assert!(copied.complete);
            assert_eq!(copied.text, source, "paint trimming must preserve the full logical Copy payload");
            let narrow = lines(&doc, width);
            assert_eq!(narrow.lines.len(), narrow_reference.lines.len());
            assert_eq!(visible_positions(&narrow), visible_positions(&narrow_reference),
                "paint trimming must preserve narrow wrapping and visible glyph positions");
        }
    }
}

#[test]
fn docx_trailing_decoration_trim_crosses_style_run_boundaries() {
    for extra in [r#"<w:u w:val="single"/>"#, r#"<w:u w:val="double"/>"#, "<w:strike/>"] {
        // The final plain space creates a distinct retained style; all three spaces
        // are trailing whitespace on the same visual line.
        let input = word_fidelity_fixture(&word_fidelity_paragraph(&format!("{}{}",
            run("A  ", "Source Sans 3", 20, extra),
            run(" ", "Source Sans 3", 20, ""))));
        let reference = word_fidelity_fixture(&word_fidelity_paragraph(&format!("{}{}",
            run("A", "Source Sans 3", 20, extra),
            run("   ", "Source Sans 3", 20, ""))));
        let page = assert_pixels(&input, &reference, format_args!("trailing decoration across styles: decoration={extra}"));
        let copied = page.page_text.as_ref().unwrap();
        assert!(copied.complete);
        assert_eq!(copied.text, "A   ", "paint trimming must retain authored copy text");
    }
}

fn drop_cap_fixture(text: &str) -> Vec<u8> {
    let body = word_fidelity_paragraph(&run(text, "Source Sans 3", 20, ""))
        .replace("<w:pPr>", r#"<w:pPr><w:framePr w:dropCap="drop" w:lines="3"/>"#);
    word_fidelity_fixture(&body)
}

#[test]
fn docx_drop_cap_keeps_original_copy_and_measured_initial_ink() {
    let input = drop_cap_fixture("Apple orchard");
    let doc = wordcraft_docx::read(&input).unwrap();
    let laid = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(),
        &wordcraft_layout::LayoutOptions::default());
    let (para, x) = laid.pages[0].items.iter().find_map(|item| match item {
        wordcraft_layout::Placed::Lines { para, x, .. } => Some((para, *x)), _ => None,
    }).unwrap();
    let (count, _, _) = para.drop_cap.unwrap();
    assert_eq!(count, 1);
    assert_eq!(para.clusters[0].adv, 0.0, "the initial must still hang outside body flow");
    assert!(para.clusters[0].g1 > para.clusters[0].g0);
    let page = render(&input, 1, 0, 1400, || false).unwrap();
    let copied = page.page_text.as_ref().unwrap();
    assert!(copied.complete);
    assert_eq!(copied.text, "Apple orchard");
    let first = &copied.boxes[0];
    assert_eq!((first.start, first.end), (0, 5));
    let raster = image::load_from_memory(&page.data).unwrap().into_rgba8();
    let body_left = (f64::from(x + para.lines[0].cl_left(count).unwrap())
        / f64::from(laid.pages[0].w) * f64::from(page.width)).floor() as u32;
    let (left, top, right, bottom) = dark_ink(&raster, 0, body_left);
    let b = first.bounds;
    assert!(b[0] * page.width as f32 <= left as f32 + 1.5);
    assert!(b[1] * page.height as f32 <= top as f32 + 1.5);
    assert!(b[2] * page.width as f32 >= right as f32 - 1.5);
    assert!(b[3] * page.height as f32 >= bottom as f32 - 1.5,
        "selection must contain the lowered initial's actual raster ink");
}

#[test]
fn docx_drop_cap_keeps_decomposed_grapheme_shaping_and_copy() {
    let source = "A\u{0301}lpha orchard";
    for split in [false, true] {
        let input = if split {
            // The importer retains None versus explicit false in CharProps,
            // while complete style resolution makes both runs identical.
            let runs = run("A", "Source Sans 3", 20, "")
                + &run("\u{0301}lpha orchard", "Source Sans 3", 20, r#"<w:b w:val="0"/>"#);
            word_fidelity_fixture(&word_fidelity_paragraph(&runs)
                .replace("<w:pPr>", r#"<w:pPr><w:framePr w:dropCap="drop" w:lines="3"/>"#))
        } else { drop_cap_fixture(source) };
        let reference = drop_cap_fixture("Álpha orchard");
        let doc = wordcraft_docx::read(&input).unwrap();
        let p = doc.body[0].as_para().unwrap();
        if split {
            assert_eq!(p.runs.len(), 2, "the imported witness must retain the authored run boundary");
            assert_ne!(p.runs[0].props, p.runs[1].props);
            assert_eq!(doc.styles.resolve_char(p.props.style.as_deref(), &p.runs[0].props),
                doc.styles.resolve_char(p.props.style.as_deref(), &p.runs[1].props));
        }
        let page = assert_pixels(&input, &reference, format_args!("decomposed drop cap: split={split}, source={source:?}"));
        let copied = page.page_text.as_ref().unwrap();
        assert!(copied.complete);
        assert_eq!(copied.text, source, "Copy must retain the decomposed authored source");
        let para = wordcraft_layout::para::layout_para(p, &wordcraft_layout::para::ParaEnv {
            doc: &doc, width: 500.0, label: None, fields: &Default::default(), show_hidden: false,
            field_codes: false, hide_deleted: Default::default(), table: None,
            proofing: None, typing_word: None, numeral: Default::default(), exclusions: &[],
            eq_number: 0, read_line_spacing: None, grid: Default::default(), fit_objects: false, fitted: &[],
        });
        let (count, _, _) = para.drop_cap.unwrap();
        assert_eq!(count, 1);
        assert_eq!((para.clusters[0].start, para.clusters[0].end), (0, "A\u{0301}".len()));
        assert!(para.styles[para.clusters[0].style as usize].size > 20.0);
        assert_eq!(para.clusters[1].start, "A\u{0301}".len());
        assert!(para.glyphs.iter().all(|g| g.gid != 0), "use the bundled face's real glyphs");
    }
}

#[test]
fn docx_numeric_page_fields_select_final_digits_in_both_point_orders() {
    let font = "Source Sans 3";
    let mut body = String::new();
    for number in 1..=12 {
        let page_break = if number == 1 { "" } else { "<w:pageBreakBefore/>" };
        let bidi = if number == 11 { "<w:bidi/>" } else { "" };
        let prefix = if number == 11 { "😀 אב " } else { "😀 " };
        body.push_str(&format!("<w:p><w:pPr>{page_break}{bidi}</w:pPr>{}{}{}{}{}</w:p>",
            run(prefix, font, 16, ""), field(" PAGE ", "0", false, false, font, 16, ""),
            run(" / ", font, 16, ""), field(" NUMPAGES ", "0", false, false, font, 16, ""),
            run("!", font, 16, "")));
    }
    let input = word_fidelity_fixture(&body);
    let doc = wordcraft_docx::read_for_rendering(&input).unwrap();
    let layout = wordcraft_layout::layout_for_rendering(&doc);
    assert_eq!(layout.pages.len(), 12);
    for number in [1usize, 10, 11, 12] {
        let page = &layout.pages[number - 1];
        let prefix = if number == 11 { "😀 אב " } else { "😀 " };
        let expected = format!("{prefix}{number} / 12!");
        let text = selection::word(&doc, page, &mut || Ok(())).unwrap();
        assert_eq!(text.text, expected);
        let first = prefix.encode_utf16().count() as u32;
        let total = first + number.to_string().len() as u32 + 3;
        let at = |offset| text.glyphs.iter().find(|g| g.start == offset && g.end == offset + 1).unwrap();
        let center = |g: &selection::TextBox| [f64::from(g.bounds[0] + g.bounds[2]) / 2.0,
            f64::from(g.bounds[1] + g.bounds[3]) / 2.0];
        assert!(at(total).bounds[2] < at(total + 1).bounds[0]);
        if number >= 10 { assert!(at(first).bounds[2] < at(first + 1).bounds[0]); }
        for offset in [first, total, total + 1] { assert_eq!(at(offset).resolved_rtl, Some(false)); }
        let literal = at(total + 2).bounds; // The literal exclamation mark shares this line.
        for offset in (first..first + number.to_string().len() as u32).chain(total..total + 2) {
            let digit = at(offset).bounds;
            assert_eq!([digit[1], digit[3]], [literal[1], literal[3]], "numeric fields use the ordinary selection band");
        }
        let points = [center(at(first)), center(at(total + 1))];
        for ends in [points, [points[1], points[0]]] {
            let context = selection::word_context(&doc, page, ends, &mut || Ok(())).unwrap();
            assert_eq!(context.origin, 0);
            assert_eq!(context.page.text, expected);
            for offset in [first, total, total + 1] {
                assert!(context.page.glyphs.iter().any(|g| g.start == offset && g.end == offset + 1
                    && g.bounds == at(offset).bounds && g.resolved_rtl == Some(false)));
            }
        }
        if number != 11 { continue; }
        // A real frame admits the first 1 entirely and cuts the second. Neither
        // numeral may be published as the value of this partially hidden field.
        let one = at(first).bounds;
        let two = at(first + 1).bounds;
        let mut clipped = page.clone();
        clipped.header.clear();
        clipped.footer.clear();
        let items = std::mem::take(&mut clipped.items);
        let left = one[0] * page.w - 0.25;
        let right = (two[0] + two[2]) * 0.5 * page.w;
        clipped.items.push(wordcraft_layout::Placed::Clip {
            rect: wordcraft_geom::Rect::new(left, 0.0, right - left, page.h),
            spin: wordcraft_geom::Spin::new(0.0, false, false), items,
        });
        let visible = selection::word(&doc, &clipped, &mut || Ok(())).unwrap();
        assert!(!visible.complete);
        assert!(!visible.text.contains('1'));

        // Cutting only the padded line top leaves the digit ink fully visible.
        // Keep its original tight geometry and text rather than clipping the new cell.
        let mut clipped_band = page.clone();
        clipped_band.header.clear();
        clipped_band.footer.clear();
        let items = std::mem::take(&mut clipped_band.items);
        let clip_top = one[1] * page.h + 0.25;
        clipped_band.items.push(wordcraft_layout::Placed::Clip {
            rect: wordcraft_geom::Rect::new(0.0, clip_top, page.w, page.h - clip_top),
            spin: wordcraft_geom::Spin::new(0.0, false, false), items,
        });
        let kept = selection::word(&doc, &clipped_band, &mut || Ok(())).unwrap();
        assert_eq!(kept.text, expected);
        let tight = kept.glyphs.iter().find(|g| g.start == first && g.end == first + 1).unwrap().bounds;
        assert_eq!([tight[0], tight[2]], [one[0], one[2]]);
        assert!(tight[1] * page.h > clip_top && tight[3] < one[3]);

        // The last digit of the last field is the last cancellable operation on
        // this short body-only page. Removing that shown entry removes two polls.
        let mut body_only = page.clone();
        body_only.header.clear();
        body_only.footer.clear();
        let mut polls = 0usize;
        selection::word(&doc, &body_only, &mut || { polls += 1; Ok(()) }).unwrap();
        let mut no_total = body_only.clone();
        for item in &mut no_total.items {
            if let wordcraft_layout::Placed::Lines { para, .. } = item {
                std::sync::Arc::make_mut(para).shown.retain(|(_, value, _)| value != "12");
            }
        }
        let mut without = 0usize;
        selection::word(&doc, &no_total, &mut || { without += 1; Ok(()) }).unwrap();
        assert_eq!(polls, without + 2);
        let mut remaining = polls;
        let failure = selection::word(&doc, &body_only, &mut || {
            remaining -= 1;
            if remaining == 0 { Err("cancelled at final digit".into()) } else { Ok(()) }
        });
        assert_eq!(failure.unwrap_err(), "cancelled at final digit");

        for fault in ["swapped", "wrong gid", "wrong range", "detached", "synthetic", "off paper"] {
            let mut damaged = page.clone();
            let para = damaged.items.iter_mut().find_map(|item| match item {
                wordcraft_layout::Placed::Lines { para, .. } if para.shown.iter().any(|(_, s, _)| s == "11") =>
                    Some(std::sync::Arc::make_mut(para)), _ => None,
            }).unwrap();
            let entry = para.shown.iter_mut().find(|(_, s, _)| s == "11").unwrap();
            let c = &para.clusters[entry.0];
            let a = c.g0 as usize;
            assert_eq!(c.g1 - c.g0, 2);
            assert!(!para.atomic_runs.contains_key(&c.g0));
            match fault {
                "swapped" => para.glyphs.swap(a, a + 1),
                "wrong gid" => para.glyphs[a + 1].gid = 0,
                "wrong range" => entry.2[1] = 0..1,
                "detached" => { para.atomic_runs.insert(c.g0, wordcraft_layout::para::AtomicRuns {
                    runs: Vec::new(), tail: None }); }
                "synthetic" => {
                    let mut style = para.styles[c.style as usize].clone();
                    style.synth_bold = true;
                    para.clusters[entry.0].style = para.styles.len() as u32;
                    para.styles.push(style);
                }
                "off paper" => para.glyphs[a + 1].dx += page.w,
                _ => unreachable!(),
            }
            let partial = selection::word(&doc, &damaged, &mut || Ok(())).unwrap();
            assert!(!partial.complete, "{fault}");
            assert_eq!(partial.text, format!("{prefix} / 12!"), "{fault}");
            let context = selection::word_context(&doc, &damaged, points, &mut || Ok(())).unwrap();
            assert_eq!(context.page.text, partial.text, "{fault}");
        }
    }
}
