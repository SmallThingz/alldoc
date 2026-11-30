use super::*;
use std::collections::{BTreeMap, HashSet};

fn xml_attributes(xml: &[u8], element: &str) -> Vec<BTreeMap<String, String>> {
    let mut reader = quick_xml::Reader::from_reader(Cursor::new(xml));
    let mut scratch = Vec::new();
    let mut found = Vec::new();
    loop {
        match reader.read_event_into(&mut scratch).unwrap() {
            Event::Start(tag) | Event::Empty(tag) if tag.name().into_inner() == element => {
                found.push(tag.attributes().map(|attribute| {
                    let attribute = attribute.unwrap();
                    (attribute.key.into_inner().to_owned(), attribute.value.into_owned())
                }).collect());
            }
            Event::Eof => return found,
            _ => {}
        }
        scratch.clear();
    }
}

fn read_part<R: std::io::Read + std::io::Seek>(archive: &mut zip::ZipArchive<R>, name: &str) -> Vec<u8> {
    let mut bytes = Vec::new();
    archive.by_name(name).unwrap().read_to_end(&mut bytes).unwrap();
    bytes
}

// BASE's layout/master contain date and slide-number fields. Freeze them to
// their saved literals so the repeated-part raster witness measures authored
// slide content, not a legitimately different occurrence number or clock.
fn literal_occurrence_fields(input: &[u8]) -> Vec<u8> {
    let mut frozen = 0;
    let output = rewrite_parts(input, |name, bytes| {
        if !name.ends_with(".xml") || !(name.starts_with("ppt/slides/")
            || name.starts_with("ppt/slideLayouts/") || name.starts_with("ppt/slideMasters/")) {
            return bytes;
        }
        let mut xml = String::from_utf8(bytes).unwrap();
        while let Some(start) = xml.find("<a:fld ") {
            let open_end = start + xml[start..].find('>').unwrap() + 1;
            let close_start = open_end + xml[open_end..].find("</a:fld>").unwrap();
            let tag = &xml[start..open_end];
            assert!(tag.contains(r#"type="slidenum""#) || tag.contains(r#"type="datetimeFigureOut""#),
                "the owned fixture must contain only the explicitly controlled dynamic fields");
            let body = &xml[open_end..close_start];
            assert!(!body.contains("<a:pPr"), "the fixture field body must also be a valid literal run");
            let literal = format!("<a:r>{body}</a:r>");
            xml.replace_range(start..close_start + "</a:fld>".len(), &literal);
            frozen += 1;
        }
        xml.into_bytes()
    });
    assert!(frozen > 0, "the dynamic-field control must exercise the owned layout/master fields");
    output
}

#[test]
fn pptx_repeated_part_targets_keep_authored_order_and_distinct_occurrence_ids() {
    // This is the same repeated-target construction as the retained 240/1025-slide
    // regression, reduced to the smallest sequence that revisits an earlier part.
    let input = literal_occurrence_fields(&repeated_presentation(3));
    let mut archive = zip::ZipArchive::new(Cursor::new(&input)).unwrap();
    let entries = xml_attributes(&read_part(&mut archive, "ppt/presentation.xml"), "p:sldId");
    assert_eq!(entries.iter().map(|entry| entry["id"].as_str()).collect::<Vec<_>>(),
        ["10000", "10001", "10002"]);
    assert_eq!(entries.iter().map(|entry| entry["r:id"].as_str()).collect::<Vec<_>>(),
        ["rIdStress0", "rIdStress1", "rIdStress2"]);
    let relationships = xml_attributes(&read_part(&mut archive, "ppt/_rels/presentation.xml.rels"), "Relationship");
    let targets: Vec<_> = entries.iter().map(|entry| {
        let matches: Vec<_> = relationships.iter().filter(|rel| rel["Id"] == entry["r:id"]).collect();
        assert_eq!(matches.len(), 1, "each authored relationship identifier is unique");
        assert_eq!(matches[0]["Type"], "http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide");
        matches[0]["Target"].as_str()
    }).collect();
    assert_eq!(targets, ["slides/slide1.xml", "slides/slide2.xml", "slides/slide1.xml"]);
    let pres = deckcraft_pptx::import(&input).unwrap();
    assert_eq!(pres.slides.len(), 3, "a shared physical part must not erase an authored slide occurrence");
    assert_eq!(pres.slides.iter().map(|slide| slide.id).collect::<HashSet<_>>().len(), 3,
        "ordered occurrences need independent presentation identities");
    let mut frames = Vec::new();
    for index in 0..3 {
        let page = render(&input, 2, index, 128, || false).unwrap();
        assert_eq!((page.format, page.page, page.pages), (1, index, 3));
        let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
        assert_eq!(pixels.dimensions(), (page.width, page.height));
        assert!(pixels.pixels().any(|pixel| pixel.0[..3].iter().any(|channel| *channel < 200)));
        frames.push(pixels);
    }
    assert_eq!(frames[0].dimensions(), frames[2].dimensions());
    assert_exact_pixels(frames[0].as_raw(), frames[2].as_raw(), "the first and third occurrences must draw the same authored slide part");
    assert!(frames[0] != frames[1], "the middle occurrence must retain its different authored slide content");
}

// Each occurrence has its own serialized part and relationships. Media, layout
// and theme parts remain shared just as in an ordinary authored presentation.
fn distinct_part_presentation(count: usize) -> Vec<u8> {
    assert!(count >= 2);
    let seed = literal_occurrence_fields(&repeated_presentation(count));
    let mut source = zip::ZipArchive::new(Cursor::new(&seed)).unwrap();
    let slides = [read_part(&mut source, "ppt/slides/slide1.xml"), read_part(&mut source, "ppt/slides/slide2.xml")];
    let relationships = [read_part(&mut source, "ppt/slides/_rels/slide1.xml.rels"), read_part(&mut source, "ppt/slides/_rels/slide2.xml.rels")];
    let mut output = zip::ZipWriter::new(Cursor::new(Vec::new()));
    let options = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
    for index in 0..source.len() {
        let mut part = source.by_index(index).unwrap();
        let name = part.name().unwrap().into_owned();
        if name.starts_with("ppt/slides/") { continue; }
        let mut bytes = Vec::new();
        part.read_to_end(&mut bytes).unwrap();
        if name == "ppt/_rels/presentation.xml.rels" {
            let mut xml = String::from_utf8(bytes).unwrap();
            for occurrence in 0..count {
                let original = format!(r#"<Relationship Id="rIdStress{occurrence}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide{}.xml"/>"#, 1 + occurrence % 2);
                let replacement = original.replace(&format!("slide{}.xml", 1 + occurrence % 2), &format!("slide{}.xml", occurrence + 1));
                assert_eq!(xml.matches(&original).count(), 1);
                xml = xml.replace(&original, &replacement);
            }
            bytes = xml.into_bytes();
        } else if name == "[Content_Types].xml" {
            let extra: String = (3..=count).map(|index| format!(r#"<Override PartName="/ppt/slides/slide{index}.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>"#)).collect();
            let xml = String::from_utf8(bytes).unwrap();
            assert_eq!(xml.matches("</Types>").count(), 1);
            bytes = xml.replace("</Types>", &format!("{extra}</Types>")).into_bytes();
        }
        output.start_file(name, options).unwrap();
        output.write_all(&bytes).unwrap();
    }
    for index in 1..=count {
        let original = (index - 1) % 2;
        output.start_file(format!("ppt/slides/slide{index}.xml"), options).unwrap();
        output.write_all(&slides[original]).unwrap();
        output.start_file(format!("ppt/slides/_rels/slide{index}.xml.rels"), options).unwrap();
        output.write_all(&relationships[original]).unwrap();
    }
    output.finish().unwrap().into_inner()
}

#[test]
fn pptx_240_distinct_slide_parts_render_requested_pages() {
    let input = distinct_part_presentation(240);
    // This distinguishes reader structure limits from page-count acceptance.
    package(&input, 2, &mut || Ok(())).unwrap();
    let mut archive = zip::ZipArchive::new(Cursor::new(&input)).unwrap();
    let entries = xml_attributes(&read_part(&mut archive, "ppt/presentation.xml"), "p:sldId");
    assert_eq!(entries.len(), 240);
    let relationships = xml_attributes(&read_part(&mut archive, "ppt/_rels/presentation.xml.rels"), "Relationship");
    let types = xml_attributes(&read_part(&mut archive, "[Content_Types].xml"), "Override");
    let mut unique_targets = HashSet::new();
    for (index, entry) in entries.iter().enumerate() {
        assert_eq!(entry["id"], (10_000 + index).to_string());
        assert_eq!(entry["r:id"], format!("rIdStress{index}"));
        let expected = format!("slides/slide{}.xml", index + 1);
        let targets: Vec<_> = relationships.iter().filter(|rel| rel["Id"] == entry["r:id"]).collect();
        assert_eq!(targets.len(), 1);
        assert_eq!(targets[0]["Target"], expected);
        assert!(unique_targets.insert(expected.clone()));
        assert!(archive.by_name(&format!("ppt/{expected}")).is_ok());
        assert!(archive.by_name(&format!("ppt/slides/_rels/slide{}.xml.rels", index + 1)).is_ok());
        assert_eq!(types.iter().filter(|entry| entry["PartName"] == format!("/ppt/{expected}")
            && entry["ContentType"] == "application/vnd.openxmlformats-officedocument.presentationml.slide+xml").count(), 1);
    }
    let mut first = None;
    for index in [0, 119, 239] {
        let page = render(&input, 2, index, 128, || false).unwrap();
        assert_eq!((page.format, page.page, page.pages), (1, index, 240));
        assert!(page.width <= 128 && page.height <= 128);
        let pixels = image::load_from_memory(&page.data).unwrap().into_rgba8();
        assert_eq!(pixels.dimensions(), (page.width, page.height));
        assert!(pixels.pixels().any(|pixel| pixel.0[..3].iter().any(|channel| *channel < 200)));
        if index == 0 { first = Some(pixels); }
        else { assert!(first.as_ref().unwrap() != &pixels, "the selected authored slide must be rendered at page {index}"); }
    }
}
