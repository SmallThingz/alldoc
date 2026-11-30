use super::*;
use wordcraft_doc::props::{Align, CharProps};
use wordcraft_doc::resolve::ResolvedChar;
use wordcraft_doc::styles::{Style, StyleKind, StyleSheet};

fn style_fixture(styles: &str, body: &str) -> Vec<u8> {
    let mut replaced = false;
    let input = rewrite_parts(&word_fidelity_fixture(body), |name, data| {
        if name != "word/styles.xml" { return data; }
        replaced = true;
        format!(r#"<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:sz w:val="20"/><w:color w:val="000000"/></w:rPr></w:rPrDefault><w:pPrDefault><w:pPr><w:spacing w:before="0" w:after="0"/></w:pPr></w:pPrDefault></w:docDefaults>{styles}</w:styles>"#).into_bytes()
    });
    assert!(replaced, "exercise the actual imported styles part");
    input
}

fn style_paragraph(para: &str, character: &str, direct: &str, text: &str) -> String {
    let pp = if para.is_empty() { String::new() } else { format!(r#"<w:pStyle w:val="{para}"/>"#) };
    let cp = if character.is_empty() { String::new() } else { format!(r#"<w:rStyle w:val="{character}"/>"#) };
    format!(r#"<w:p><w:pPr>{pp}</w:pPr><w:r><w:rPr>{cp}{direct}</w:rPr><w:t>{text}</w:t></w:r></w:p>"#)
}

#[track_caller]
fn assert_style_pixels(input: &[u8], reference: &[u8]) {
    let actual = render(input, 1, 0, 640, || false).unwrap();
    let expected = render(reference, 1, 0, 640, || false).unwrap();
    assert_eq!((actual.width, actual.height, actual.pages), (expected.width, expected.height, expected.pages));
    let a = image::load_from_memory(&actual.data).unwrap().into_rgba8();
    let b = image::load_from_memory(&expected.data).unwrap().into_rgba8();
    assert!(a.pixels().any(|pixel| pixel[0] < 64 && pixel[1] < 64 && pixel[2] < 64));
    assert_exact_pixels(a.as_raw(), b.as_raw(), "authored style must match the independently authored literal control");
}

#[test]
fn docx_authored_default_style_coexists_with_explicit_normal() {
    let styles = r#"<w:style w:type="paragraph" w:styleId="Normal"><w:name w:val="Normal"/><w:rPr><w:sz w:val="20"/></w:rPr></w:style><w:style w:type="paragraph" w:styleId="BodyDefault" w:default="1"><w:name w:val="Body default"/><w:pPr><w:jc w:val="center"/></w:pPr><w:rPr><w:sz w:val="40"/></w:rPr></w:style>"#;
    // Include both a missing pPr and a present pPr with no pStyle.
    let first = "<w:p><w:r><w:t>Default body</w:t></w:r></w:p>";
    let body = format!("{first}{}{}", style_paragraph("Normal", "", "", "Explicit Normal"),
        style_paragraph("", "", "", "Default with pPr"));
    let input = style_fixture(styles, &body);
    let doc = wordcraft_docx::read(&input).unwrap();
    for (p, (style, alignment, size)) in doc.body.iter().map(|b| b.as_para().unwrap()).zip([
        ("BodyDefault", Align::Center, 20.0), ("Normal", Align::Left, 10.0), ("BodyDefault", Align::Center, 20.0),
    ]) {
        assert_eq!(p.props.style.as_deref(), Some(style));
        assert_eq!(doc.styles.resolve_para(&p.props).align, alignment);
        assert_eq!(doc.styles.resolve_char(p.props.style.as_deref(), &p.runs[0].props).size, size);
    }
    let reference = format!("{}{}{}", style_paragraph("BodyDefault", "", "", "Default body"),
        style_paragraph("Normal", "", "", "Explicit Normal"), style_paragraph("BodyDefault", "", "", "Default with pPr"));
    assert_style_pixels(&input, &style_fixture(styles, &reference));

    // ST_OnOff also spells true as "on". Keep the exact same imported style,
    // body, section and ink rather than silently falling back to Normal.
    let on_input = style_fixture(&styles.replace(r#"w:default="1""#, r#"w:default="on""#), &body);
    let on_doc = wordcraft_docx::read(&on_input).unwrap();
    assert_eq!(on_doc.styles, doc.styles);
    assert_eq!(on_doc.body, doc.body);
    assert_eq!(on_doc.last_section, doc.last_section);
    assert_style_pixels(&on_input, &input);
    let (selected, pages) = page_text(&on_input, 1, 0, || false).unwrap();
    assert_eq!(pages, 1);
    assert!(selected.complete);
    assert_eq!(selected.text, "Default body\nExplicit Normal\nDefault with pPr");
}

#[test]
fn docx_default_style_keeps_existing_alias_and_missing_default_fallback() {
    let normal = r#"<w:style w:type="paragraph" w:styleId="Normal"><w:name w:val="Normal"/><w:rPr><w:sz w:val="24"/></w:rPr></w:style>"#;
    let custom = |default| format!(r#"<w:style w:type="paragraph" w:styleId="BodyDefault" w:default="{default}"><w:name w:val="Body default"/><w:rPr><w:sz w:val="40"/></w:rPr></w:style>"#);
    for (styles, size) in [(custom("1"), 20.0), (format!("{normal}{}", custom("0")), 12.0), (String::new(), 10.0)] {
        let doc = wordcraft_docx::read(&style_fixture(&styles, &style_paragraph("", "", "", "Default"))).unwrap();
        let p = doc.body[0].as_para().unwrap();
        assert!(p.props.style.is_none(), "retain the existing Normal/model fallback when no distinct default is needed");
        assert_eq!(doc.styles.resolve_para(&p.props).style, "Normal");
        assert_eq!(doc.styles.resolve_char(None, &p.runs[0].props).size, size);
    }
}

fn toggles(rc: &ResolvedChar) -> [bool; 10] {
    [rc.bold, rc.italic, rc.caps, rc.small_caps, rc.strike, rc.hidden, rc.outline, rc.shadow, rc.emboss, rc.engrave]
}

#[test]
fn docx_style_toggles_apply_across_both_chains_before_absolute_direct_formatting() {
    let property_xml = |enabled| ["b", "i", "caps", "smallCaps", "strike", "vanish", "outline", "shadow", "emboss", "imprint"]
        .into_iter().map(|tag| format!(r#"<w:{tag} w:val="{enabled}"/>"#)).collect::<String>();
    let on = property_xml(1);
    let off = property_xml(0);
    let style = |kind, id, parent: &str, props: &str| {
        let base = if parent.is_empty() { String::new() } else { format!(r#"<w:basedOn w:val="{parent}"/>"#) };
        format!(r#"<w:style w:type="{kind}" w:styleId="{id}"><w:name w:val="{id}"/>{base}<w:rPr>{props}</w:rPr></w:style>"#)
    };
    let styles = style("paragraph", "Normal", "", "")
        + &style("paragraph", "ParaOn", "Normal", &on)
        + &style("paragraph", "ParaCancel", "ParaOn", &on)
        + &style("paragraph", "ParaKeep", "ParaOn", &off)
        + &style("character", "CharOn", "", &format!("{on}<w:dstrike/><w:noProof/>"))
        + &style("character", "CharCancel", "CharOn", &on)
        + &style("character", "CharKeep", "CharOn", &format!("{off}<w:dstrike w:val=\"0\"/><w:noProof w:val=\"0\"/>"));
    let cases = [
        ("Normal", "CharCancel", "", false, true),
        ("Normal", "CharKeep", "", true, false),
        ("ParaCancel", "", "", false, false),
        ("ParaKeep", "", "", true, false),
        ("ParaOn", "CharOn", "", false, true),
        ("ParaOn", "CharCancel", "", true, true),
        ("Normal", "CharCancel", on.as_str(), true, true),
        ("Normal", "CharKeep", off.as_str(), false, false),
    ];
    let body = cases.iter().map(|(p, c, direct, _, _)| style_paragraph(p, c, direct, "Text")).collect::<String>();
    let doc = wordcraft_docx::read(&style_fixture(&styles, &body)).unwrap();
    assert_eq!(doc.body.len(), cases.len());
    for (block, (_, _, _, expected, absolute)) in doc.body.iter().zip(cases) {
        let p = block.as_para().unwrap();
        let rc = doc.styles.resolve_char(p.props.style.as_deref(), &p.runs[0].props);
        assert_eq!(toggles(&rc), [expected; 10]);
        assert_eq!((rc.double_strike, rc.no_proof), (absolute, absolute), "non-toggle properties keep absolute style semantics");
    }
}

#[test]
fn docx_repeated_bold_italic_style_toggles_match_regular_literal_ink() {
    let styles = r#"<w:style w:type="paragraph" w:styleId="Normal" w:default="1"><w:name w:val="Normal"/></w:style><w:style w:type="character" w:styleId="Base"><w:name w:val="Base"/><w:rPr><w:b/><w:i/></w:rPr></w:style><w:style w:type="character" w:styleId="Cancel"><w:name w:val="Cancel"/><w:basedOn w:val="Base"/><w:rPr><w:b/><w:i/></w:rPr></w:style>"#;
    let input = style_fixture(styles, &style_paragraph("", "Cancel", "", "Ordinary body text"));
    let reference = style_fixture(styles, &style_paragraph("", "", r#"<w:b w:val="0"/><w:i w:val="0"/>"#, "Ordinary body text"));
    assert_style_pixels(&input, &reference);
}

#[test]
fn generic_model_styles_and_direct_formatting_keep_absolute_semantics() {
    let mut sheet = StyleSheet::empty();
    for (id, parent, value) in [("Base", None, true), ("On", Some("Base"), true), ("Off", Some("Base"), false)] {
        sheet.upsert(Style { id: id.into(), kind: StyleKind::Character, based_on: parent.map(str::to_string),
            chr: CharProps { bold: Some(value), italic: Some(value), ..Default::default() }, ..Default::default() });
    }
    for (id, expected) in [("On", true), ("Off", false)] {
        let props = CharProps { style: Some(id.into()), ..Default::default() };
        let rc = sheet.resolve_char(None, &props);
        assert_eq!((rc.bold, rc.italic), (expected, expected));
        let direct = props.overlaid(&CharProps { bold: Some(!expected), italic: Some(!expected), ..Default::default() });
        let rc = sheet.resolve_char(None, &direct);
        assert_eq!((rc.bold, rc.italic), (!expected, !expected));
    }
}
