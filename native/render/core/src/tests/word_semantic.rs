use super::*;
use wordcraft_doc::Rgb;

fn fixture(properties: &str, background: &str) -> Vec<u8> {
    let properties = if properties.contains("<w:color") { properties.to_owned() }
        else { format!(r#"<w:color w:val="000000"/>{properties}"#) };
    let body = format!(r#"<?xml version="1.0" encoding="UTF-8"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
 xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
 xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
 xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
 xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture">
{background}<w:body><w:p><w:pPr><w:spacing w:before="0" w:after="0"/></w:pPr>
<w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/>
<w:sz w:val="60"/>{properties}</w:rPr>
<w:t>MMMM semantic ink across tile boundaries</w:t></w:r></w:p>
<w:sectPr><w:pgSz w:w="12240" w:h="15840"/>
<w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>
</w:body></w:document>"#);
    rewrite_parts(include_bytes!("../../../../../app/src/androidTest/assets/office/sample.docx"), |name, data| {
        if name == "word/document.xml" { body.as_bytes().to_vec() } else { data }
    })
}

fn rgba(page: &Page) -> image::RgbaImage {
    image::load_from_memory(&page.data).unwrap().into_rgba8()
}

fn palette() -> WordReaderPalette {
    WordReaderPalette { paper: Rgb(0, 0, 0), body: Rgb(238, 238, 238) }
}

#[test]
fn word_semantic_full_and_tiles_share_paper_ink_and_selection() {
    let input = fixture("", "");
    for side in [792, 1584] {
        let authored = render(&input, 1, 0, side, || false).unwrap();
        let source = rgba(&authored);
        for colors in [palette(), WordReaderPalette { paper: Rgb(9, 16, 24), body: Rgb(238, 230, 219) }] {
            let result = render_word_display(&input, 0, side, colors, || false).unwrap();
            assert!(result.semantic_applied);
            let full = rgba(&result.page);
            assert_eq!(full.dimensions(), source.dimensions());
            let Rgb(r, g, b) = colors.paper;
            let paper = [r, g, b, 255];
            let Rgb(r, g, b) = colors.body;
            let ink = [r, g, b, 255];
            assert_eq!(full.get_pixel(8, 8).0, paper);
            let mut interiors = 0;
            for (x, y, pixel) in source.enumerate_pixels() {
                if pixel.0 == [0, 0, 0, 255] {
                    interiors += 1;
                    assert_eq!(full.get_pixel(x, y).0, ink, "opaque source glyph at {x},{y}");
                }
            }
            assert!(interiors > 100);
            if side == 1584 {
                let before = authored.page_text.as_ref().unwrap();
                let after = result.page.page_text.as_ref().unwrap();
                assert_eq!(before.text, after.text);
                assert_eq!(before.complete, after.complete);
                for (a, b) in [(&before.boxes, &after.boxes), (&before.glyphs, &after.glyphs)] {
                    assert_eq!(a.len(), b.len());
                    for (a, b) in a.iter().zip(b) {
                        assert_eq!((a.start, a.end, a.bounds, a.resolved_rtl),
                            (b.start, b.end, b.bounds, b.resolved_rtl));
                    }
                }
            }
            for x in [64u32, 192, 320] {
                let y = 64u32;
                let region = Region { left: f64::from(x) / f64::from(full.width()),
                    top: f64::from(y) / f64::from(full.height()),
                    right: f64::from(x + 256) / f64::from(full.width()),
                    bottom: f64::from(y + 192) / f64::from(full.height()), width: 256, height: 192 };
                let detail = render_word_region_display(&input, 0, region, colors, || false).unwrap();
                assert!(detail.semantic_applied);
                let expected = image::imageops::crop_imm(&full, x, y, 256, 192).to_image();
                assert_exact_pixels(rgba(&detail.page).as_raw(), expected.as_raw(), format!("side={side} x={x}"));
            }
        }
    }
}

#[test]
fn word_semantic_highlights_colored_runs_and_page_color_keep_every_crop_authored() {
    for (properties, background) in [
        (r#"<w:highlight w:val="yellow"/>"#, ""),
        (r#"<w:shd w:val="clear" w:fill="FFFFFF"/>"#, ""),
        (r#"<w:color w:val="0044CC"/>"#, ""),
        ("", r#"<w:background w:color="FFFFEE"/>"#),
    ] {
        let input = fixture(properties, background);
        let original = render(&input, 1, 0, 792, || false).unwrap();
        let result = render_word_display(&input, 0, 792, palette(), || false).unwrap();
        assert!(!result.semantic_applied);
        assert_exact_pixels(rgba(&result.page).as_raw(), rgba(&original).as_raw(), properties);
        // This blank region excludes every highlighted or colored glyph.
        let region = Region { left: 0.5, top: 0.5, right: 0.75, bottom: 0.75, width: 256, height: 256 };
        let original = render_region(&input, 1, 0, region, || false).unwrap();
        let result = render_word_region_display(&input, 0, region, palette(), || false).unwrap();
        assert!(!result.semantic_applied);
        assert_exact_pixels(rgba(&result.page).as_raw(), rgba(&original).as_raw(), "unsupported content outside crop");
    }
}

fn image_fixture(header: bool) -> Vec<u8> {
    image_fixture_encoded(header, image::ImageFormat::Png)
}

#[test]
fn word_inline_picture_separates_text_in_page_and_point_selection() {
    let base = image_fixture(false);
    let prefix = "MMMM semantic ink across tile boundaries\n";
    let left_word = "Wi😀a\u{301}";
    for (left, right, separator, right_start) in [
        (left_word, "RIGHT", " ", Some(48)),
        ("Wi😀a\u{301} ", "RIGHT", " ", Some(48)),
        (left_word, " RIGHT", " ", Some(48)),
        ("", "RIGHT", "", Some(41)),
        (left_word, "", "", None),
    ] {
        let run = |text: &str| if text.is_empty() { String::new() } else {
            format!(r#"<w:r><w:t xml:space="preserve">{text}</w:t></w:r>"#)
        };
        let input = rewrite_parts(&base, |name, bytes| {
            if name != "word/document.xml" { return bytes; }
            let xml = String::from_utf8(bytes).unwrap();
            let start = "<w:p><w:r><w:drawing>";
            let end = "</w:drawing></w:r></w:p>";
            assert_eq!(xml.matches(start).count(), 1);
            assert_eq!(xml.matches(end).count(), 1);
            xml.replace(start, &format!("<w:p>{}<w:r><w:drawing>", run(left)))
                .replace(end, &format!("</w:drawing></w:r>{}</w:p>", run(right))).into_bytes()
        });
        let (page, pages) = page_text(&input, 1, 0, || false).unwrap();
        assert!(page.complete);
        let expected = format!("{prefix}{}{separator}{}", left.trim_end(), right.trim_start());
        assert_eq!(page.text, expected);
        let prefix_units = prefix.encode_utf16().count() as u32;
        let first = page.glyphs.iter().find(|g| g.start >= prefix_units).unwrap();
        let last = page.glyphs.last().unwrap();
        let points = [first, last].map(|g|
            [f64::from(g.bounds[0] + g.bounds[2]) / 2.0, f64::from(g.bounds[1] + g.bounds[3]) / 2.0]);
        let (point, _) = page_selection(&input, 1, 0, points, || false).unwrap();
        assert_eq!(point.origin, 0);
        assert_eq!(point.page.text, page.text);
        assert_eq!(selected_words(&point.page), selected_words(&page));
        for text in [&page, &point.page] {
            if !left.is_empty() {
                assert!(text.glyphs.iter().any(|g| (g.start, g.end) == (43, 45)),
                    "The supplementary glyph must occupy two UTF-16 units");
            }
            if let Some(start) = right_start {
                assert!(text.boxes.iter().any(|b| (b.start, b.end) == (start, start + 5)),
                    "RIGHT must begin at UTF-16 offset {start}");
                assert!(text.glyphs.iter().any(|g| (g.start, g.end) == (start, start + 1)));
            }
        }
        if left == left_word && right == "RIGHT" {
            let gap = 47;
            for text in [&page, &point.page] {
                assert!(text.glyphs.iter().all(|g| g.start > gap || g.end <= gap));
                assert!(text.boxes.iter().all(|b| b.start > gap || b.end <= gap));
            }
            let authored = render(&input, 1, 0, 1584, || false).unwrap();
            let dark = render_word_display(&input, 0, 1584, palette(), || false).unwrap();
            let (printed, _) = render_word_print(&input, 0, 1584, 1584, || false).unwrap();
            assert!(printed.data == authored.data, "Print retains authored page pixels");
            let original_pixels = rgba(&authored);
            let dark_pixels = rgba(&dark.page);
            assert_eq!(original_pixels.dimensions(), dark_pixels.dimensions());
            let mut green = 0;
            for (x, y, pixel) in original_pixels.enumerate_pixels() {
                if pixel.0 == [10, 200, 30, 255] {
                    assert_eq!(dark_pixels.get_pixel(x, y), pixel);
                    green += 1;
                }
            }
            assert!(green > 100, "The same inline picture must be present in both render paths");
            assert_eq!(selection::wire(Ok(dark.page.page_text.unwrap()), 0, pages),
                selection::wire(Ok(page), 0, pages));
        }
    }
}

#[test]
fn word_inline_picture_separates_text_across_same_paragraph_columns() {
    use wordcraft_doc::para::OBJ;
    use wordcraft_layout::para::{ClKind, LineEnd};
    use wordcraft_layout::Placed;

    let base = image_fixture(false);
    let left = "Wi😀a\u{301}";
    let right = "RIGHT";
    let authored = format!("{left}{OBJ}{right}");
    let expected = format!("{left} {right}");
    let run = |text: &str, size| format!(r#"<w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:sz w:val="{size}"/></w:rPr><w:t>{text}</w:t></w:r>"#);
    // Two 116pt columns, each with room for one 100pt line. Vary the run
    // sizes to force a soft wrap immediately before or after the 72pt picture.
    for (left_size, right_size, picture_in_second_column) in [(20, 48, false), (64, 24, true)] {
        let input = rewrite_parts(&base, |name, bytes| {
            if name != "word/document.xml" { return bytes; }
            let mut xml = String::from_utf8(bytes).unwrap();
            let (_, drawing) = xml.split_once("<w:drawing>").unwrap();
            let (drawing, _) = drawing.split_once("</w:drawing>").unwrap();
            let body = format!(r#"<w:p><w:pPr><w:keepNext w:val="0"/><w:keepLines w:val="0"/><w:widowControl w:val="0"/><w:spacing w:before="0" w:after="0" w:line="2000" w:lineRule="exact"/></w:pPr>{}<w:r><w:drawing>{drawing}</w:drawing></w:r>{}</w:p>
<w:sectPr><w:pgSz w:w="5240" w:h="3000" w:orient="landscape"/><w:pgMar w:top="200" w:right="200" w:bottom="200" w:left="200" w:header="100" w:footer="100" w:gutter="0"/>
<w:cols w:num="2" w:space="200"/></w:sectPr>"#, run(left, left_size), run(right, right_size));
            let start = xml.find("<w:body>").unwrap() + "<w:body>".len();
            let end = xml.find("</w:body>").unwrap();
            xml.replace_range(start..end, &body);
            xml.into_bytes()
        });
        let (doc, layout) = crate::read_word_layout(&input, &mut || Ok(())).unwrap();
        assert_eq!(layout.pages.len(), 1);
        let fragments: Vec<_> = layout.pages[0].items.iter().filter_map(|item| {
            let Placed::Lines { story, path, para, l0, l1, x, .. } = item else { return None; };
            if doc.para(*story, path)?.text != authored { return None; }
            assert_eq!(*l1, *l0 + 1, "Expected one line in each column");
            let line = &para.lines[*l0];
            let has_picture = para.clusters[line.c0..line.c1].iter().any(|cluster|
                matches!(cluster.kind, ClKind::Object(_)) && cluster.start == left.len() && cluster.adv > 0.0);
            Some((*x, line, has_picture))
        }).collect();
        let [(first_x, first, first_picture), (second_x, second, second_picture)] = fragments.as_slice()
            else { panic!("Expected two placed fragments of the authored paragraph"); };
        assert!(first_x < second_x, "Fragments must occupy distinct columns on the same page");
        assert_eq!(first.end, LineEnd::Wrap);
        assert_eq!((*first_picture, *second_picture), (!picture_in_second_column, picture_in_second_column));
        let split = left.len() + if picture_in_second_column { 0 } else { OBJ.len_utf8() };
        assert_eq!((first.stop, second.start), (split, split));

        let (page, pages) = page_text(&input, 1, 0, || false).unwrap();
        assert_eq!(pages, 1);
        assert!(page.complete);
        assert_eq!(page.text, expected);
        assert_eq!(selected_words(&page), [left, right]);
        let points = [&page.boxes[0], &page.boxes[1]].map(|word|
            [f64::from(word.bounds[0] + word.bounds[2]) / 2.0, f64::from(word.bounds[1] + word.bounds[3]) / 2.0]);
        let (context, _) = page_selection(&input, 1, 0, points, || false).unwrap();
        assert_eq!(context.origin, 0);
        assert_eq!(context.page.text, expected);
        assert_eq!(selected_words(&context.page), [left, right]);
        assert_eq!((context.page.boxes[1].start, context.page.boxes[1].end), (7, 12));
    }
}

fn image_fixture_encoded(header: bool, format: image::ImageFormat) -> Vec<u8> {
    let base = fixture("", "");
    let (extension, mime) = if format == image::ImageFormat::Jpeg { ("jpeg", "image/jpeg") }
        else { ("png", "image/png") };
    let media = format!("media/semantic.{extension}");
    let picture = r#"<w:p><w:r><w:drawing><wp:inline>
<wp:extent cx="914400" cy="914400"/><wp:docPr id="30" name="Original picture"/>
<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture">
<pic:pic><pic:nvPicPr><pic:cNvPr id="30" name="Original picture"/><pic:cNvPicPr/></pic:nvPicPr>
<pic:blipFill><a:blip r:embed="rIdSemanticPicture"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>
<pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="914400" cy="914400"/></a:xfrm>
<a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic>
</a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>"#;
    let edited = rewrite_parts(&base, |name, data| {
        if name == "word/document.xml" {
            let replacement = if header {
                r#"<w:sectPr><w:headerReference w:type="default" r:id="rIdSemanticHeader"/>"#.to_owned()
            } else { format!("{picture}<w:sectPr>") };
            String::from_utf8(data).unwrap().replace("<w:sectPr>", &replacement).into_bytes()
        } else if name == "word/_rels/document.xml.rels" {
            String::from_utf8(data).unwrap().replace("</Relationships>",
                &format!(r#"<Relationship Id="rIdSemanticPicture" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="{media}"/><Relationship Id="rIdSemanticHeader" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="header1.xml"/></Relationships>"#)).into_bytes()
        } else if name == "[Content_Types].xml" {
            String::from_utf8(data).unwrap().replace("</Types>",
                &format!(r#"<Override PartName="/word/{media}" ContentType="{mime}"/><Override PartName="/word/header1.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml"/></Types>"#)).into_bytes()
        } else { data }
    });
    let mut source = zip::ZipArchive::new(Cursor::new(edited)).unwrap();
    let mut output = zip::ZipWriter::new(Cursor::new(Vec::new()));
    for index in 0..source.len() {
        let mut file = source.by_index(index).unwrap();
        output.start_file(file.name().unwrap(), SimpleFileOptions::default()).unwrap();
        std::io::copy(&mut file, &mut output).unwrap();
    }
    let header_xml = format!(r#"<w:hdr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
 xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
 xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
 xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
 xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture">{picture}</w:hdr>"#);
    output.start_file("word/header1.xml", SimpleFileOptions::default()).unwrap();
    output.write_all(header_xml.as_bytes()).unwrap();
    output.start_file("word/_rels/header1.xml.rels", SimpleFileOptions::default()).unwrap();
    let relationships = format!(r#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rIdSemanticPicture" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="{media}"/></Relationships>"#);
    output.write_all(relationships.as_bytes()).unwrap();
    output.start_file(format!("word/{media}"), SimpleFileOptions::default()).unwrap();
    let mut image = image::RgbaImage::from_pixel(32, 32, image::Rgba([255, 255, 255, 255]));
    for y in 4..28 { for x in 4..28 { image.put_pixel(x, y, image::Rgba([10, 200, 30, 255])); } }
    let mut encoded = Cursor::new(Vec::new());
    let image = image::DynamicImage::ImageRgba8(image);
    if format == image::ImageFormat::Jpeg {
        image.to_rgb8().write_to(&mut encoded, format).unwrap();
    } else {
        image.write_to(&mut encoded, format).unwrap();
    }
    output.write_all(encoded.get_ref()).unwrap();
    output.finish().unwrap().into_inner()
}

#[test]
fn word_semantic_image_page_falls_back_even_when_picture_is_outside_detail() {
    for header in [false, true] {
        let input = if header { image_fixture(true) } else { translucent_picture_fixture() };
        for side in [792, 1584] {
            let authored = render(&input, 1, 0, side, || false).unwrap();
            let expected = rgba(&authored);
            assert!(expected.pixels().filter(|pixel| pixel.0 == [10, 200, 30, 255]).count() > 100);
            let result = render_word_display(&input, 0, side, palette(), || false).unwrap();
            assert!(!result.semantic_applied);
            assert_exact_pixels(rgba(&result.page).as_raw(), expected.as_raw(), "image page and white rim");
        }
        let region = Region { left: 0.5, top: 0.5, right: 0.75, bottom: 0.75, width: 256, height: 256 };
        let authored = render_region(&input, 1, 0, region, || false).unwrap();
        let result = render_word_region_display(&input, 0, region, palette(), || false).unwrap();
        assert!(!result.semantic_applied);
        assert_exact_pixels(rgba(&result.page).as_raw(), rgba(&authored).as_raw(), "image outside detail");
    }
}

#[test]
fn word_semantic_cancellation_and_later_authored_print_keep_the_original_contract() {
    let input = fixture("", "");
    let before = render_word_print(&input, 0, 792, 792, || false).unwrap();
    assert_eq!(render_word_display(&input, 0, 792, palette(), || true).err().as_deref(), Some("CANCELLED"));
    assert!(render_word_display(&input, 0, 792, palette(), || false).unwrap().semantic_applied);
    let after = render_word_print(&input, 0, 792, 792, || false).unwrap();
    assert_eq!(before.0.data, after.0.data);
    assert_eq!(before.1, after.1);
    let original = render(&input, 1, 0, 792, || false).unwrap();
    assert_eq!(rgba(&original).get_pixel(8, 8).0, [255, 255, 255, 255]);
}


// Compare the complete real native receipts, not a second selection/copy implementation.
#[derive(PartialEq, Eq)]
struct AuthoredWordContract {
    png: Vec<u8>,
    region_png: Vec<u8>,
    print_png: Vec<u8>,
    print_text: Option<Vec<u8>>,
    page_text: Vec<u8>,
    selection: Vec<u8>,
}

fn word_contract_region() -> Region {
    Region { left: 0.5, top: 0.5, right: 0.75, bottom: 0.75, width: 64, height: 64 }
}

fn word_contract_points(input: &[u8]) -> [[f64; 2]; 2] {
    let (text, _) = page_text(input, 1, 0, || false).unwrap();
    let center = |b: &selection::TextBox| {
        [f64::from(b.bounds[0] + b.bounds[2]) / 2.0,
         f64::from(b.bounds[1] + b.bounds[3]) / 2.0]
    };
    let points = [center(text.boxes.first().expect("Measured first word")),
        center(text.boxes.last().expect("Measured last word"))];
    assert_ne!(points[0], points[1], "Exercise a nonempty multiword selection");
    assert!(points.iter().flatten().all(|v| v.is_finite() && (0.0..=1.0).contains(v)));
    points
}

fn authored_word_contract(input: &[u8], points: [[f64; 2]; 2]) -> AuthoredWordContract {
    let mut original = render(input, 1, 0, 1584, || false).unwrap();
    assert_eq!(original.format, 1);
    let (text, pages) = page_text(input, 1, 0, || false).unwrap();
    assert_eq!(pages, original.pages);
    assert!(text.complete && !text.text.is_empty() && !text.glyphs.is_empty());
    let text_wire = selection::wire(Ok(text), 0, pages);
    assert_eq!(selection::wire(Ok(original.page_text.take().expect("Full-page selection metadata")),
        0, original.pages), text_wire, "Raster and standalone text must share geometry");
    let (context, selected_pages) = page_selection(input, 1, 0, points, || false).unwrap();
    assert_eq!(selected_pages, pages);
    assert!(!context.page.text.is_empty() && !context.page.boxes.is_empty());
    let selected = selection::context_wire(Ok(context), 0, selected_pages);
    let (printed, receipt) = render_word_print(input, 0, 1584, 1584, || false).unwrap();
    assert_eq!(printed.format, 1);
    AuthoredWordContract {
        png: original.data,
        region_png: render_region(input, 1, 0, word_contract_region(), || false).unwrap().data,
        print_png: printed.data,
        print_text: receipt,
        page_text: text_wire,
        selection: selected,
    }
}

#[test]
fn unresolved_docx_gradient_declines_blank_detail_and_fit() {
    let gradient = r##"<w:background w:color="auto"><v:background xmlns:v="urn:schemas-microsoft-com:vml" fillcolor="#336699">
        <v:fill type="gradient" color2="#eecc66"/></v:background></w:background>"##;
    for (background, eligible) in [(gradient, false), ("", true)] {
        let input = fixture("", background);
        let points = word_contract_points(&input);
        let before = authored_word_contract(&input, points);
        assert!(!before.print_text.as_ref().expect("Print text receipt").is_empty());
        let detail = render_word_region_display(&input, 0, word_contract_region(), palette(), || false).unwrap();
        let full = render_word_display(&input, 0, 1584, palette(), || false).unwrap();
        assert_eq!(detail.semantic_applied, eligible);
        assert_eq!(full.semantic_applied, eligible);
        let original_detail = image::load_from_memory(&before.region_png).unwrap().into_rgba8();
        let original_full = image::load_from_memory(&before.png).unwrap().into_rgba8();
        let tile = rgba(&detail.page);
        let fit = rgba(&full.page);
        assert_eq!(tile.dimensions(), original_detail.dimensions());
        assert_eq!(fit.dimensions(), original_full.dimensions());
        assert!(original_detail.pixels().all(|pixel| pixel.0 == [255; 4]));
        if eligible {
            assert!(tile.pixels().all(|pixel| pixel.0 == [0, 0, 0, 255]));
            assert_eq!(fit.get_pixel(8, 8).0, [0, 0, 0, 255]);
            let (x, y, _) = original_full.enumerate_pixels().find(|(_, _, p)| p.0 == [0, 0, 0, 255])
                .expect("An opaque authored glyph pixel");
            assert_eq!(fit.get_pixel(x, y).0, [238, 238, 238, 255]);
        } else {
            assert_exact_pixels(tile.as_raw(), original_detail.as_raw(), "gradient blank detail");
            assert_exact_pixels(fit.as_raw(), original_full.as_raw(), "gradient fit");
        }
        assert_eq!(selection::wire(Ok(full.page.page_text.unwrap()), 0, full.page.pages), before.page_text);
        assert!(authored_word_contract(&input, points) == before, "Authored raster/print/text/selection changed");
    }
}

#[test]
fn docx_background_distinguishes_explicit_white_from_default_and_disabled_fill() {
    for (vml, unresolved) in [
        ("", false),
        ("<v:background><v:fill/></v:background>", false),
        (r#"<v:background><v:fill type="solid"/></v:background>"#, false),
        (r##"<v:background><v:fill color="#fff"/></v:background>"##, true),
        (r#"<v:background filled=" F "><v:fill type="gradient"/></v:background>"#, false),
        (r#"<v:background><v:fill on=" FaLsE " type="gradient"/></v:background>"#, false),
        (r#"<v:background><v:fill on="0" type="gradient"/></v:background>"#, false),
    ] {
        let background = format!(r#"<w:background w:color="auto" xmlns:v="urn:schemas-microsoft-com:vml">{vml}</w:background>"#);
        let doc = wordcraft_docx::read_for_rendering(&fixture("", &background)).unwrap();
        assert_eq!(doc.missing_pictures.unresolved_docx_background_fill, unresolved, "{vml}");
    }
}

#[test]
fn word_semantic_palette_order_and_cancellation_preserve_authored_export_and_selection() {
    let input = fixture("", "");
    let points = word_contract_points(&input);
    let before = authored_word_contract(&input, points);
    assert!(!before.print_text.as_ref().expect("Ordinary text must supply a print receipt").is_empty());
    let colors = [palette(), WordReaderPalette { paper: Rgb(9, 16, 24), body: Rgb(238, 230, 219) }];
    for order in [[0usize, 1], [1, 0]] {
        for index in order {
            let colors = colors[index];
            let region = word_contract_region();
            // Exercise both command orders with successful full and regional semantic requests.
            let (full, detail) = if order[0] == 0 {
                let full = render_word_display(&input, 0, 1584, colors, || false).unwrap();
                let detail = render_word_region_display(&input, 0, region, colors, || false).unwrap();
                (full, detail)
            } else {
                let detail = render_word_region_display(&input, 0, region, colors, || false).unwrap();
                let full = render_word_display(&input, 0, 1584, colors, || false).unwrap();
                (full, detail)
            };
            assert!(full.semantic_applied && detail.semantic_applied);
            let Rgb(r, g, b) = colors.paper;
            assert_eq!(rgba(&full.page).get_pixel(8, 8).0, [r, g, b, 255]);
            assert_eq!(rgba(&detail.page).get_pixel(8, 8).0, [r, g, b, 255]);
            assert!(full.page.data != before.png, "Semantic full PNG must differ from authored");
            assert!(detail.page.data != before.region_png, "Semantic region PNG must differ from authored");
            assert_eq!(selection::wire(Ok(full.page.page_text.unwrap()), 0, full.page.pages),
                before.page_text, "Semantic pixels retain the exact canonical text receipt");
            drop(detail);
            assert!(authored_word_contract(&input, points) == before,
                "Successful semantic request must not change authored PNG/print/text/selection");
        }
        // Cancellation is not an authored fallback or a successful semantic admission.
        // Existing renderer-level tests cover late cancellation; these cover API isolation.
        assert_eq!(render_word_display(&input, 0, 1584, colors[order[0]], || true)
            .err().as_deref(), Some("CANCELLED"));
        assert_eq!(render_word_region_display(&input, 0, word_contract_region(), colors[order[1]], || true)
            .err().as_deref(), Some("CANCELLED"));
        assert!(authored_word_contract(&input, points) == before,
            "Cancelled semantic requests retain original export and selection results");
    }
}

#[test]
fn word_semantic_image_fallback_then_authored_export_and_selection_remain_identical() {
    for header in [false, true] {
        let input = if header { image_fixture(true) } else { translucent_picture_fixture() };
        let points = word_contract_points(&input);
        let before = authored_word_contract(&input, points);
        for colors in [palette(), WordReaderPalette { paper: Rgb(9, 16, 24), body: Rgb(238, 230, 219) }] {
            let full = render_word_display(&input, 0, 1584, colors, || false).unwrap();
            let detail = render_word_region_display(&input, 0, word_contract_region(), colors, || false).unwrap();
            assert!(!full.semantic_applied && !detail.semantic_applied);
            assert!(full.page.data == before.png, "Fallback must retain whole-page authored PNG");
            assert!(detail.page.data == before.region_png, "Off-picture crop remains authored");
            assert_eq!(selection::wire(Ok(full.page.page_text.unwrap()), 0, full.page.pages), before.page_text);
            drop(detail);
            assert!(authored_word_contract(&input, points) == before,
                "Fallback must not affect subsequent original PNG/print/text/selection");
        }
    }
}

fn with_colored_heading(base: &[u8], color: &str) -> Vec<u8> {
    rewrite_parts(base, |name, bytes| {
        if name != "word/document.xml" { return bytes; }
        let xml = String::from_utf8(bytes).unwrap();
        let heading = r#"<w:p><w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/><w:color w:val="00847E"/><w:sz w:val="60"/></w:rPr><w:t>MMMM teal heading</w:t></w:r></w:p>"#;
        let heading = heading.replace("00847E", color);
        xml.replace("<w:body>", &format!("<w:body>{heading}")).into_bytes()
    })
}

#[test]
fn word_mixed_heading_keeps_authored_color_and_original_contract() {
    let input = with_colored_heading(&fixture("", ""), "00847E");
    let points = word_contract_points(&input);
    let before = authored_word_contract(&input, points);
    let original = image::load_from_memory(&before.png).unwrap().into_rgba8();
    let full = render_word_display(&input, 0, 1584, palette(), || false).unwrap();
    assert!(full.semantic_applied);
    let dark = rgba(&full.page);
    assert_eq!(dark.dimensions(), original.dimensions());
    assert_eq!(dark.get_pixel(8, 8).0, [0, 0, 0, 255]);
    let mut heading_pixels = 0;
    let mut body_pixels = 0;
    let mut heading_point = None;
    for (x, y, pixel) in original.enumerate_pixels() {
        match pixel.0 {
            [0, 132, 126, 255] => {
                assert_eq!(dark.get_pixel(x, y), pixel);
                heading_pixels += 1;
                heading_point.get_or_insert((x, y));
            }
            [0, 0, 0, 255] => {
                assert_eq!(dark.get_pixel(x, y).0, [238, 238, 238, 255]);
                body_pixels += 1;
            }
            _ => {}
        }
    }
    assert!(heading_pixels > 100 && body_pixels > 100);
    let (x, y) = heading_point.unwrap();
    let x = x.saturating_sub(16).min(dark.width() - 128);
    let y = y.saturating_sub(16).min(dark.height() - 128);
    let crop = Region { left: f64::from(x) / f64::from(dark.width()),
        top: f64::from(y) / f64::from(dark.height()),
        right: f64::from(x + 128) / f64::from(dark.width()),
        bottom: f64::from(y + 128) / f64::from(dark.height()), width: 128, height: 128 };
    let detail = render_word_region_display(&input, 0, crop, palette(), || false).unwrap();
    assert!(detail.semantic_applied);
    assert_eq!(rgba(&detail.page), image::imageops::crop_imm(&dark, x, y, 128, 128).to_image());
    assert_eq!(selection::wire(Ok(full.page.page_text.unwrap()), 0, full.page.pages), before.page_text);

    // A palette with unreadable body ink declines the whole page even outside the ink.
    let dim = WordReaderPalette { paper: Rgb(32, 32, 32), body: Rgb(40, 40, 40) };
    let region = word_contract_region();
    let fallback = render_word_region_display(&input, 0, region, dim, || false).unwrap();
    assert!(!fallback.semantic_applied);
    assert_eq!(rgba(&fallback.page), image::load_from_memory(&before.region_png).unwrap().into_rgba8());
    assert!(authored_word_contract(&input, points) == before);
}

#[test]
fn eligible_heading_does_not_override_authored_highlight_or_image() {
    for (base, marker) in [
        (fixture(r#"<w:highlight w:val="yellow"/>"#, ""), [255, 255, 0, 255]),
        (image_fixture(false), [10, 200, 30, 255]),
    ] {
        let input = with_colored_heading(&base, "00847E");
        let original = render(&input, 1, 0, 792, || false).unwrap();
        let expected = rgba(&original);
        for ink in [[0, 132, 126, 255], marker] {
            assert!(expected.pixels().filter(|p| p.0 == ink).count() > 20);
        }
        // Request a blank crop first; preflight must still see the other operations.
        let region = word_contract_region();
        let source = render_region(&input, 1, 0, region, || false).unwrap();
        let blank = rgba(&source);
        assert!(blank.pixels().all(|p| p.0 == [255; 4]));
        let detail = render_word_region_display(&input, 0, region, palette(), || false).unwrap();
        assert!(!detail.semantic_applied);
        assert_eq!(rgba(&detail.page), blank);
        let full = render_word_display(&input, 0, 792, palette(), || false).unwrap();
        assert!(!full.semantic_applied);
        assert_eq!(rgba(&full.page), expected);
    }
}

#[test]
fn guide_heading_and_body_adapt_before_raster_for_each_retained_palette() {
    let input = with_colored_heading(&fixture("", ""), "235D75");
    let points = word_contract_points(&input);
    let before = authored_word_contract(&input, points);
    let original = image::load_from_memory(&before.png).unwrap().into_rgba8();
    for (paper, expected) in [(0u8, [76, 123, 142, 255]), (32u8, [100, 141, 158, 255])] {
        let colors = WordReaderPalette { paper: Rgb(paper, paper, paper), body: Rgb(238, 238, 238) };
        let full = render_word_display(&input, 0, 1584, colors, || false).unwrap();
        assert!(full.semantic_applied);
        let painted = rgba(&full.page);
        assert_eq!(original.dimensions(), painted.dimensions());
        assert_eq!(painted.get_pixel(8, 8).0, [paper, paper, paper, 255]);
        let mut heading = Vec::new();
        let mut body_count = 0;
        for (x, y, pixel) in original.enumerate_pixels() {
            if pixel.0 == [35, 93, 117, 255] {
                assert_eq!(painted.get_pixel(x, y).0, expected);
                heading.push((x, y));
            } else if pixel.0 == [0, 0, 0, 255] {
                body_count += 1;
                assert_eq!(painted.get_pixel(x, y).0, [238, 238, 238, 255]);
            }
        }
        assert!(heading.len() > 100 && body_count > 100);
        let (x, y) = heading[heading.len() / 2];
        let left = x.saturating_sub(32).min(painted.width() - 64);
        let top = y.saturating_sub(32).min(painted.height() - 64);
        let region = Region { left: f64::from(left) / f64::from(painted.width()),
            top: f64::from(top) / f64::from(painted.height()),
            right: f64::from(left + 64) / f64::from(painted.width()),
            bottom: f64::from(top + 64) / f64::from(painted.height()), width: 64, height: 64 };
        let detail = render_word_region_display(&input, 0, region, colors, || false).unwrap();
        assert!(detail.semantic_applied);
        assert_eq!(rgba(&detail.page), image::imageops::crop_imm(&painted, left, top, 64, 64).to_image());
        assert_eq!(selection::wire(Ok(full.page.page_text.unwrap()), 0, full.page.pages), before.page_text);
    }
    assert!(authored_word_contract(&input, points) == before);
}

#[test]
fn semantic_text_beside_an_opaque_embedded_picture_preserves_the_picture() {
    let input = image_fixture(false);
    let points = word_contract_points(&input);
    let before = authored_word_contract(&input, points);
    let original = image::load_from_memory(&before.png).unwrap().into_rgba8();
    let full = render_word_display(&input, 0, 1584, palette(), || false).unwrap();
    assert!(full.semantic_applied);
    let painted = rgba(&full.page);
    assert_eq!(original.dimensions(), painted.dimensions());
    assert_eq!(painted.get_pixel(8, 8).0, [0, 0, 0, 255]);

    // This existing fixture's 32px opaque image has a 24px green center and
    // four white pixels on every side. Locate its interior from the authored raster.
    let green = [10, 200, 30, 255];
    let (mut x0, mut y0, mut x1, mut y1) = (original.width(), original.height(), 0, 0);
    let mut black = 0;
    for (x, y, pixel) in original.enumerate_pixels() {
        if pixel.0 == green {
            x0 = x0.min(x); y0 = y0.min(y); x1 = x1.max(x); y1 = y1.max(y);
        } else if pixel.0 == [0, 0, 0, 255] {
            assert_eq!(painted.get_pixel(x,y).0, [238, 238, 238, 255]);
            black += 1;
        }
    }
    assert!(black > 100 && x1 > x0 + 24 && y1 > y0 + 24);
    let (dx, dy) = ((x1 - x0) / 12, (y1 - y0) / 12);
    let (left, top, right, bottom) = (x0-dx, y0-dy, x1+dx+1, y1+dy+1);
    assert_eq!(original.get_pixel(left, top).0, [255; 4]);
    for (x,y) in [(left,(y0+y1)/2), (right-1,(y0+y1)/2), ((x0+x1)/2,top), ((x0+x1)/2,bottom-1)] {
        assert_eq!(painted.get_pixel(x,y).0, [255; 4], "authored image rim");
    }
    let region = Region { left: f64::from(left)/f64::from(original.width()),
        top: f64::from(top)/f64::from(original.height()), right: f64::from(right)/f64::from(original.width()),
        bottom: f64::from(bottom)/f64::from(original.height()), width: right-left, height: bottom-top };
    let expected = image::imageops::crop_imm(&original,left,top,region.width,region.height).to_image();
    assert_eq!(image::imageops::crop_imm(&painted,left,top,region.width,region.height).to_image(), expected);
    // Include the fractional outer edge and adjacent paper. Give the ordinary
    // painter the same authored paper so antialiasing has the same backdrop.
    let dark_source = rewrite_parts(&input, |name, data| {
        if name != "word/document.xml" { return data; }
        String::from_utf8(data).unwrap().replace("<w:body>",
            r#"<w:background w:color="000000"/><w:body>"#).into_bytes()
    });
    let edge = Region {
        left: (f64::from(x0) - 0.3 * f64::from(x1-x0)) / f64::from(original.width()),
        top: f64::from(y0) / f64::from(original.height()),
        right: f64::from(x1) / f64::from(original.width()),
        bottom: f64::from(y1) / f64::from(original.height()), width: 219, height: 223 };
    let reference = rgba(&render_region(&dark_source, 1, 0, edge, || false).unwrap());
    for color in [[0,0,0,255], [255;4], green] {
        assert!(reference.pixels().filter(|p| p.0 == color).count() > 16);
    }
    let detail = render_word_region_display(&input, 0, edge, palette(), || false).unwrap();
    assert!(detail.semantic_applied);
    assert_eq!(rgba(&detail.page), reference);
    for scale in [1, 2] {
        let zoom = Region { width: region.width*scale, height: region.height*scale, ..region };
        let original_tile = render_region(&input, 1, 0, zoom, || false).unwrap();
        let tile = render_word_region_display(&input, 0, zoom, palette(), || false).unwrap();
        assert!(tile.semantic_applied);
        assert_eq!(rgba(&tile.page), rgba(&original_tile));
    }
    assert_eq!(selection::wire(Ok(full.page.page_text.unwrap()), 0, full.page.pages), before.page_text);
    assert!(authored_word_contract(&input, points) == before);
}

#[test]
fn one_translucent_image_pixel_outside_detail_declines_the_entire_page() {
    let input = translucent_picture_fixture();
    let region = word_contract_region();
    let authored = render_region(&input, 1, 0, region, || false).unwrap();
    assert!(rgba(&authored).pixels().all(|pixel| pixel.0 == [255; 4]));
    let tile = render_word_region_display(&input, 0, region, palette(), || false).unwrap();
    assert!(!tile.semantic_applied);
    assert_eq!(rgba(&tile.page), rgba(&authored));
    let original = render(&input, 1, 0, 792, || false).unwrap();
    let full = render_word_display(&input, 0, 792, palette(), || false).unwrap();
    assert!(!full.semantic_applied);
    assert_eq!(rgba(&full.page), rgba(&original));
}

fn translucent_picture_fixture() -> Vec<u8> {
    rewrite_parts(&image_fixture(false), |name, bytes| {
        if name != "word/media/semantic.png" { return bytes; }
        let mut image = image::load_from_memory(&bytes).unwrap().into_rgba8();
        let (w,h) = image.dimensions();
        image.put_pixel(w-1,h-1,image::Rgba([255,255,255,254]));
        let mut png = Cursor::new(Vec::new());
        image.write_to(&mut png,image::ImageFormat::Png).unwrap();
        png.into_inner()
    })
}

#[test]
fn jpeg_detail_with_and_without_the_picture_matches_its_page_decision() {
    let input = image_fixture_encoded(false, image::ImageFormat::Jpeg);
    let original = render(&input, 1, 0, 792, || false).unwrap();
    let source = rgba(&original);
    let (x,y,_) = source.enumerate_pixels().find(|(_,_,p)| p.0[1] > 160 && p.0[0] < 60).unwrap();
    let side = 16;
    let region = Region { left: f64::from(x+4)/f64::from(source.width()),
        top: f64::from(y+4)/f64::from(source.height()), right: f64::from(x+4+side)/f64::from(source.width()),
        bottom: f64::from(y+4+side)/f64::from(source.height()), width: side*3, height: side*3 };
    let off_picture = word_contract_region();
    let blank = render_word_region_display(&input, 0, off_picture, palette(), || false).unwrap();
    assert!(blank.semantic_applied);
    assert!(rgba(&blank.page).pixels().all(|p| p.0 == [0, 0, 0, 255]));
    let full = render_word_display(&input, 0, 792, palette(), || false).unwrap();
    assert!(full.semantic_applied);
    let authored = render_region(&input, 1, 0, region, || false).unwrap();
    let zoom = render_word_region_display(&input, 0, region, palette(), || false).unwrap();
    assert!(zoom.semantic_applied);
    let pixels = rgba(&authored);
    assert!(pixels.pixels().any(|p| p.0[1] > 160 && p.0[0] < 60));
    assert_eq!(rgba(&zoom.page), pixels);
}

#[test]
fn undecodable_inline_picture_does_not_authorize_even_an_empty_detail() {
    let input = rewrite_parts(&image_fixture(false), |name, mut bytes| {
        if name == "word/media/semantic.png" {
            let idat = bytes.windows(4).position(|tag| tag == b"IDAT").unwrap();
            bytes.truncate(idat + 5); // Complete IHDR and IDAT header, incomplete payload.
        }
        bytes
    });
    let region = word_contract_region();
    let ordinary = render_region(&input, 1, 0, region, || false).unwrap();
    let result = render_word_region_display(&input, 0, region, palette(), || false).unwrap();
    assert!(!result.semantic_applied);
    assert_eq!(rgba(&result.page), rgba(&ordinary));
}
