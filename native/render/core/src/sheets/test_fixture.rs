fn workbook() -> Workbook {
    let mut workbook = Workbook::new();
    let mut style = Style::default();
    style.align.wrap = true;
    style.font.bold = true;
    let style = workbook.styles.intern(style);
    let sheet = workbook.sheet_mut(0).unwrap();
    sheet.set_value(CellRef::new(0, 0), CellValue::Text("Merged header that wraps across its cells".into()));
    sheet.set_style(CellRef::new(0, 0), style);
    sheet.merges.push(RangeRef::new(CellRef::new(0, 0), CellRef::new(1, 2)));
    sheet.rows.insert(1, LineInfo { hidden: true, ..Default::default() });
    sheet.rows.insert(3, LineInfo { size: Some(42.0), ..Default::default() });
    sheet.cols.insert(1, LineInfo { hidden: true, ..Default::default() });
    sheet.cols.insert(2, LineInfo { size: Some(120.0), ..Default::default() });
    for row in 2..6 {
        sheet.set_value(CellRef::new(row, 0), CellValue::Number((row * 3) as f64));
        sheet.set_value(CellRef::new(row, 2), CellValue::Text(format!("Group{row}").into()));
    }
    sheet.set_value(CellRef::new(12_000, 51), CellValue::Text("FAR_END".into()));
    sheet.charts.push(Chart {
        id: 1, kind: ChartKind::ColumnClustered,
        anchor: Anchor { cell: CellRef::new(8, 0), dx: 0.0, dy: 0.0, width: 400.0, height: 200.0, mode: AnchorMode::MoveOnly },
        title: Some("Saved-value chart".into()), series: vec![Series { name: Some("Example".into()),
            categories: Some("Sheet1!$C$3:$C$6".into()), values: "Sheet1!$A$3:$A$6".into(),
            bubble_sizes: None, color: Some(Color::Rgb(0x2255cc)), secondary: false, kind: None,
            smooth: false, quartiles: gridcraft_model::QuartileMethod::Exclusive, trendlines: Vec::new() }],
        legend: LegendPos::Bottom, data_labels: true, gridlines: true, style: 0,
        data_table: None, hole_size: 75, first_slice_angle: 0,
        x_title: None, y_title: None, source: None, by_rows: false, show_hidden_data: false, pivot: None,
    });
    let mut encoded = Cursor::new(Vec::new());
    image::DynamicImage::ImageRgb8(image::RgbImage::from_pixel(16, 16, image::Rgb([230, 45, 20])))
        .write_to(&mut encoded, image::ImageFormat::Png).unwrap();
    sheet.images.push(Image { id: 2, anchor: Anchor { cell: CellRef::new(20, 5), dx: 4.0, dy: 3.0,
        width: 40.0, height: 30.0, mode: AnchorMode::MoveOnly }, data: encoded.into_inner().into(), mime: "image/png".into(), alt: "Color swatch".into() });
    sheet.print.gridlines = false;
    sheet.show_gridlines = true;
    workbook
}

