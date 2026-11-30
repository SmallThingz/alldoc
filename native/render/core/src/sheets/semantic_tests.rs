#[test]
fn worksheet_reader_palette_protocol_requires_valid_explicit_colors() {
    let value = json!({"version":1,"paper":0x101010,"body":0xeeeeee});
    let palette = parse_palette(&value).unwrap();
    assert_eq!(palette_json(palette, true), json!({"version":1,"paper":0x101010,"body":0xeeeeee,"applied":true}));
    for invalid in [json!(null), json!({"version":2,"paper":0,"body":0xffffff}),
        json!({"version":1,"paper":-1,"body":0xffffff}), json!({"version":1,"paper":0,"body":0}),
        json!({"version":1,"paper":"0","body":0xffffff}), json!({"version":1,"paper":0x1000000,"body":0xffffff})] {
        assert!(parse_palette(&invalid).is_err());
    }
}

#[test]
fn semantic_worksheet_keeps_authored_fill_image_chart_copy_and_original_return() {
    let palette = ReaderPalette { paper: [16,16,16], body: [238,238,238] };
    let mut book = workbook();
    let mut fill = Style::default();
    fill.fill.pattern = gridcraft_model::PatternType::Solid;
    fill.fill.fg = Color::Rgb(0x264653);
    fill.font.color = Color::Rgb(0xffffff);
    let fill_id = book.styles.intern(fill);
    book.sheet_mut(0).unwrap().set_style(CellRef::new(3, 2), fill_id);
    let mut pixels = image::RgbImage::from_pixel(16, 16, image::Rgb([230,45,20]));
    for y in 0..16 { for x in 8..16 { pixels.put_pixel(x, y, image::Rgb([255,255,255])); } }
    let mut encoded = Cursor::new(Vec::new());
    image::DynamicImage::ImageRgb8(pixels).write_to(&mut encoded, image::ImageFormat::Png).unwrap();
    book.sheet_mut(0).unwrap().images[0].data = encoded.into_inner().into();
    let source = std::sync::Arc::clone(&book.sheets[0]);
    let mut reader = WorkbookReader::from_workbook(book, String::new()).unwrap();
    let geometry = reader.sheet(0).unwrap();
    let row = |i: usize| geometry["rowEdges"][i].as_f64().unwrap();
    let column = |i: usize| geometry["columnEdges"][i].as_f64().unwrap();
    let copied = reader.text(0, 0, 0, 6, 2).unwrap();
    let (_, original) = reader.render(0, 0.0, 0.0, 1.0, 400, 160).unwrap();
    for scale in [1.0, 2.0, 1.375, 1.0] {
        let (receipt, dark) = reader.render_inner(0, 0.0, 0.0, scale, 400, 160, Some(palette), None).unwrap();
        assert_eq!(receipt["readerPalette"], palette_json(palette, true));
        let dark = image::load_from_memory(&dark).unwrap().to_rgb8();
        assert!(dark.pixels().filter(|p| p.0 == palette.body).count() > 20);
        // Unfilled merged background must use paper, not its old white erase rectangle.
        let mut merged_paper = 0;
        for y in 2..((row(2) * scale) as u32).saturating_sub(2) {
            for x in 2..((column(3) * scale) as u32).min(398).saturating_sub(2) {
                if dark.get_pixel(x, y).0 == palette.paper { merged_paper += 1; }
            }
        }
        assert!(merged_paper > 50, "merged paper at {scale}");
        // A separate authored fill remains unchanged; no glyph/color classifier supplies this oracle.
        let (_, swatch) = reader.render_inner(0, column(2), row(3), scale, 180, 100, Some(palette), None).unwrap();
        let swatch = image::load_from_memory(&swatch).unwrap().to_rgb8();
        assert_eq!(swatch.get_pixel((90.0 * scale).min(170.0) as u32, (25.0 * scale) as u32).0, [38,70,83]);
        let (receipt, picture) = reader.render_inner(0, column(5), row(20), scale, 100, 80, Some(palette), None).unwrap();
        assert_eq!(receipt["readerPalette"]["applied"], true);
        let picture = image::load_from_memory(&picture).unwrap().to_rgb8();
        assert_eq!(picture.get_pixel((12.0 * scale) as u32, (12.0 * scale) as u32).0, [230,45,20]);
        assert_eq!(picture.get_pixel((36.0 * scale) as u32, (12.0 * scale) as u32).0, [255,255,255]);
        let (_, chart) = reader.render_inner(0, 0.0, row(8), scale, 400, 200, Some(palette), None).unwrap();
        let chart = image::load_from_memory(&chart).unwrap().to_rgb8();
        assert!(chart.pixels().filter(|p| p[2] > p[0].saturating_add(50) && p[2] > p[1].saturating_add(30)).count() > 100);
    }
    assert_eq!(reader.text(0, 0, 0, 6, 2).unwrap(), copied);
    assert_eq!(source.as_ref(), reader.workbook.sheets[0].as_ref());
    let (_, restored) = reader.render(0, 0.0, 0.0, 1.0, 400, 160).unwrap();
    assert_eq!(image::load_from_memory(&original).unwrap().to_rgb8(), image::load_from_memory(&restored).unwrap().to_rgb8());
}


#[test]
fn unsupported_shape_keeps_the_whole_sheet_original_at_every_viewport() {
    let mut book = workbook();
    book.sheet_mut(0).unwrap().shapes.push(gridcraft_model::Shape {
        id: 7, kind: gridcraft_model::ShapeKind::TextBox,
        anchor: Anchor { cell: CellRef::new(1000, 20), dx: 0.0, dy: 0.0,
            width: 80.0, height: 40.0, mode: AnchorMode::MoveOnly },
        fill: Color::Auto, line: Color::Auto, text: "Offscreen shape".into(),
        format: Default::default(), math: Default::default(),
    });
    let mut reader = WorkbookReader::from_workbook(book, String::new()).unwrap();
    let palette = ReaderPalette { paper: [16,16,16], body: [238,238,238] };
    for (x, y, scale) in [(0.0,0.0,1.0), (41.375,8.125,2.0), (0.0,0.0,1.0)] {
        let (_, original) = reader.render(0, x, y, scale, 240, 120).unwrap();
        let (receipt, requested) = reader.render_inner(0, x, y, scale, 240, 120, Some(palette), None).unwrap();
        assert_eq!(receipt["readerPalette"], palette_json(palette, false));
        assert_eq!(image::load_from_memory(&original).unwrap().to_rgb8(), image::load_from_memory(&requested).unwrap().to_rgb8());
    }
}


#[test]
fn semantic_spill_uses_each_authored_background_without_moving_solid_glyph_pixels() {
    let palette = ReaderPalette { paper: [16,16,16], body: [238,238,238] };
    let make = |authored_fill: bool| {
        let mut book = Workbook::new();
        let mut text = Style::default();
        text.font.size = 20.0;
        text.align.v = gridcraft_model::VAlign::Top;
        let text = book.styles.intern(text);
        let mut white = Style::default();
        white.fill.pattern = gridcraft_model::PatternType::Solid;
        white.fill.fg = Color::Rgb(0xffffff);
        let white = book.styles.intern(white);
        let sheet = book.sheet_mut(0).unwrap();
        sheet.default_col_width = 48.0;
        sheet.default_row_height = 64.0;
        sheet.show_gridlines = false;
        sheet.set_value(CellRef::new(0,0), CellValue::Text("MMMMMMMMMMMM".into()));
        sheet.set_style(CellRef::new(0,0), text);
        if authored_fill { sheet.set_style(CellRef::new(0,1), white); }
        WorkbookReader::from_workbook(book, String::new()).unwrap()
    };
    let mut source_mask = make(false);
    let mut reader = make(true);
    for (x, y, scale) in [(0.0,0.0,1.0), (0.375,0.125,1.375), (0.375,0.125,2.0), (0.0,0.0,1.0)] {
        let (_, reference) = source_mask.render(0, x, y, scale, 320, 144).unwrap();
        let (_, themed) = reader.render_inner(0, x, y, scale, 320, 144, Some(palette), None).unwrap();
        let reference = image::load_from_memory(&reference).unwrap().to_rgb8();
        let themed = image::load_from_memory(&themed).unwrap().to_rgb8();
        let mut dark_ink = 0;
        let mut white_ink = 0;
        for py in 0..144 { for px in 0..320 {
            let world_x = x + (f64::from(px) + 0.5) / scale;
            let world_y = y + (f64::from(py) + 0.5) / scale;
            if world_y >= 63.0 || ((world_x - 48.0).abs() * scale < 2.0) || ((world_x - 96.0).abs() * scale < 2.0) { continue; }
            let white = (48.0..96.0).contains(&world_x);
            // Original rendering supplies glyph coverage only. Expected ink/paper come from
            // authored white fill and the requested palette, never a second themed path.
            if reference.get_pixel(px,py).0 == [0,0,0] {
                let expected = if white { [0,0,0] } else { palette.body };
                assert_eq!(themed.get_pixel(px,py).0, expected, "solid spill at {px},{py}, scale{scale}");
                if white { white_ink += 1; } else { dark_ink += 1; }
            }
        }}
        assert!(dark_ink > 10 && white_ink > 10);
    }
    // Fractional split-edge antialiasing is deliberately not claimed by these solid-core checks.
}

#[test]
fn semantic_many_background_spill_keeps_the_existing_drawing_budget() {
    let palette = ReaderPalette { paper: [16,16,16], body: [238,238,238] };
    let make = |fills: bool| {
        let mut book = Workbook::new();
        let mut text = Style::default(); text.font.size = 20.0;
        text.align.v = gridcraft_model::VAlign::Top;
        let text = book.styles.intern(text);
        let mut fill = Style::default(); fill.fill.pattern = gridcraft_model::PatternType::Solid;
        fill.fill.fg = Color::Rgb(0xffffff);
        let fill = book.styles.intern(fill);
        let sheet = book.sheet_mut(0).unwrap();
        sheet.default_col_width = 10.0; sheet.default_row_height = 64.0;
        sheet.show_gridlines = false;
        sheet.set_value(CellRef::new(0,0), CellValue::Text("M".repeat(1000).into()));
        sheet.set_style(CellRef::new(0,0), text);
        // 200 alternating authored-white/default-paper spans. No visible-boundary fallback.
        if fills { for col in (1..200).step_by(2) { sheet.set_style(CellRef::new(0,col), fill); } }
        WorkbookReader::from_workbook(book, String::new()).unwrap()
    };
    let mut reader = make(true); let mut mask = make(false);
    let (_, original) = reader.render(0, 0.0, 0.0, 1.0, 2048, 96).unwrap();
    for (x, scale) in [(0.0,1.0), (0.375,1.375), (0.0,1.0)] {
        let (_, coverage) = mask.render(0, x, 0.0, scale, 2048, 96).unwrap();
        // unwrap requires semantic rendering to succeed under the unchanged raster budget.
        let (receipt, themed) = reader.render_inner(0, x, 0.0, scale, 2048, 96, Some(palette), None).unwrap();
        assert_eq!(receipt["readerPalette"]["applied"], true);
        let coverage = image::load_from_memory(&coverage).unwrap().to_rgb8();
        let themed = image::load_from_memory(&themed).unwrap().to_rgb8();
        let (mut light, mut dark) = (0usize, 0usize);
        for py in 0..96 { for px in 0..2048 {
            let wx = x + (f64::from(px) + 0.5) / scale;
            let wy = (f64::from(py) + 0.5) / scale;
            let phase = wx.rem_euclid(10.0);
            if wx >= 2000.0 || wy >= 63.0 || phase * scale < 2.0 || (10.0-phase)*scale < 2.0 { continue; }
            if coverage.get_pixel(px,py).0 == [0,0,0] {
                let white = (wx/10.0).floor() as usize % 2 == 1;
                assert_eq!(themed.get_pixel(px,py).0, if white { [0,0,0] } else { palette.body });
                if white { dark += 1; } else { light += 1; }
            }
        }}
        assert!(light > 100 && dark > 100, "Both semantic backgrounds retain authored glyph coverage");
    }
    assert_eq!(reader.render(0, 0.0, 0.0, 1.0, 2048, 96).unwrap().1, original);
    // This proves bounded-background regression when executed, not universal budget parity or edge AA.
}
