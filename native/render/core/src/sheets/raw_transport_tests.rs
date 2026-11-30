#[test]
fn raw_raster_negotiation_defaults_png_and_preserves_frame_boundaries() {
    let startup = raster_capabilities(json!({"version":1}));
    assert_eq!(startup["rasterEncodings"], json!(["png", RAW_RASTER_ENCODING]));
    assert!(!parse_raster_encoding(None).unwrap());
    assert!(!parse_raster_encoding(Some(&json!("png"))).unwrap());
    assert!(parse_raster_encoding(Some(&json!(RAW_RASTER_ENCODING))).unwrap());
    for invalid in [json!(null), json!(3), json!("rgba-other")] {
        assert!(parse_raster_encoding(Some(&invalid)).is_err());
    }
    let request = format!("{{\"id\":7,\"op\":\"render\",\"rasterEncoding\":\"{RAW_RASTER_ENCODING}\"}}\n");
    let parsed = command(&mut Cursor::new(request.as_bytes())).unwrap().unwrap();
    assert!(parse_raster_encoding(parsed.get("rasterEncoding")).unwrap());
    let pixels = [255, 0, 0, 255, 0, 0, 255, 255];
    let mut bytes = Vec::new();
    frame(&mut bytes, 3, 7, json!({"rasterEncoding":RAW_RASTER_ENCODING,"rowBytes":8}), &pixels).unwrap();
    let json_len = u32::from_le_bytes(bytes[12..16].try_into().unwrap()) as usize;
    assert_eq!(u32::from_le_bytes(bytes[16..20].try_into().unwrap()), 8);
    assert_eq!(&bytes[20 + json_len..], &pixels);
    assert_eq!(serde_json::from_slice::<Value>(&bytes[20..20 + json_len]).unwrap()["rasterEncoding"], RAW_RASTER_ENCODING);
    let first_end = bytes.len();
    frame(&mut bytes, 2, 8, json!({"index":0}), &[]).unwrap();
    assert_eq!(&bytes[first_end..first_end + 4], b"ZSG1");
    assert_eq!(u32::from_le_bytes(bytes[first_end + 8..first_end + 12].try_into().unwrap()), 8);
}

#[test]
fn raw_raster_moves_opaque_pixels_and_falls_back_without_changing_alpha_math() {
    let pixels = vec![255, 0, 0, 255, 0, 0, 255, 255, 12, 83, 209, 255];
    let pointer = pixels.as_ptr();
    let mut checks = 0;
    let (raw, used) = encode_sheet_raster(3, 1, pixels, true, &mut || { checks += 1; Ok(()) }).unwrap();
    assert!(used); assert!(checks > 0); assert_eq!(pointer, raw.as_ptr());
    assert_eq!(raw, [255, 0, 0, 255, 0, 0, 255, 255, 12, 83, 209, 255]);
    let (png, used) = encode_sheet_raster(1, 1, vec![32, 64, 96, 128], true, &mut || Ok(())).unwrap();
    assert!(!used);
    assert_eq!(image::load_from_memory(&png).unwrap().to_rgba8().get_pixel(0, 0).0, [64, 128, 191, 128]);
    assert!(encode_sheet_raster(3, 1, vec![0; 11], true, &mut || Ok(())).is_err());
    assert!(encode_sheet_raster(3, 1, vec![255; 12], true, &mut || Err("cancelled owned test".into())).is_err());
}

#[test]
fn raw_raster_exact_output_cap_and_larger_png_fallback_use_existing_limits() {
    assert_eq!(raw_raster_length(2048, 2048), Some(super::super::OUTPUT_LIMIT));
    assert_eq!(raw_raster_length(2049, 2048), None);
    assert_eq!(raw_raster_length(u32::MAX, u32::MAX), None);
    let data = vec![255; super::super::OUTPUT_LIMIT];
    let pointer = data.as_ptr();
    let (at_cap, raw) = encode_sheet_raster(2048, 2048, data, true, &mut || Ok(())).unwrap();
    assert!(raw); assert_eq!(at_cap.len(), super::super::OUTPUT_LIMIT); assert_eq!(pointer, at_cap.as_ptr());
    drop(at_cap);
    let (above, raw) = encode_sheet_raster(2049, 2048, vec![255; 2049 * 2048 * 4], true, &mut || Ok(())).unwrap();
    assert!(!raw); assert!(above.len() <= super::super::OUTPUT_LIMIT);
    let decoded = image::load_from_memory(&above).unwrap().to_rgba8();
    assert_eq!(decoded.dimensions(), (2049, 2048));
    assert_eq!(decoded.get_pixel(2048, 2047).0, [255; 4]);
}

#[test]
fn raw_transport_preserves_semantic_fractional_sheet_image_pixels_and_copy() {
    let mut book = workbook();
    // A test-owned authored RGBA image, using the existing workbook fixture/anchor.
    let rgba = image::RgbaImage::from_fn(16, 16, |x, y| image::Rgba([
        (x * 13) as u8, (y * 11) as u8, 210, if x % 2 == 0 { 96 } else { 255 }]));
    let mut encoded = Cursor::new(Vec::new());
    image::DynamicImage::ImageRgba8(rgba).write_to(&mut encoded, image::ImageFormat::Png).unwrap();
    book.sheet_mut(0).unwrap().images[0].data = encoded.into_inner().into();
    let mut reader = WorkbookReader::from_workbook(book, String::new()).unwrap();
    let geometry = reader.sheet(0).unwrap();
    let image_x = geometry["columnEdges"][5].as_f64().unwrap() + 4.0;
    let image_y = geometry["rowEdges"][20].as_f64().unwrap() + 3.0;
    let before = reader.text(0, 0, 0, 3, 2).unwrap();
    for palette in [None, Some(ReaderPalette { paper:[20,20,20], body:[230,230,230] })] {
        for (x, y, width, height, scale) in [(0.375, 0.125, 301, 97, 1.25),
            (image_x - 0.375, image_y - 0.125, 67, 51, 1.5)] {
            let (png_meta, png) = reader.render_inner(0, x, y, scale, width, height, palette, None).unwrap();
            assert!(png_meta.get("rasterEncoding").is_none());
            let (mut raw_meta, raw) = reader.render_with_encoding(0, x, y, scale, width, height, palette, None, true).unwrap();
            assert_eq!(raw_meta["rasterEncoding"], RAW_RASTER_ENCODING);
            assert_eq!(raw_meta["rowBytes"], width * 4);
            raw_meta.as_object_mut().unwrap().remove("rasterEncoding");
            raw_meta.as_object_mut().unwrap().remove("rowBytes");
            assert_eq!(png_meta, raw_meta);
            let expected = image::load_from_memory(&png).unwrap().to_rgba8();
            assert_eq!(expected.dimensions(), (width, height));
            assert_eq!(expected.as_raw(), &raw, "exact transport pixels at {x},{y},{scale}");
            assert!(raw.chunks_exact(4).all(|p| p[3] == 255));
        }
    }
    assert_eq!(before, reader.text(0, 0, 0, 3, 2).unwrap());
}
