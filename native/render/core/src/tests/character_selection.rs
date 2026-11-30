use super::*;

fn fine_texts(text: &selection::PageText) -> Vec<String> {
    let units: Vec<_> = text.text.encode_utf16().collect();
    text.glyphs.iter().map(|b| {
        assert!(b.start < b.end && b.end as usize <= units.len());
        let [left, top, right, bottom] = b.bounds;
        assert!([left, top, right, bottom].iter().all(|n| n.is_finite()));
        assert!(left >= 0.0 && top >= 0.0 && right <= 1.0 && bottom <= 1.0 && left < right && top < bottom);
        String::from_utf16(&units[b.start as usize..b.end as usize]).unwrap()
    }).collect()
}

#[test]
fn office_import_exposes_actual_fine_ranges_and_preserves_word_copy() {
    let source = "Wi😀a\u{301}  B";
    for kind in [1, 2] {
        let input = paragraph_selection_fixture(kind, &[source]);
        let rendered = render(&input, kind, 0, 1400, || false).unwrap();
        let bundled = rendered.page_text.as_ref().unwrap();
        let (separate, pages) = page_text(&input, kind, 0, || false).unwrap();
        assert_eq!(bundled.text, source);
        assert!(bundled.complete);
        assert_eq!(selected_words(bundled), ["Wi😀a\u{301}", "B"]);
        assert_eq!(fine_texts(bundled).concat(), source,
            "every measured source unit, including both authored spaces, is represented");
        let w = bundled.glyphs.iter().find(|g| g.start == 0 && g.end == 1).unwrap();
        let i = bundled.glyphs.iter().find(|g| g.start == 1 && g.end == 2).unwrap();
        assert!(w.bounds[2] - w.bounds[0] > i.bounds[2] - i.bounds[0],
            "the source font's distinct advances must survive; equal word-width division is not geometry");
        let emoji = bundled.glyphs.iter().find(|g| g.start == 2 && g.end == 4).unwrap();
        assert_eq!(emoji.end - emoji.start, 2, "supplementary scalar retains one UTF-16 range");
        if kind == 1 {
            assert!(bundled.glyphs.iter().any(|g| g.start == 4 && g.end == 6),
                "Word layout supplies the combining sequence as a native grapheme cluster");
        }
        let values = |text: &selection::PageText| text.glyphs.iter()
            .map(|b| (b.start, b.end, b.bounds, b.resolved_rtl)).collect::<Vec<_>>();
        assert_eq!(values(bundled), values(&separate), "base and text-only routes share fine geometry");
        assert_eq!(bundled.text, separate.text);
        assert_eq!(rendered.pages, pages);
        let wire = selection::wire(Ok(separate), 0, pages);
        assert_eq!(&wire[..4], b"ZFT3");
        assert!(wire.len() <= selection::WIRE_LIMIT);
    }
}

#[test]
fn docx_fine_bounds_match_native_cluster_layout_without_remeasuring() {
    let source = "Wide iii  end";
    let input = paragraph_selection_fixture(1, &[source]);
    let doc = wordcraft_docx::read(&input).unwrap();
    let layout = wordcraft_layout::layout(&doc, &mut wordcraft_layout::LayoutCache::new(), &Default::default());
    let page = &layout.pages[0];
    let selected = selection::word(&doc, page, &mut || Ok(())).unwrap();
    assert_eq!(selected.text, source);
    let mut checked = 0;
    for item in &page.items {
        let wordcraft_layout::Placed::Lines { story, path, para, l0, l1, x, y, turn } = item else { continue };
        assert_eq!(*turn, wordcraft_doc::props::TextDirection::Horizontal, "fixture must retain horizontal text");
        if doc.para(*story, path).is_none_or(|p| p.text != source) { continue; }
        let first = &para.lines[*l0];
        for line in &para.lines[*l0..*l1] {
            for k in line.c0..line.c1 {
                let cluster = &para.clusters[k];
                if !matches!(cluster.kind, wordcraft_layout::para::ClKind::Text | wordcraft_layout::para::ClKind::Space) { continue; }
                let start = source[..cluster.start].encode_utf16().count() as u32;
                let end = source[..cluster.end].encode_utf16().count() as u32;
                let actual = selected.glyphs.iter().find(|g| g.start == start && g.end == end).unwrap();
                let (left, right) = (line.cl_left(k).unwrap(), line.cl_right(k).unwrap());
                let top = y + line.top - first.top;
                let expected = [(x + left) / page.w, top / page.h, (x + right) / page.w, (top + line.height) / page.h];
                assert!(actual.bounds.iter().zip(expected).all(|(a, b)| (*a - b).abs() < 0.000001));
                assert_eq!(actual.resolved_rtl, Some(line.cl_rtl(k)));
                checked += 1;
            }
        }
    }
    assert_eq!(checked, source.chars().count());
}
