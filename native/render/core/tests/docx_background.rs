use alldoc_render::{Page, Region, WordReaderPalette, render, render_word_display, render_word_region_display};
use std::io::Cursor;
use wordcraft_doc::Rgb;

#[path = "support/office_fixture.rs"]
mod office_fixture;
use office_fixture::{rewrite_parts, word_fixture as fixture};
#[path = "../src/tests/pixel_assertions.rs"]
mod pixel_assertions;
use pixel_assertions::assert_exact_pixels;

fn rgba(page: &Page) -> image::RgbaImage {
    image::load_from_memory(&page.data).unwrap().into_rgba8()
}

fn palette() -> WordReaderPalette {
    WordReaderPalette { paper: Rgb(0, 0, 0), body: Rgb(238, 238, 238) }
}

fn picture_background(background_attrs: &str, fill_attrs: &str) -> Vec<u8> {
    let background = format!(r#"<w:background w:color="auto" xmlns:v="urn:schemas-microsoft-com:vml">
        <v:background {background_attrs}><v:fill type="frame" r:id="rIdPaper" {fill_attrs}/></v:background>
        </w:background>"#);
    // The sample thumbnail is all white. Give it visible ink so erroneously
    // drawing it differs from plain paper in the authored view as well.
    rewrite_parts(&fixture("", &background), |name, bytes| {
        if name == "docProps/thumbnail.jpeg" {
            let mut jpeg = Cursor::new(Vec::new());
            image::RgbImage::from_pixel(8, 8, image::Rgb([10, 200, 30]))
                .write_to(&mut jpeg, image::ImageFormat::Jpeg).unwrap();
            return jpeg.into_inner();
        }
        if name != "word/_rels/document.xml.rels" { return bytes; }
        let rel = r#"<Relationship Id="rIdPaper" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="../docProps/thumbnail.jpeg"/>"#;
        String::from_utf8(bytes).unwrap().replace("</Relationships>", &format!("{rel}</Relationships>")).into_bytes()
    })
}

#[test]
fn docx_picture_background_respects_both_vml_switches() {
    for (container, fill, visible) in [
        ("", "", true),
        (r#"filled="t""#, r#"on="true""#, true),
        (r#"filled=" F ""#, r#"on="t""#, false),
        (r#"filled="t""#, r#"on=" FaLsE ""#, false),
        ("", r#"on="0""#, false),
    ] {
        let input = picture_background(container, fill);
        let doc = wordcraft_docx::read_for_rendering(&input).unwrap();
        assert_eq!(doc.settings.page_picture.as_ref().map(|pic| pic.media.as_str()),
            visible.then_some("thumbnail.jpeg"), "{container}, {fill}");
        assert!(!doc.missing_pictures.unresolved_docx_background_fill);
    }
}

#[test]
fn docx_disabled_picture_uses_plain_paper_in_authored_and_reader_views() {
    let plain = fixture("", "");
    let region = Region { left: 0.5, top: 0.5, right: 0.75, bottom: 0.75, width: 64, height: 64 };
    let full = |input: &[u8]| render_word_display(input, 0, 792, palette(), || false).unwrap();
    let tile = |input: &[u8]| render_word_region_display(input, 0, region, palette(), || false).unwrap();
    let authored = |input: &[u8]| render(input, 1, 0, 792, || false).unwrap();
    let reference = full(&plain);
    let detail = tile(&plain);
    assert!(reference.semantic_applied && detail.semantic_applied);
    assert_eq!(rgba(&reference.page).get_pixel(8, 8).0, [0, 0, 0, 255]);
    let paper = authored(&plain);
    assert_eq!(rgba(&paper).get_pixel(8, 8).0, [255; 4]);

    for (container, fill) in [(r#"filled="f""#, ""), ("", r#"on="0""#)] {
        let input = picture_background(container, fill);
        let actual = full(&input);
        let crop = tile(&input);
        assert!(actual.semantic_applied && crop.semantic_applied);
        assert_exact_pixels(rgba(&actual.page).as_raw(), rgba(&reference.page).as_raw(), "disabled picture, reader");
        assert_exact_pixels(rgba(&crop.page).as_raw(), rgba(&detail.page).as_raw(), "disabled picture, detail");
        assert_exact_pixels(rgba(&authored(&input)).as_raw(), rgba(&paper).as_raw(), "disabled picture, authored");
    }

    let enabled = picture_background("", "");
    let reader = full(&enabled);
    let original = rgba(&authored(&enabled));
    assert!(!reader.semantic_applied);
    assert!(original != rgba(&paper), "enabled JPEG must actually paint");
    assert_exact_pixels(rgba(&reader.page).as_raw(), original.as_raw(), "enabled picture stays authored");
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
