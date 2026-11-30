use super::*;

const MIXED: &[u8] = include_bytes!("fixtures/mixed.pdf");
const SCAN: &[u8] = include_bytes!("fixtures/scan.pdf");
const OFFSCREEN: &[u8] = include_bytes!("fixtures/unsupported-offscreen.pdf");
const PAPER: [u8;3] = [51,0,102];
const INK: [u8;3] = [204,255,153];

fn source_stream(d: &Document) -> &Stream {
    let page = d.get_pages()[&1];
    let id = d.get_dictionary(page).unwrap().get(b"Contents").unwrap().as_reference().unwrap();
    d.get_object(id).unwrap().as_stream().unwrap()
}
fn image(d: &Document) -> &Stream {
    let page = d.get_dictionary(d.get_pages()[&1]).unwrap();
    let id = page.get(b"Resources").unwrap().as_dict().unwrap()
        .get(b"XObject").unwrap().as_dict().unwrap().get(b"Im").unwrap().as_reference().unwrap();
    d.get_object(id).unwrap().as_stream().unwrap()
}
fn different_content(ops: &[u8]) -> Document {
    let mut src = Document::load_mem(MIXED).unwrap();
    let page = src.get_pages()[&1];
    let id = src.add_object(Stream::new(Dictionary::new(),ops.to_vec()));
    src.get_object_mut(page).unwrap().as_dict_mut().unwrap().set("Contents",id);
    src
}

#[test]
fn mixed_preserves_authored_operations_and_image_samples_across_serialization() {
    let src = Document::load_mem(MIXED).unwrap();
    let original = source_stream(&src).content.clone();
    let mut view = prepare_page(&src,0,PAPER,INK).expect("supported mixed page");
    let mut bytes=Vec::new();
    view.save_to(&mut bytes).unwrap();
    let view=Document::load_mem(&bytes).unwrap();
    assert_eq!(view.get_pages().len(),1);
    assert_eq!(image(&view).content,image(&src).content);
    assert_eq!(image(&view).dict.get(b"ColorSpace").unwrap().as_name().unwrap(), b"DeviceRGB");
    let ops = Content::decode_strict(&source_stream(&view).content).unwrap().operations;
    let orig = Content::decode_strict(&original).unwrap().operations;
    let mut expected=vec![rgb("rg",PAPER),Operation::new("re",vec![0.into(),0.into(),128.into(),128.into()]),
        Operation::new("f",vec![]),rgb("rg",INK),rgb("RG",INK)];
    for op in orig {
        expected.push(match op.operator.as_str() {
            "g" if num(&op.operands[0])==Some(1.0) => rgb("rg",PAPER),
            "g" => rgb("rg",INK), "G" => rgb("RG",INK), _ => op,
        });
    }
    // Serialization may change PDF lexical spelling while preserving the operands.
    assert_eq!(Content {operations:ops}.encode().unwrap(),Content {operations:expected}.encode().unwrap());
    assert_eq!(source_stream(&src).content,original);
}

#[test]
fn grain_replaces_both_paper_fills_without_touching_image_or_ink_ops() {
    let source = Document::load_mem(MIXED).unwrap();
    let original_ops = source_stream(&source).content.clone();
    let view = match prepare_page_with_roughness(&source, 0, PAPER, INK, 100) {
        Preparation::Applied(doc) => doc,
        _ => panic!("mixed fixture must admit a textured derivative"),
    };
    let page = view.get_dictionary(view.get_pages()[&1]).unwrap();
    let resources = page.get(b"Resources").unwrap().as_dict().unwrap();
    let pattern_id = resources.get(b"Pattern").unwrap().as_dict().unwrap()
        .get(PAPER_PATTERN_NAME.as_bytes()).unwrap().as_reference().unwrap();
    let pattern = view.get_object(pattern_id).unwrap().as_stream().unwrap();
    assert_eq!(pattern.dict.get(b"XStep").unwrap().as_i64().unwrap(), i64::from(PAPER_TILE_EDGE));
    assert_eq!(pattern.dict.get(b"YStep").unwrap().as_i64().unwrap(), i64::from(PAPER_TILE_EDGE));
    let tile_id = pattern.dict.get(b"Resources").unwrap().as_dict().unwrap()
        .get(b"XObject").unwrap().as_dict().unwrap().get(b"Tile").unwrap().as_reference().unwrap();
    let tile = view.get_object(tile_id).unwrap().as_stream().unwrap();
    assert_eq!(tile.content.len(), (PAPER_TILE_EDGE * PAPER_TILE_EDGE * 3) as usize);
    assert!(tile.content.chunks_exact(3).any(|pixel| pixel != PAPER.as_slice()));
    assert_eq!(image(&view).content, image(&source).content);
    assert_eq!(image(&view).dict, image(&source).dict);

    let textured = Content::decode_strict(&source_stream(&view).content).unwrap().operations;
    let plain = prepare_page(&source, 0, PAPER, INK).unwrap();
    let plain = Content::decode_strict(&source_stream(&plain).content).unwrap().operations;
    let mut actual = Vec::new();
    let mut pattern_count = 0;
    for op in textured {
        match op.operator.as_str() {
            "cs" => assert_eq!(op.operands[0].as_name().unwrap(), b"Pattern"),
            "scn" => {
                assert_eq!(op.operands[0].as_name().unwrap(), PAPER_PATTERN_NAME.as_bytes());
                actual.push(rgb("rg", PAPER));
                pattern_count += 1;
            }
            _ => actual.push(op),
        }
    }
    assert_eq!(pattern_count, 2, "both the synthetic paper and the authored white background must carry grain");
    assert_eq!(Content { operations: actual }.encode().unwrap(), Content { operations: plain }.encode().unwrap());
    assert_eq!(source_stream(&source).content, original_ops);
}

#[test]
fn dark_and_high_contrast_keep_ink_on_a_white_image_authored() {
    let mut src = different_content(b"q 64 0 0 64 16 16 cm /Im Do Q 0 g BT /F 12 Tf 24 40 Td (Label) Tj ET");
    // MIXED's directly stored 2x2 DeviceRGB image, with a white underlay
    // throughout the text. Original black is legible; high-contrast ink is white.
    let id = src.get_dictionary(src.get_pages()[&1]).unwrap().get(b"Resources").unwrap().as_dict().unwrap()
        .get(b"XObject").unwrap().as_dict().unwrap().get(b"Im").unwrap().as_reference().unwrap();
    src.get_object_mut(id).unwrap().as_stream_mut().unwrap().content.fill(255);
    let ops = source_stream(&src).content.clone();
    for ink in [[238; 3], [255; 3]] {
        assert!(matches!(prepare_page_classified(&src, 0, [0; 3], ink), Preparation::UnclassifiedFallback));
    }
    assert_eq!(source_stream(&src).content, ops);
    assert_eq!(image(&src).content.as_slice(), &[255u8; 12]);
}

#[test]
fn first_helvetica_show_can_clear_the_image_horizontally() {
    // Same H, placement, font size and image transforms as the Android matched pair.
    let left = "q 32 0 0 96 80 16 cm /Im Do Q";
    let overlap = "q 96 0 0 96 16 16 cm /Im Do Q";
    let reflected = "q -32 0 0 96 112 16 cm /Im Do Q";
    let prepare = |image: &str, text: &str| {
        let ops = format!("{image} BT /F 16 Tf {text} ET");
        prepare_page(&different_content(ops.as_bytes()), 0, [0; 3], [255; 3])
    };
    let h = "40 48 Td (H) Tj";
    assert!(prepare(left, h).is_some());
    assert!(prepare(reflected, h).is_some());
    assert!(prepare(overlap, h).is_none());
    assert!(prepare(&format!("{overlap} {left}"), h).is_none());
    assert!(prepare(left, "40 48 Td (HH) Tj").is_some());
    // An em per advance would stop at x=80. Helvetica @ advances 1.015 em.
    let wide_run = format!("q 16 0 0 96 81 16 cm /Im Do Q BT /F 1 Tf 0 48 Td ({}W) Tj ET", "@".repeat(79));
    assert!(prepare_page(&different_content(wide_run.as_bytes()), 0, PAPER, INK).is_none());
    // Check separation from the other side and reject contact on either bearing.
    assert!(prepare("q 32 0 0 96 16 16 cm /Im Do Q", "1 0 0 1 72 48 Tm (H) Tj").is_some());
    assert!(prepare(left, "64 48 Td (H) Tj").is_none());
    assert!(prepare("q 32 0 0 96 16 16 cm /Im Do Q", "64 48 Td (H) Tj").is_none());
    for text in [
        "40 48 Td (HHH) Tj",
        "40 48 Td (H) Tj 32 0 Td (H) Tj",
        "40 48 Td (H) Tj (H) Tj",
        "40 48 Td [-3000] TJ (H) Tj",
        "40 48 Td [-3000 (H)] TJ",
        "1 1 0 1 40 48 Tm (H) Tj",
        "40 48 Td <ff> Tj",
    ] {
        assert!(prepare(left, text).is_none(), "{text}");
    }
}

#[test]
fn later_paint_must_clear_every_previously_painted_image() {
    let image = "q 48 0 0 48 64 64 cm /Im Do Q";
    let below = "BT /F 12 Tf 1 0 0 1 12 48 Tm [(First) -40 (second)] TJ ET";
    let prepare = |ops: String| prepare_page(&different_content(ops.as_bytes()), 0, [0; 3], [238; 3]);
    assert!(prepare(format!("{image} {below}")).is_some());
    // Rectangle fills can clear the image on either axis, including signed widths.
    for rect in ["48 72 -16 16 re f", "72 16 16 16 re f"] {
        assert!(prepare(format!("{image} {rect}")).is_some(), "{rect}");
    }
    // A reflected image spans 64..112 too; the lower edge is not its translation.
    let reflected = "q 48 0 0 -48 64 112 cm /Im Do Q";
    assert!(prepare(format!("{reflected} {below}")).is_some());
    assert!(prepare(format!("{reflected} BT /F 12 Tf 70 80 Td (Label) Tj ET")).is_none());
    // The opaque image covers earlier ink in normal PDF paint order.
    assert!(prepare(format!("BT /F 12 Tf 70 72 Td (Label) Tj ET {image}")).is_some());
    for suffix in [
        "BT /F 12 Tf 12 48 Td (First) Tj 0 24 Td [(Label)] TJ ET",
        "BT /F 12 Tf 70 52 Td (Touching band) Tj ET",
        "BT /F 12 Tf 1 1 0 1 12 48 Tm (Tilted) Tj ET",
        "q 1 0 0 1 0 24 cm BT /F 12 Tf 12 48 Td (Shifted) Tj ET Q",
        "BT /F 12 Tf 12 48 Td <ff> Tj ET",
        "q 1 0 0 1 0 0 cm 1 0 0 1 0 0 cm /Im Do Q BT /F 12 Tf 12 48 Td (Unproved) Tj ET",
        "q 4 0 0 4 4 4 cm /Im Do Q BT /F 12 Tf 70 72 Td (On first image) Tj ET",
        "72 72 -16 16 re f",
        "48 72 16 16 re f",
        "q 1 0 0 1 64 0 cm 8 72 16 16 re f Q",
        "8 w 64 72 m 96 72 l S",
    ] {
        assert!(prepare(format!("{image} {suffix}")).is_none(), "{suffix}");
    }
}

#[test]
fn unsupported_anywhere_selects_original_before_any_tile_is_requested() {
    for bytes in [OFFSCREEN,SCAN] {
        assert!(prepare_page(&Document::load_mem(bytes).unwrap(),0,PAPER,INK).is_none());
    }
    for ops in [
        "0 0 4 4 re f /Unknown Do", "q 0 0 4 4 re f", "BT /F 12 Tf 3 Tr (hidden) Tj ET",
        "0 0 4 4 re f 1 g 4 4 2 2 re f", "0 0 m 2 2 l /bad gs S",
        "q 1 0 0 1 2 2 cm 1 g 0 0 128 128 re f Q", "BT (no font) Tj ET",
    ] { assert!(prepare_page(&different_content(ops.as_bytes()),0,PAPER,INK).is_none(),"{ops}"); }
}

#[test]
fn implicit_black_and_restored_black_after_white_graphics_state() {
    let src=different_content(b"q 1 g 0 0 128 128 re f Q BT /F 12 Tf (default ink) Tj ET");
    assert!(prepare_page(&src,0,PAPER,INK).is_some());
    assert!(prepare_page(&src,1,PAPER,INK).is_none());
    let mut masked=Document::load_mem(MIXED).unwrap();
    masked.get_object_mut((5,0)).unwrap().as_stream_mut().unwrap().dict.set("ImageMask",true);
    assert!(prepare_page(&masked,0,PAPER,INK).is_none());
}

fn deflate(instructions: &[u8]) -> Vec<u8> {
    use std::io::Write;
    let mut encoder = flate2::write::ZlibEncoder::new(Vec::new(), flate2::Compression::fast());
    encoder.write_all(instructions).unwrap();
    encoder.finish().unwrap()
}

fn compressed_content(bytes: Vec<u8>) -> Document {
    let mut doc = different_content(&bytes);
    let page = doc.get_pages()[&1];
    let contents = doc.get_dictionary(page).unwrap().get(b"Contents").unwrap().as_reference().unwrap();
    doc.get_object_mut(contents).unwrap().as_stream_mut().unwrap().dict.set("Filter", "FlateDecode");
    doc
}

#[test]
fn raw_and_flate_pages_produce_identical_paint_instructions_and_image_samples() {
    let raw = Document::load_mem(MIXED).unwrap();
    let packed = compressed_content(deflate(&source_stream(&raw).content));
    let expected = prepare_page(&raw, 0, PAPER, INK).unwrap();
    let actual = prepare_page(&packed, 0, PAPER, INK).unwrap();
    assert_eq!(source_stream(&actual).content, source_stream(&expected).content);
    assert_eq!(image(&actual).content, image(&raw).content);
}

#[test]
fn incomplete_corrupt_trailing_and_oversize_content_never_publish_partial_paint() {
    let mut instructions = b"0 0 12 12 re f\n".to_vec();
    instructions.resize(STREAM_LIMIT, b' ');
    let valid = deflate(&instructions);
    assert!(prepare_page(&compressed_content(valid.clone()), 0, PAPER, INK).is_some());
    let truncated = valid[..valid.len()-1].to_vec();
    let mut corrupt = valid.clone();
    *corrupt.last_mut().unwrap() ^= 1;
    let mut trailing = valid;
    trailing.extend_from_slice(&deflate(b"0 0 1 rg"));
    instructions.push(b' ');
    for bytes in [truncated, corrupt, trailing, deflate(&instructions)] {
        assert!(prepare_page(&compressed_content(bytes), 0, PAPER, INK).is_none());
    }
}

#[test]
fn generated_embedded_fonts_and_compressed_images_keep_their_original_resources() {
    for bytes in [include_bytes!("fixtures/truetype.pdf").as_slice(),include_bytes!("fixtures/type0.pdf").as_slice()] {
        let src=Document::load_mem(bytes).unwrap();
        let view=prepare_page(&src,0,PAPER,INK).expect("embedded monochrome font and opaque images");
        let resource=|d:&Document| {
            let page=d.get_dictionary(d.get_pages()[&1]).unwrap();
            let x=page.get(b"Resources").unwrap().as_dict().unwrap().get(b"XObject").unwrap().as_dict().unwrap();
            x.iter().map(|(name, value)| (name.clone(), d.dereference(value).unwrap().1.as_stream().unwrap().content.clone()))
                .collect::<std::collections::BTreeMap<_,_>>()
        };
        assert_eq!(resource(&src),resource(&view));
    }
}

#[test]
fn page_tree_inherits_geometry_and_resources_and_ignores_navigation_metadata() {
    let mut doc=Document::load_mem(MIXED).unwrap();
    let leaf=doc.get_pages()[&1];
    let root=doc.get_dictionary(leaf).unwrap().get(b"Parent").unwrap().as_reference().unwrap();
    let mid=doc.new_object_id();
    let page=doc.get_dictionary_mut(leaf).unwrap();
    let media=page.remove(b"MediaBox").unwrap();
    let resources=page.remove(b"Resources").unwrap();
    page.set("Parent",mid);
    doc.get_dictionary_mut(root).unwrap().set("Kids",vec![Object::Reference(mid)]);
    doc.get_dictionary_mut(root).unwrap().set("Resources",resources);
    doc.objects.insert(mid,Object::Dictionary(dictionary!{"Type"=>"Pages","Count"=>1,"Parent"=>root,
        "Kids"=>vec![Object::Reference(leaf)],"MediaBox"=>media.clone(),"CropBox"=>media}));
    let outline=doc.add_object(dictionary!{"Type"=>"Outlines","Count"=>0});
    let catalog=doc.trailer.get(b"Root").unwrap().as_reference().unwrap();
    doc.get_dictionary_mut(catalog).unwrap().set("Outlines",outline);
    let view=prepare_page(&doc,0,PAPER,INK).unwrap();
    let derived_catalog=view.trailer.get(b"Root").unwrap().as_reference().unwrap();
    assert!(!view.get_dictionary(derived_catalog).unwrap().has(b"Outlines"));
    doc.get_dictionary_mut(mid).unwrap().set("Rotate",90);
    assert!(prepare_page(&doc,0,PAPER,INK).is_none());
}

#[test]
fn guide_preserves_authored_header_and_white_title_on_every_page() {
    let src=Document::load_mem(include_bytes!("../../../../app/src/main/assets/examples/office/office-guide.pdf")).unwrap();
    assert_eq!(src.get_pages().len(),3);
    for index in 0..3 {assert!(prepare_page(&src,index,PAPER,INK).is_none());}
}

#[test]
fn page_content_array_keeps_state_and_falls_back_for_an_unknown_later_stream() {
    fn split(first: &[u8], last: &[u8]) -> Document {
        let mut doc=different_content(first);
        let page=doc.get_pages()[&1];
        let head=doc.get_dictionary(page).unwrap().get(b"Contents").unwrap().clone();
        let tail=doc.add_object(Stream::new(dictionary!{"Filter"=>"FlateDecode"},deflate(last)));
        doc.get_dictionary_mut(page).unwrap().set("Contents",vec![head,Object::Reference(tail)]);
        doc
    }
    let head=b"q 0 g BT /F 12 Tf\n";
    let tail=b"10 10 Td (one page) Tj ET Q";
    let image = b"q 48 0 0 48 64 64 cm /Im Do Q\n";
    let over = split(image, b"BT /F 12 Tf 70 72 Td (Label) Tj ET");
    assert!(matches!(prepare_page_classified(&over, 0, PAPER, INK), Preparation::UnclassifiedFallback));
    assert!(prepare_page(&split(image, b"BT /F 12 Tf 12 48 Td (Below) Tj ET"), 0, PAPER, INK).is_some());
    let split_doc=split(head,tail);
    let whole=different_content(&[head.as_slice(),tail.as_slice()].concat());
    let derived=|doc: &Document| prepare_page(doc,0,PAPER,INK).unwrap();
    assert_eq!(source_stream(&derived(&split_doc)).content,source_stream(&derived(&whole)).content);
    assert!(prepare_page(&split(head,b"(bad) Tj ET Q /unknown Do"),0,PAPER,INK).is_none());
    assert!(prepare_page(&split(b"0 0 4 4 re f % no newline",b"0 0 1 rg"),0,PAPER,INK).is_none());
    let mut oversize=tail.to_vec();
    oversize.resize(STREAM_LIMIT,b' ');
    assert!(prepare_page(&split(head,&oversize),0,PAPER,INK).is_none());
}

#[test]
fn immutable_source_color_proof_is_narrow_and_palette_independent() {
    let src = Document::load_mem(OFFSCREEN).unwrap();
    let before = source_stream(&src).content.clone();
    for (paper, ink) in [(PAPER, INK), ([0;3], [238;3]), ([33,30,24], [232,234,240])] {
        assert!(matches!(prepare_page_classified(&src, 0, paper, ink),
            Preparation::ProvenImmutableSourceReject(ImmutableSourceReject::SourceColor)));
        assert_eq!(source_stream(&src).content, before);
    }
    assert!(matches!(prepare_page_classified(&Document::load_mem(MIXED).unwrap(),0,PAPER,INK),
        Preparation::Applied(_)));
    assert!(matches!(prepare_page_classified(&Document::load_mem(SCAN).unwrap(),0,PAPER,INK),
        Preparation::UnclassifiedFallback));
    for ops in ["2 0 0 rg", "0 0 rg", "0.5 g 0 0 4 4 re f"] {
        assert!(matches!(prepare_page_classified(&different_content(ops.as_bytes()),0,PAPER,INK),
            Preparation::UnclassifiedFallback), "{ops}");
    }
    let mut resources_rejected = Document::load_mem(OFFSCREEN).unwrap();
    let page = resources_rejected.get_pages()[&1];
    resources_rejected.get_object_mut(page).unwrap().as_dict_mut().unwrap()
        .get_mut(b"Resources").unwrap().as_dict_mut().unwrap()
        .set("ExtGState", Dictionary::new());
    assert!(matches!(prepare_page_classified(&resources_rejected,0,PAPER,INK),
        Preparation::UnclassifiedFallback));
}
