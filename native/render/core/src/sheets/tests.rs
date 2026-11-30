use super::*;
use gridcraft_core::{CellRef, RangeRef, Value as CellValue};
use gridcraft_model::{Anchor, AnchorMode, Chart, ChartKind, Color, Image, LegendPos, LineInfo, Series, Style};
use std::io::Cursor;

include!("test_fixture.rs");

#[test]
fn omitted_merge_geometry_is_bounded_reported_and_single_cell_copy_still_resolves() {
    let mut book = Workbook::new();
    let sheet = book.sheet_mut(0).unwrap();
    for row in 0..=SELECTION_MERGES as u32 {
        sheet.merges.push(RangeRef::new(CellRef::new(row, 0), CellRef::new(row, 1)));
    }
    sheet.set_value(CellRef::new(SELECTION_MERGES as u32, 0), CellValue::Text("Last merged value".into()));
    let mut reader = WorkbookReader::from_workbook(book, String::new()).unwrap();
    assert!(reader.info()["warnings"].as_array().unwrap().iter()
        .any(|v| v.as_str().unwrap().contains("merged cell ranges")));
    let geometry = reader.sheet(0).unwrap();
    assert_eq!(geometry["merges"].as_array().unwrap().len(), SELECTION_MERGES);
    assert_eq!(geometry["omittedMergeBounds"], json!([SELECTION_MERGES, 0, SELECTION_MERGES, 1]));
    assert!(serde_json::to_vec(&geometry).unwrap().len() <= JSON_LIMIT);
    assert_eq!(reader.text(0, SELECTION_MERGES as u32, 1, SELECTION_MERGES as u32, 1).unwrap()["text"],
        "Last merged value\n");
    reader.workbook.sheet_mut(0).unwrap().merges.pop();
    assert_eq!(reader.sheet(0).unwrap()["omittedMergeBounds"], Value::Null);
}

#[test]
fn viewport_trimming_preserves_bounded_sheets_and_detaches_only_oversized_overrides() {
    use std::sync::Arc;
    for (trim_rows, trim_cols) in [(false, false), (true, false), (false, true), (true, true)] {
        let mut book = workbook();
        let sheet = book.sheet_mut(0).unwrap();
        sheet.rows.insert(ROWS - 1, LineInfo::default());
        sheet.cols.insert(COLUMNS - 1, LineInfo::default());
        if trim_rows { sheet.rows.insert(ROWS, LineInfo::default()); }
        if trim_cols { sheet.cols.insert(COLUMNS, LineInfo::default()); }
        let source = Arc::clone(&book.sheets[0]);
        let reader = WorkbookReader::from_workbook(book, String::new()).unwrap();
        let adopted = &reader.workbook.sheets[0];
        assert_eq!(Arc::ptr_eq(&source, adopted), !trim_rows && !trim_cols);
        assert!(adopted.rows.contains_key(&(ROWS - 1)) && adopted.cols.contains_key(&(COLUMNS - 1)));
        assert!(!adopted.rows.contains_key(&ROWS) && !adopted.cols.contains_key(&COLUMNS));
        assert_eq!(source.rows.contains_key(&ROWS), trim_rows);
        assert_eq!(source.cols.contains_key(&COLUMNS), trim_cols);
        assert_eq!(reader.info()["sheets"][0]["usedRows"], 12_001);
    }
}

#[test]
fn metadata_is_sparse_blank_space_and_preserves_hidden_geometry() {
    let mut reader = WorkbookReader::from_workbook(workbook(), String::new()).unwrap();
    let info = reader.info();
    assert_eq!(info["sheets"][0]["rowCount"], ROWS);
    assert_eq!(info["sheets"][0]["columnCount"], COLUMNS);
    assert_eq!(info["sheets"][0]["usedRows"], 12_001);
    assert_eq!(info["sheets"][0]["usedColumns"], 52);
    let sheet = reader.sheet(0).unwrap();
    let rows = sheet["rowEdges"].as_array().unwrap();
    let columns = sheet["columnEdges"].as_array().unwrap();
    assert_eq!(rows.len(), ROWS as usize + 1);
    assert_eq!(columns.len(), COLUMNS as usize + 1);
    assert_eq!(rows[1], rows[2]);
    assert_eq!(columns[1], columns[2]);
    assert_eq!(rows[4].as_f64().unwrap() - rows[3].as_f64().unwrap(), 42.0);
    assert_eq!(columns[3].as_f64().unwrap() - columns[2].as_f64().unwrap(), 120.0);
    assert!(sheet["width"].as_f64().unwrap() > columns[52].as_f64().unwrap());
}

#[test]
fn cell_selection_copies_saved_formatted_values_and_quotes_without_truncation() {
    let mut book = workbook();
    book.sheet_mut(0).unwrap().set_value(CellRef::new(2, 1), CellValue::Text("tab\tquote\"\nline".into()));
    let mut reader = WorkbookReader::from_workbook(book, String::new()).unwrap();
    let copied = reader.text(0, 2, 0, 2, 2).unwrap();
    assert_eq!(copied["text"], "6\t\"tab\tquote\"\"\nline\"\tGroup2\n");
    assert_eq!(copied["firstRow"], 2);
    assert_eq!(copied["lastColumn"], 2);
    assert_eq!(reader.text(0, 12_000, 51, 12_000, 51).unwrap()["text"], "FAR_END\n");
    assert_eq!(reader.text(0, 1, 0, 2, 0).unwrap()["text"], "6\n");
    assert!(reader.text(0, 2, 1, 1, 2).is_err());
    assert!(reader.text(0, 0, 0, ROWS, 0).is_err());
    assert!(reader.text(0, 0, 0, 128, 511).is_err());
    reader.workbook.sheet_mut(0).unwrap().set_value(CellRef::new(0, 0), CellValue::Text("x".repeat(131_071).into()));
    assert_eq!(reader.text(0, 0, 0, 0, 0).unwrap()["text"].as_str().unwrap().len(), 131_072);
    reader.workbook.sheet_mut(0).unwrap().set_value(CellRef::new(0, 0), CellValue::Text("x".repeat(131_072).into()));
    assert!(reader.text(0, 0, 0, 0, 0).is_err());
}

#[test]
fn hidden_origin_merge_copies_its_visible_value_once() {
    let mut book = Workbook::new();
    let sheet = book.sheet_mut(0).unwrap();
    sheet.set_value(CellRef::new(0, 0), CellValue::Text("Visible merged value".into()));
    sheet.set_value(CellRef::new(0, 2), CellValue::Text("Hidden ordinary value".into()));
    sheet.set_value(CellRef::new(2, 2), CellValue::Text("Tail".into()));
    sheet.merges.push(RangeRef::new(CellRef::new(0, 0), CellRef::new(2, 1)));
    let mut reader = WorkbookReader::from_workbook(book, String::new()).unwrap();

    // Ordinary visible origins keep their original TSV coordinates.
    assert_eq!(reader.text(0, 0, 0, 2, 2).unwrap()["text"],
        "Visible merged value\t\tHidden ordinary value\n\t\t\n\t\tTail\n");
    for row in 0..2 {
        reader.workbook.sheet_mut(0).unwrap().rows.insert(row, LineInfo { hidden: true, ..Default::default() });
    }
    reader.geometry = None;

    let geometry = reader.sheet(0).unwrap();
    assert_eq!(geometry["rowEdges"][0], geometry["rowEdges"][2]);
    assert!(geometry["rowEdges"][3].as_f64().unwrap() > geometry["rowEdges"][2].as_f64().unwrap());
    assert_eq!(reader.text(0, 0, 0, 2, 2).unwrap()["text"], "Visible merged value\t\tTail\n");
    assert_eq!(reader.text(0, 2, 1, 2, 1).unwrap()["text"], "Visible merged value\n");
    assert_eq!(reader.text(0, 2, 0, 2, 1).unwrap()["text"], "Visible merged value\t\n");
    assert_eq!(reader.text(0, 2, 1, 2, 2).unwrap()["text"], "Visible merged value\tTail\n");
    assert_eq!(reader.text(0, 0, 0, 3, 1).unwrap()["text"], "Visible merged value\t\n\t\n");
    assert_eq!(reader.text(0, 0, 2, 2, 2).unwrap()["text"], "Tail\n");
    assert_eq!(reader.text(0, 0, 0, 1, 1).unwrap()["text"], "");

    // The origin's value is visibly rendered even though the origin row is hidden.
    let with_value = reader.render(0, 0.0, 0.0, 1.0, 320, 60).unwrap().1;
    reader.workbook.sheet_mut(0).unwrap().set_value(CellRef::new(0, 0), CellValue::Text(String::new().into()));
    let without_value = reader.render(0, 0.0, 0.0, 1.0, 320, 60).unwrap().1;
    assert_ne!(with_value, without_value);
}


#[test]
fn interactive_rectangle_expanded_over_an_interior_merge_copies_its_value_once() {
    let mut book = Workbook::new();
    let sheet = book.sheet_mut(0).unwrap();
    sheet.set_value(CellRef::new(0, 1), CellValue::Text("Start".into()));
    sheet.set_value(CellRef::new(1, 0), CellValue::Text("Merged".into()));
    sheet.set_value(CellRef::new(2, 2), CellValue::Text("End".into()));
    sheet.merges.push(RangeRef::new(CellRef::new(1, 0), CellRef::new(1, 1)));
    let mut reader = WorkbookReader::from_workbook(book, String::new()).unwrap();
    // The UI closes B1:C3 over A2:B2, then submits exactly A1:C3.
    let result = reader.text(0, 0, 0, 2, 2).unwrap();
    assert_eq!(result["text"], "\tStart\t\nMerged\t\t\n\t\tEnd\n");
    assert_eq!(result["text"].as_str().unwrap().matches("Merged").count(), 1);
    // Direct API callers retain their explicit rectangle; the worker does not widen it.
    let explicit = reader.text(0, 0, 1, 2, 2).unwrap();
    assert_eq!(explicit["firstColumn"], 1);
    assert_eq!(explicit["lastColumn"], 2);
    assert_eq!(explicit["text"].as_str().unwrap().lines().count(), 3);
}

#[test]
fn viewport_reuses_workbook_and_renders_charts_images_and_far_cells() {
    let mut reader = WorkbookReader::from_workbook(workbook(), String::new()).unwrap();
    let sheet = reader.sheet(0).unwrap();
    let row = |i: usize| sheet["rowEdges"][i].as_f64().unwrap();
    let column = |i: usize| sheet["columnEdges"][i].as_f64().unwrap();
    let pointer = &reader.workbook as *const Workbook;
    let (_, header) = reader.render(0, 0.0, 0.0, 1.0, 400, 140).unwrap();
    let (_, chart) = reader.render(0, 0.0, row(8), 1.0, 400, 200).unwrap();
    let chart = image::load_from_memory(&chart).unwrap().to_rgb8();
    assert!(chart.pixels().filter(|p| p[2] > p[0].saturating_add(50) && p[2] > p[1].saturating_add(30)).count() > 500);
    let (receipt, picture) = reader.render(0, column(5), row(20), 2.0, 200, 100).unwrap();
    assert_eq!(receipt["rasterRegions"].as_array().unwrap().len(), 1);
    let image = image::load_from_memory(&picture).unwrap().to_rgb8();
    assert_eq!(image.get_pixel(20, 20).0, [230, 45, 20]);
    let bounds = &receipt["rasterRegions"][0];
    assert_eq!(bounds[0].as_f64().unwrap(), 0.04f32 as f64);
    assert_eq!(bounds[1].as_f64().unwrap(), 0.06f32 as f64);
    let (_, far) = reader.render(0, column(51), row(12_000), 2.0, 256, 100).unwrap();
    let far = image::load_from_memory(&far).unwrap().to_rgb8();
    assert!(far.pixels().filter(|p| p.0.iter().all(|c| *c < 100)).count() > 30);
    let (_, header_again) = reader.render(0, 0.0, 0.0, 1.0, 400, 140).unwrap();
    assert_eq!(header, header_again);
    assert_eq!(&reader.workbook as *const Workbook, pointer);
    assert!(reader.render(0, f64::NAN, 0.0, 1.0, 100, 100).is_err());
    assert!(reader.render(0, 0.0, 0.0, 257.0, 100, 100).is_err());
    assert!(reader.render(0, 0.0, 0.0, 1.0, 4097, 100).is_err());
    assert!(reader.render(0, 0.0, 0.0, 1.0, 4096, 1954).is_err());
}

#[test]
fn deep_worksheet_viewport_keeps_native_detail_and_physical_output_bounds() {
    let mut workbook = Workbook::new();
    let mut style = Style::default();
    style.font.size = 8.0;
    let style = workbook.styles.intern(style);
    let sheet = workbook.sheet_mut(0).unwrap();
    sheet.show_gridlines = false;
    sheet.set_value(CellRef::new(0, 0), CellValue::Text("Edge".into()));
    sheet.set_style(CellRef::new(0, 0), style);
    let mut reader = WorkbookReader::from_workbook(workbook, String::new()).unwrap();
    let (_, low) = reader.render(0, 0.0, 0.0, 32.0, 128, 512).unwrap();
    let (receipt, high) = reader.render(0, 0.0, 0.0, 256.0, 1024, 4096).unwrap();
    assert_eq!(receipt["width"], 1024);
    assert_eq!(receipt["height"], 4096);
    assert_eq!(receipt["scale"], 256.0);
    let low = image::load_from_memory(&low).unwrap().to_rgb8();
    let high = image::load_from_memory(&high).unwrap().to_rgb8();
    assert_eq!(high.dimensions(), (1024, 4096));
    assert!(high.pixels().filter(|p| p.0.iter().all(|c| *c < 100)).count() > 100);
    assert_ne!(high, image::imageops::resize(&low, 1024, 4096, image::imageops::FilterType::Triangle));
}

#[test]
fn ordinary_large_fonts_keep_native_edges_and_alignment_at_maximum_zoom() {
    use deckcraft_geom::KurboShape;
    use gridcraft_model::{HAlign, VAlign};

    // Derive the expected edge from the pinned font outline and advance, without
    // using the raster target's measurement or a resized preview as the oracle.
    let face = wordcraft_fonts::word::resolve("Arial", false, false).face;
    let glyphs = wordcraft_fonts::shape(&face, "E", &[], |c| c).expect("the bundled Word fixture must shape successfully");
    assert_eq!(glyphs.len(), 1);
    let glyph = &glyphs[0];
    let outline = wordcraft_fonts::FontDb::global().outline(&face, glyph.gid);
    assert!(!outline.elements().is_empty());
    let bounds = outline.bounding_box();
    for font_size in [32.0f32, 64.0] {
        for alignment in [HAlign::Left, HAlign::Right] {
            let mut workbook = Workbook::new();
            let mut style = Style::default();
            style.font.name = "Arial".into();
            style.font.size = font_size;
            style.align.h = alignment;
            style.align.v = VAlign::Top;
            let style = workbook.styles.intern(style);
            let sheet = workbook.sheet_mut(0).unwrap();
            sheet.default_col_width = 300.0;
            sheet.default_row_height = 200.0;
            sheet.show_gridlines = false;
            sheet.set_value(CellRef::new(0, 0), CellValue::Text("E".into()));
            sheet.set_style(CellRef::new(0, 0), style);

            let size = font_size as f64 / 0.75;
            let units = size / face.upem;
            let advance = glyph.x_advance as f64 * units;
            let origin = if alignment == HAlign::Right { 300.0 - 2.0 - advance } else { 2.0 };
            let left = origin + (bounds.x0 + glyph.x_offset as f64) * units;
            let middle = 2.0 + size * 0.8
                + ((bounds.y0 + bounds.y1) / 2.0 - glyph.y_offset as f64) * units;
            let mut reader = WorkbookReader::from_workbook(workbook, String::new()).unwrap();
            let (receipt, bytes) = reader.render(0, left - 1.0, middle - 2.0, 256.0, 1024, 1024).unwrap();
            assert_eq!(receipt["width"], 1024);
            assert_eq!(receipt["height"], 1024);
            assert_eq!(receipt["scale"], 256.0);
            let image = image::load_from_memory(&bytes).unwrap().to_rgb8();
            assert_eq!(image.dimensions(), (1024, 1024));
            let mut darkest_left = u32::MAX;
            let mut dark_pixels = 0;
            for (x, _, pixel) in image.enumerate_pixels() {
                if pixel.0.iter().all(|c| *c < 100) {
                    darkest_left = darkest_left.min(x);
                    dark_pixels += 1;
                }
            }
            assert!(dark_pixels > 1000, "{font_size} pt {alignment:?} stem must remain visible");
            assert!(darkest_left.abs_diff(256) <= 3,
                "{font_size} pt {alignment:?} edge moved to {darkest_left}; expected one sheet pixel of padding");
        }
    }
}

#[test]
fn protocol_is_framed_and_commands_are_bounded() {
    let mut bytes = Vec::new();
    frame(&mut bytes, 2, 7, json!({"index":3}), &[]).unwrap();
    assert_eq!(&bytes[..4], b"ZSG1");
    assert_eq!(u32::from_le_bytes(bytes[4..8].try_into().unwrap()), 2);
    assert_eq!(u32::from_le_bytes(bytes[8..12].try_into().unwrap()), 7);
    assert_eq!(u32::from_le_bytes(bytes[16..20].try_into().unwrap()), 0);
    assert_eq!(serde_json::from_slice::<Value>(&bytes[20..]).unwrap()["index"], 3);
    let mut input = Cursor::new(b"{\"id\":1,\"op\":\"sheet\",\"sheet\":0}\n");
    assert_eq!(command(&mut input).unwrap().unwrap()["id"], 1);
    assert!(command(&mut input).unwrap().is_none());
    assert!(command(&mut Cursor::new(vec![b'a'; COMMAND_LIMIT + 1])).is_err());
    assert!(command(&mut Cursor::new(b"{\"id\":1}")).is_err());
    assert!(integer(&json!({"sheet":-1}), "sheet").is_err());
    assert!(integer(&json!({"sheet":1.5}), "sheet").is_err());
}

include!("render_trace_support.rs");

#[test]
#[ignore = "requires the root-owned pinned 108k-cell workbook and rendered review"]
fn stress_pinned_workbook_first_chart_and_far_sheet() {
    let path = std::env::var("ALLDOC_GRID_FIXTURE").expect("Set pinned workbook fixture path");
    let bytes = std::fs::read(path).unwrap();
    let mut reader = WorkbookReader::open(&bytes).unwrap();
    assert!(reader.workbook.sheets[0].cells.len() >= 100_000);
    assert!(reader.workbook.sheets[0].charts.len() >= 2);
    let trace = RenderStageTrace::begin();
    let first_result = reader.render(0, 0.0, 0.0, 1.0, 1080, 1600);
    let stages = trace.finish();
    for (label, elapsed) in ["RENDER_ENTER", "GEOMETRY_READY", "EQUATIONS_READY", "REGIONS_READY",
        "VENDOR_RETURNED", "PNG_ENTER", "PNG_RETURNED"].into_iter().zip(stages) {
        match elapsed {
            Some(elapsed) => eprintln!("worksheet_render_stage label={label} elapsed_us={}", elapsed.as_micros()),
            None => eprintln!("worksheet_render_stage label={label} unreached=true"),
        }
    }
    eprintln!("worksheet_render_result {:?}", first_result.as_ref().map(|_| ()));
    let (_, first) = first_result.unwrap();
    assert!(!first.is_empty());
    let sheet = reader.sheet(1).unwrap();
    let x = sheet["columnEdges"][51].as_f64().unwrap();
    let y = sheet["rowEdges"][11_999].as_f64().unwrap();
    let (_, far) = reader.render(1, x, y, 2.0, 1080, 1600).unwrap();
    assert!(!far.is_empty());
}

#[test]
fn horizontal_pan_keeps_text_overflow_from_right_neighbour() {
    for alignment in [gridcraft_model::HAlign::Right, gridcraft_model::HAlign::Center] {
        let mut workbook = Workbook::new();
        let mut style = Style::default();
        style.align.h = alignment;
        style.font.size = 18.0;
        let style = workbook.styles.intern(style);
        let sheet = workbook.sheet_mut(0).unwrap();
        sheet.default_col_width = 64.0;
        sheet.default_row_height = 36.0;
        let cell = CellRef::new(0, 5);
        sheet.set_value(cell, CellValue::Text("RIGHT NEIGHBOUR OVERFLOWS INTO THIS VIEWPORT".into()));
        sheet.set_style(cell, style);
        let mut reader = WorkbookReader::from_workbook(workbook, String::new()).unwrap();
        let (_, full) = reader.render(0, 0.0, 0.0, 1.0, 512, 64).unwrap();
        let (_, pan) = reader.render(0, 128.0, 0.0, 1.0, 128, 64).unwrap();
        let full = image::load_from_memory(&full).unwrap().to_rgb8();
        let pan = image::load_from_memory(&pan).unwrap().to_rgb8();
        assert!(pan.pixels().filter(|p| p.0.iter().all(|c| *c < 100)).count() > 20);
        // Floating-point text positioning can round raster coverage by one 8-bit
        // level after translation. Missing or displaced overflow ink still differs greatly.
        let mut largest_error = 0;
        for y in 0..64 {
            for x in 0..128 {
                let expected = full.get_pixel(x + 128, y);
                let actual = pan.get_pixel(x, y);
                for channel in 0..3 {
                    largest_error = largest_error.max(actual[channel].abs_diff(expected[channel]));
                }
            }
        }
        assert!(largest_error <= 1, "{alignment:?} overflow crop changed by {largest_error} channel levels");
    }
}

fn formatted_sparse_package(cell: &str) -> Vec<u8> {
    let worksheet = format!(r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><cols><col min="1" max="16384" width="12" customWidth="1" style="1"/></cols><sheetData><row r="1"><c r="{cell}" t="inlineStr"><is><t>One cell</t></is></c></row><row r="1048576" s="1" customFormat="1"/></sheetData></worksheet>"#);
    worksheet_package(&worksheet)
}

fn worksheet_package(worksheet: &str) -> Vec<u8> {
    let files = [
        ("[Content_Types].xml", r#"<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>"#),
        ("_rels/.rels", r#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>"#),
        ("xl/workbook.xml", r#"<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets></workbook>"#),
        ("xl/_rels/workbook.xml.rels", r#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>"#),
        ("xl/styles.xml", r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="2"><font/><font><b/></font></fonts><fills count="1"><fill><patternFill patternType="none"/></fill></fills><borders count="1"><border/></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="2"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/><xf numFmtId="0" fontId="1" fillId="0" borderId="0" applyFont="1"/></cellXfs></styleSheet>"#),
        ("xl/worksheets/sheet1.xml", worksheet),
    ];
    let mut package = zip::ZipWriter::new(Cursor::new(Vec::new()));
    for (name, xml) in files {
        package.start_file(name, zip::write::SimpleFileOptions::default()).unwrap();
        package.write_all(xml.as_bytes()).unwrap();
    }
    package.finish().unwrap().into_inner()
}

#[test]
fn whole_grid_formatting_does_not_expand_or_reject_sparse_content() {
    let mut reader = WorkbookReader::open(&formatted_sparse_package("A1")).unwrap();
    let sheet = &reader.workbook.sheets[0];
    assert_eq!(sheet.cells.len(), 1);
    assert_eq!(sheet.cols.len(), COLUMNS as usize);
    assert!(sheet.rows.keys().all(|index| *index < ROWS));
    let style = sheet.cols[&0].style.unwrap();
    assert!(reader.workbook.styles.get(style).font.bold);
    assert_eq!(reader.info()["sheets"][0]["usedRows"], 1);
    let geometry = reader.sheet(0).unwrap();
    assert_eq!(geometry["columnEdges"].as_array().unwrap().len(), COLUMNS as usize + 1);
    assert!(WorkbookReader::open(&formatted_sparse_package("A16385")).is_err());
    assert!(WorkbookReader::open(&formatted_sparse_package("SS1")).is_err());
}

#[test]
fn imported_deleted_chart_titles_stay_absent_in_grid_and_print_renders() {
    use gridcraft_engine::cmd::print::{layouts, render_raster_region, PrintOptions};
    let mut book = Workbook::new();
    let mut chart = workbook().sheets[0].charts[0].clone();
    chart.title = Some(String::new());
    chart.legend = LegendPos::None;
    chart.anchor.cell = CellRef::new(0, 0);
    chart.series[0].name = Some("SERIES_SENTINEL".into());
    chart.series[0].categories = Some("Sheet1!$B$1:$B$2".into());
    chart.series[0].values = "Sheet1!$A$1:$A$2".into();
    let sheet = book.sheet_mut(0).unwrap();
    for (row, value, label) in [(0, 2.0, "One"), (1, 5.0, "Two")] {
        sheet.set_value(CellRef::new(row, 0), CellValue::Number(value));
        sheet.set_value(CellRef::new(row, 1), CellValue::Text(label.into()));
    }
    sheet.print.print_area = RangeRef::parse("A1:F10");
    sheet.charts.push(chart);
    let bytes = gridcraft_xlsx::write_xlsx(&book).unwrap();
    let package = |markup: &str| {
        let mut input = zip::ZipArchive::new(Cursor::new(&bytes)).unwrap();
        let mut output = zip::ZipWriter::new(Cursor::new(Vec::new()));
        let mut changed = 0;
        for index in 0..input.len() {
            let mut entry = input.by_index(index).unwrap();
            let entry_name = entry.name().unwrap().into_owned();
            output.start_file(&entry_name, zip::write::SimpleFileOptions::default()).unwrap();
            if entry_name == "xl/charts/chart1.xml" {
                let mut xml = String::new();
                entry.read_to_string(&mut xml).unwrap();
                let deleted = r#"<c:autoTitleDeleted val="1"/>"#;
                assert_eq!(xml.matches(deleted).count(), 1);
                assert!(!xml.contains("<c:title>"));
                output.write_all(xml.replace(deleted, markup).as_bytes()).unwrap();
                changed += 1;
            } else { std::io::copy(&mut entry, &mut output).unwrap(); }
        }
        assert_eq!(changed, 1);
        output.finish().unwrap().into_inner()
    };
    let print = |book: &Workbook| {
        let pages = layouts(book, &PrintOptions { fit_to_page: Some(true), ..Default::default() });
        assert_eq!(pages.iter().map(|layout| layout.pages.len()).sum::<usize>(), 1);
        render_raster_region(book, &pages, "", "", 640, 400, 1.0, 1.0, 0.0, 0.0, 1, 1).unwrap().pixels
    };
    let mut suppressed_pixels = None;
    let blank = r#"<c:title><c:tx><c:rich><a:p><a:r><a:t></a:t></a:r></a:p></c:rich></c:tx></c:title>"#;
    let authored = r#"<c:title><c:tx><c:rich><a:p><a:r><a:t>AUTHORED_SENTINEL</a:t></a:r></a:p></c:rich></c:tx></c:title><c:autoTitleDeleted val="1"/>"#;
    for (markup, expected) in [
        (r#"<c:autoTitleDeleted val="1"/>"#, None),
        (blank, None),
        ("", Some("SERIES_SENTINEL")),
        (r#"<c:autoTitleDeleted val="0"/>"#, Some("SERIES_SENTINEL")),
        (authored, Some("AUTHORED_SENTINEL")),
    ] {
        let mut reader = WorkbookReader::open(&package(markup)).unwrap();
        let chart = &reader.workbook.sheets[0].charts[0];
        let data = gridcraft_chart::resolve(&reader.workbook, 0, chart);
        let prims = gridcraft_chart::render_with_date_system(chart, &data, 400.0, 200.0,
            &gridcraft_chart::ApproxMeasure, reader.workbook.date_system);
        for text in ["SERIES_SENTINEL", "AUTHORED_SENTINEL"] {
            let shown = prims.iter().any(|p| matches!(p, gridcraft_chart::Prim::Text { text: actual, .. } if actual == text));
            assert_eq!(shown, expected == Some(text), "{markup}");
        }
        let grid = reader.render(0, 0.0, 0.0, 1.0, 400, 200).unwrap().1;
        let image = image::load_from_memory(&grid).unwrap().to_rgb8();
        assert!(image.pixels().filter(|p| p[2] > p[0].saturating_add(50) && p[2] > p[1].saturating_add(30)).count() > 500,
            "The imported chart still paints its data marks");
        let printed = print(&reader.workbook);
        if let Some((expected_grid, expected_print)) = &suppressed_pixels {
            assert_eq!(&grid == expected_grid, expected.is_none(), "Grid title state: {markup}");
            assert_eq!(&printed == expected_print, expected.is_none(), "Print title state: {markup}");
        } else { suppressed_pixels = Some((grid, printed)); }
    }
}

#[test]
fn chart_raster_uses_saved_formula_value() {
    let mut plain = workbook();
    plain.sheet_mut(0).unwrap().set_value(CellRef::new(2, 0), CellValue::Number(19.0));
    let mut formula = workbook();
    let mut cell = gridcraft_model::Cell::formula(gridcraft_model::Formula::new("1+1"));
    cell.value = CellValue::Number(19.0);
    formula.sheet_mut(0).unwrap().cells.set(CellRef::new(2, 0), cell);
    let mut plain = WorkbookReader::from_workbook(plain, String::new()).unwrap();
    let mut formula = WorkbookReader::from_workbook(formula, String::new()).unwrap();
    let top = plain.sheet(0).unwrap()["rowEdges"][8].as_f64().unwrap();
    let baseline = plain.render(0, 0.0, top, 1.0, 400, 200).unwrap().1;
    let cached = formula.render(0, 0.0, top, 1.0, 400, 200).unwrap().1;
    let image = image::load_from_memory(&baseline).unwrap().to_rgb8();
    assert!(image.pixels().filter(|p| p[2] > p[0].saturating_add(50) && p[2] > p[1].saturating_add(30)).count() > 500,
        "Chart must contain the authored blue data marks");
    assert!(image.pixels().filter(|p| p.0.iter().all(|c| *c < 100)).count() > 20,
        "Chart must contain dark labels or axis text");
    assert_eq!(baseline, cached);
    let mut recalculated = workbook();
    recalculated.sheet_mut(0).unwrap().set_value(CellRef::new(2, 0), CellValue::Number(2.0));
    let mut recalculated = WorkbookReader::from_workbook(recalculated, String::new()).unwrap();
    assert_ne!(baseline, recalculated.render(0, 0.0, top, 1.0, 400, 200).unwrap().1,
        "Fixture must distinguish the cached value 19 from a recomputed 1+1 result");

    // Sparklines use the same cached source values: the last accepted value must
    // render, while an over-budget source must fail instead of losing its tail.
    use gridcraft_engine::cmd::print::{layouts, render_pdf, PrintOptions};
    use gridcraft_model::{Sparkline, SparklineKind};
    let sparkline = |points: u32, kind, markers| {
        let mut book = Workbook::new();
        let sheet = book.sheet_mut(0).unwrap();
        for row in 0..points {
            sheet.set_value(CellRef::new(row, 0), CellValue::Number(if row + 1 == points { 1.0 } else { 0.0 }));
        }
        sheet.set_value(CellRef::new(0, 2), CellValue::Text("Sparkline".into()));
        sheet.rows.insert(0, LineInfo { size: Some(80.0), ..Default::default() });
        sheet.cols.insert(2, LineInfo { size: Some(256.0), ..Default::default() });
        sheet.sparklines.push(Sparkline { cell: CellRef::new(0, 2), source: format!("Sheet1!A1:A{points}"),
            kind, color: Color::Rgb(0x2255cc), markers });
        sheet.print.print_area = Some(RangeRef::cell(CellRef::new(0, 2)));
        book
    };
    for points in [10_000u32, 10_001] {
        let book = sparkline(points, SparklineKind::Column, false);
        let bytes = gridcraft_xlsx::write_xlsx(&book).unwrap();
        let mut reader = WorkbookReader::open(&bytes).unwrap();
        let left = reader.sheet(0).unwrap()["columnEdges"][2].as_f64().unwrap();
        assert_eq!(reader.text(0, points - 1, 0, points - 1, 0).unwrap()["text"], "1\n");
        // C1 is an overflow neighbour of A1, but its object is outside this viewport.
        assert!(!reader.render(0, 0.0, 0.0, 1.0, 32, 40).unwrap().1.is_empty());
        let pages = layouts(&reader.workbook, &PrintOptions::default());
        assert_eq!(pages.iter().map(|page| page.pages.len()).sum::<usize>(), 1);
        if points == 10_000 {
            let last = reader.render(0, left, 0.0, 1.0, 256, 80).unwrap().1;
            assert!(!render_pdf(&reader.workbook, &pages, "Document", "").unwrap().0.is_empty());
            reader.workbook.sheet_mut(0).unwrap().set_value(CellRef::new(points - 1, 0), CellValue::Number(0.0));
            assert_ne!(last, reader.render(0, left, 0.0, 1.0, 256, 80).unwrap().1,
                "The final accepted sparkline sample must affect the rendered image");
        } else {
            let expected = "Sparkline exceeds the 10,000-point rendering limit";
            assert_eq!(reader.render(0, left, 0.0, 1.0, 256, 80).err().as_deref(), Some(expected));
            assert_eq!(render_pdf(&reader.workbook, &pages, "Document", "").err().as_deref(), Some(expected));
            assert_eq!(super::super::render(&bytes, 3, 0, 800, || false).err().as_deref(), Some(expected));
        }
    }
    for (points, markers, expected) in [
        (4_000, false, None),
        (4_001, false, Some("Sparkline line exceeds the 4,000-point rendering limit")),
        (999, true, None),
        (1_000, true, Some("Sparkline markers exceed the 999-position rendering limit")),
    ] {
        let mut reader = WorkbookReader::from_workbook(sparkline(points, SparklineKind::Line, markers), String::new()).unwrap();
        let left = reader.sheet(0).unwrap()["columnEdges"][2].as_f64().unwrap();
        let rendered = reader.render(0, left, 0.0, 1.0, 256, 80);
        if let Some(expected) = expected {
            assert_eq!(rendered.err().as_deref(), Some(expected));
            let pages = layouts(&reader.workbook, &PrintOptions::default());
            assert_eq!(render_pdf(&reader.workbook, &pages, "Document", "").err().as_deref(), Some(expected));
        } else {
            let last = rendered.unwrap().1;
            reader.workbook.sheet_mut(0).unwrap().set_value(CellRef::new(points - 1, 0), CellValue::Number(0.0));
            assert_ne!(last, reader.render(0, left, 0.0, 1.0, 256, 80).unwrap().1,
                "Accepted line endpoints and markers must not be decimated");
        }
    }
    // Empty and nonfinite saved values break finite line runs exactly as in the renderer.
    for gaps in [vec![CellValue::Empty], vec![CellValue::Number(f64::NAN),
        CellValue::Number(f64::INFINITY), CellValue::Number(f64::NEG_INFINITY)]] {
        let mut book = sparkline(8_000 + gaps.len() as u32, SparklineKind::Line, false);
        for (offset, value) in gaps.into_iter().enumerate() {
            book.sheet_mut(0).unwrap().set_value(CellRef::new(4_000 + offset as u32, 0), value);
        }
        let mut reader = WorkbookReader::from_workbook(book, String::new()).unwrap();
        let left = reader.sheet(0).unwrap()["columnEdges"][2].as_f64().unwrap();
        assert!(!reader.render(0, left, 0.0, 1.0, 256, 80).unwrap().1.is_empty());
    }
    let mut empty = sparkline(1_000, SparklineKind::Line, true);
    for row in 0..1_000 { empty.sheet_mut(0).unwrap().set_value(CellRef::new(row, 0), CellValue::Empty); }
    let mut reader = WorkbookReader::from_workbook(empty, String::new()).unwrap();
    let left = reader.sheet(0).unwrap()["columnEdges"][2].as_f64().unwrap();
    assert!(!reader.render(0, left, 0.0, 1.0, 256, 80).unwrap().1.is_empty(), "An all-gap source has no markers to omit");
}

#[test]
fn conditional_formats_use_sparse_saved_values() {
    use gridcraft_engine::cf::CfCache;
    use gridcraft_model::{CfOperator, CfRule, CfValueKind, CondFormat};
    let mut workbook = Workbook::new();
    let first = CellRef::new(0, 0);
    let far = CellRef::new(12_000, 500);
    let sheet = workbook.sheet_mut(0).unwrap();
    sheet.set_value(first, CellValue::Number(1.0));
    sheet.set_value(far, CellValue::Number(9.0));
    sheet.cond_formats.push(CondFormat {
        ranges: vec![RangeRef::new(first, CellRef::new(16_383, 511))],
        rule: CfRule::ColorScale { stops: vec![(CfValueKind::Min, Color::Rgb(0xff0000)),
            (CfValueKind::Max, Color::Rgb(0x0000ff))] }, priority: 0, stop_if_true: false,
    });
    let mut cache = CfCache::new();
    for _ in 0..16 {
        assert_eq!(cache.look(&workbook, 0, far).unwrap().scale_fill, Some([0, 0, 255]));
        assert_eq!(cache.look(&workbook, 0, first).unwrap().scale_fill, Some([255, 0, 0]));
    }
    let mut style = Style::default(); style.font.bold = true;
    workbook.sheet_mut(0).unwrap().cond_formats[0] = CondFormat { ranges: vec![RangeRef::cell(far)],
        rule: CfRule::CellIs { op: CfOperator::Greater, a: "3".into(), b: None, style: Box::new(style) },
        priority: 0, stop_if_true: false };
    let mut cache = CfCache::new();
    assert!(cache.look(&workbook, 0, far).unwrap().style.unwrap().font.bold);
    workbook.sheet_mut(0).unwrap().cond_formats[0].rule = CfRule::Expression {
        formula: "1=1".into(), style: Box::new(Style::default()) };
    assert!(cache.look(&workbook, 0, far).is_none());
}

#[test]
fn duplicate_rules_keep_case_insensitive_counts_without_numeric_statistics() {
    use gridcraft_engine::cf::CfCache;
    use gridcraft_model::{CfRule, CondFormat};
    let mut workbook = Workbook::new();
    let sheet = workbook.sheet_mut(0).unwrap();
    sheet.set_value(CellRef::new(0, 0), CellValue::Text("Same".into()));
    sheet.set_value(CellRef::new(1, 0), CellValue::Text("same".into()));
    sheet.set_value(CellRef::new(2, 0), CellValue::Text("Different".into()));
    let mut style = Style::default(); style.font.bold = true;
    sheet.cond_formats.push(CondFormat {
        ranges: vec![RangeRef::new(CellRef::new(0, 0), CellRef::new(2, 0))],
        rule: CfRule::Duplicate { style: Box::new(style.clone()) }, priority: 0, stop_if_true: false,
    });
    let mut cache = CfCache::new();
    assert!(cache.look(&workbook, 0, CellRef::new(0, 0)).unwrap().style.unwrap().font.bold);
    assert!(cache.look(&workbook, 0, CellRef::new(1, 0)).unwrap().style.unwrap().font.bold);
    assert!(cache.look(&workbook, 0, CellRef::new(2, 0)).is_none());
    workbook.sheet_mut(0).unwrap().cond_formats[0].rule = CfRule::Unique { style: Box::new(style) };
    let mut cache = CfCache::new();
    assert!(cache.look(&workbook, 0, CellRef::new(0, 0)).is_none());
    assert!(cache.look(&workbook, 0, CellRef::new(2, 0)).unwrap().style.unwrap().font.bold);
}

#[test]
fn overlapping_conditional_ranges_count_each_cell_once() {
    use gridcraft_engine::cf::CfCache;
    use gridcraft_model::{CfRule, CfValueKind, CondFormat};
    let mut workbook = Workbook::new();
    let sheet = workbook.sheet_mut(0).unwrap();
    for (column, value) in [1.0, 5.0, 9.0].into_iter().enumerate() {
        sheet.set_value(CellRef::new(0, column as u32), CellValue::Number(value));
    }
    let mut style = Style::default(); style.font.bold = true;
    sheet.cond_formats.push(CondFormat {
        ranges: vec![RangeRef::new(CellRef::new(0, 0), CellRef::new(0, 1)),
            RangeRef::new(CellRef::new(0, 1), CellRef::new(0, 2)),
            RangeRef::cell(CellRef::new(0, 0)), RangeRef::cell(CellRef::new(0, 0))],
        rule: CfRule::Duplicate { style: Box::new(style) }, priority: 0, stop_if_true: false,
    });
    let mut cache = CfCache::new();
    for column in 0..3 { assert!(cache.look(&workbook, 0, CellRef::new(0, column)).is_none()); }
    workbook.sheet_mut(0).unwrap().cond_formats[0].rule = CfRule::ColorScale { stops: vec![
        (CfValueKind::Min, Color::Rgb(0xff0000)),
        (CfValueKind::Percentile(50.0), Color::Rgb(0x00ff00)),
        (CfValueKind::Max, Color::Rgb(0x0000ff)),
    ] };
    let mut cache = CfCache::new();
    assert_eq!(cache.look(&workbook, 0, CellRef::new(0, 1)).unwrap().scale_fill, Some([0, 255, 0]));
}

#[test]
fn fragmented_conditional_ranges_match_their_union() {
    use gridcraft_engine::cf::CfCache;
    use gridcraft_model::{CfRule, CfValueKind, CondFormat};
    let mut workbook = Workbook::new();
    let sheet = workbook.sheet_mut(0).unwrap();
    for column in 0..128 { sheet.set_value(CellRef::new(0, column), CellValue::Number(column as f64 + 1.0)); }
    sheet.cond_formats.push(CondFormat {
        ranges: vec![RangeRef::new(CellRef::new(0, 0), CellRef::new(0, 127))],
        rule: CfRule::ColorScale { stops: vec![(CfValueKind::Min, Color::Rgb(0xff0000)),
            (CfValueKind::Percentile(50.0), Color::Rgb(0x00ff00)), (CfValueKind::Max, Color::Rgb(0x0000ff))] },
        priority: 0, stop_if_true: false,
    });
    let columns = [0, 31, 63, 95, 127];
    let mut cache = CfCache::new();
    let expected: Vec<_> = columns.iter().map(|column| cache.look(&workbook, 0, CellRef::new(0, *column)).unwrap().scale_fill).collect();
    let mut fragments: Vec<_> = (0..128).map(|column| RangeRef::cell(CellRef::new(0, column))).collect();
    for _ in 0..4 { fragments.extend((0..64).map(|column| RangeRef::cell(CellRef::new(0, column)))); }
    workbook.sheet_mut(0).unwrap().cond_formats[0].ranges = fragments;
    let mut cache = CfCache::new();
    for (column, expected) in columns.iter().zip(expected) {
        assert_eq!(cache.look(&workbook, 0, CellRef::new(0, *column)).unwrap().scale_fill, expected);
    }
    let mut style = Style::default(); style.font.bold = true;
    workbook.sheet_mut(0).unwrap().cond_formats[0].rule = CfRule::Duplicate { style: Box::new(style) };
    let mut cache = CfCache::new();
    for column in columns { assert!(cache.look(&workbook, 0, CellRef::new(0, column)).is_none()); }
}

#[test]
fn xlsx_chart_hidden_sources_roundtrip_and_do_not_affect_pixels() {
    let mut source = workbook();
    let sheet = source.sheet_mut(0).unwrap();
    sheet.rows.get_mut(&3).unwrap().hidden = true;
    let mut hidden = sheet.charts[0].series[0].clone();
    hidden.name = Some("Hidden series".into());
    hidden.values = "Sheet1!B3:B6".into();
    hidden.color = Some(Color::Rgb(0xcc2222));
    sheet.charts[0].series.push(hidden);
    sheet.set_value(CellRef::new(2, 1), CellValue::Number(1_000.0));
    let render = |wb: &Workbook| {
        let encoded = gridcraft_xlsx::write_xlsx(wb).unwrap();
        let (decoded, _) = gridcraft_xlsx::read_xlsx(&encoded).unwrap();
        assert_eq!(decoded.sheets[0].charts[0].show_hidden_data, wb.sheets[0].charts[0].show_hidden_data);
        let mut reader = WorkbookReader::from_workbook(decoded, String::new()).unwrap();
        let top = reader.sheet(0).unwrap()["rowEdges"][8].as_f64().unwrap();
        reader.render(0, 0.0, top, 1.0, 400, 200).unwrap().1
    };
    let baseline = render(&source);
    source.sheet_mut(0).unwrap().set_value(CellRef::new(3, 0), CellValue::Number(7_000.0));
    source.sheet_mut(0).unwrap().set_value(CellRef::new(2, 1), CellValue::Number(9_000.0));
    assert_eq!(render(&source), baseline, "Hidden row and hidden series must not change chart pixels");
    source.sheet_mut(0).unwrap().charts[0].show_hidden_data = true;
    assert_ne!(render(&source), baseline, "plotVisOnly=false must retain authored hidden data");
}

#[test]
fn xlsx_dynamic_array_saved_spills_survive_import_copy_and_chart_resolution() {
    // Actual XLSX bytes, including the cm-marked dynamic anchor and saved follower <v>s.
    // Values deliberately differ from SEQUENCE(3,2), so evaluating is not a valid fix.
    let bytes = worksheet_package(r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>
        <row r="1"><c r="A1" cm="1"><f t="array" ref="A1:B3">_xlfn.SEQUENCE(3,2)</f><v>19</v></c><c r="B1"><v>20</v></c><c r="D1"><f t="array" ref="D1:D2">A1:A2*2</f><v>38</v></c></row>
        <row r="2"><c r="A2"><v>21</v></c><c r="B2"><v>22</v></c><c r="D2"><v>42</v></c></row>
        <row r="3"><c r="A3"><v>23</v></c><c r="B3"><v>24</v></c></row>
        </sheetData></worksheet>"#);
    let mut reader = WorkbookReader::open(&bytes).unwrap();
    let sheet = reader.workbook.sheet(0).unwrap();
    let anchor = sheet.cell(CellRef::new(0, 0)).unwrap().formula.as_ref().unwrap();
    assert_eq!(anchor.text, "SEQUENCE(3,2)");
    assert_eq!(anchor.array, None, "dynamic anchor must not become a legacy CSE formula");
    assert_eq!(sheet.cell(CellRef::new(0, 3)).unwrap().formula.as_ref().unwrap().array,
        Some(RangeRef::new(CellRef::new(0, 3), CellRef::new(1, 3))));
    assert_eq!(reader.text(0, 0, 0, 2, 1).unwrap()["text"], "19\t20\n21\t22\n23\t24\n");
    assert_eq!(reader.text(0, 0, 3, 1, 3).unwrap()["text"], "38\n42\n");
    let mut chart = workbook().sheet(0).unwrap().charts[0].clone();
    chart.series[0].values = "Sheet1!$A$1:$A$3".into();
    chart.series[0].categories = Some("Sheet1!$B$1:$B$3".into());
    let data = gridcraft_chart::resolve(&reader.workbook, 0, &chart);
    assert_eq!(data.series[0].values, vec![Some(19.0), Some(21.0), Some(23.0)]);
    assert_eq!(data.categories, vec!["20", "22", "24"]);
    assert!(gridcraft_chart::cached_values(&reader.workbook, 0, "SEQUENCE(3,2)").is_empty(),
        "unsupported expressions still must not execute");
}

#[test]
fn imported_merge_extent_matches_explicit_print_area_and_keeps_tsv() {
    use gridcraft_engine::cmd::print::print_range;
    use gridcraft_model::Fill;
    for (range, origin) in [("A1:D1", "A1"), ("A1:A4", "A1"), ("C3:F4", "C3")] {
        let merge = RangeRef::parse(range).unwrap();
        let xml = format!(r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="{}"><c r="{origin}" t="inlineStr"><is><t>MERGED</t></is></c></row></sheetData><mergeCells count="1"><mergeCell ref="{range}"/></mergeCells></worksheet>"#, merge.start.row + 1);
        let mut reader = WorkbookReader::open(&worksheet_package(&xml)).unwrap();
        assert_eq!(reader.workbook.sheets[0].merges, vec![merge]);
        assert_eq!(print_range(&reader.workbook.sheets[0]), Some(merge));
        let copied = reader.text(0, merge.start.row, merge.start.col, merge.end.row, merge.end.col).unwrap();
        assert_eq!(copied["text"].as_str().unwrap().matches("MERGED").count(), 1);

        // A solid fill makes the clipped portion of an otherwise empty merged range observable.
        let mut style = Style::default();
        style.fill = Fill::solid(Color::Rgb(0xcc2211));
        let style = reader.workbook.styles.intern(style);
        reader.workbook.sheet_mut(0).unwrap().set_style(merge.start, style);
        let automatic = super::super::render(&gridcraft_xlsx::write_xlsx(&reader.workbook).unwrap(), 3, 0, 800, || false).unwrap();
        reader.workbook.sheet_mut(0).unwrap().print.print_area = Some(merge);
        let explicit = super::super::render(&gridcraft_xlsx::write_xlsx(&reader.workbook).unwrap(), 3, 0, 800, || false).unwrap();
        assert_eq!(automatic.data, explicit.data, "automatic extent must paint the entire {range}");
        let image = image::load_from_memory(&explicit.data).unwrap().to_rgb8();
        assert!(image.pixels().filter(|p| p[0] > 150 && p[1] < 80 && p[2] < 80).count() > 50);
        let crop = RangeRef::cell(merge.start);
        reader.workbook.sheet_mut(0).unwrap().print.print_area = Some(crop);
        assert_eq!(print_range(&reader.workbook.sheets[0]), Some(crop));
        let cropped = super::super::render(&gridcraft_xlsx::write_xlsx(&reader.workbook).unwrap(), 3, 0, 800, || false).unwrap();
        assert_ne!(explicit.data, cropped.data, "an explicit print area still crops {range}");
    }
}

#[test]
fn imported_icon_only_cells_keep_cached_values_visible_and_report_omission() {
    let worksheet = |rule: &str| format!(r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><sheetData><row r="1"><c r="A1"><f>1+1</f><v>7</v></c></row></sheetData>{rule}</worksheet>"#);
    let icon = r#"<conditionalFormatting sqref="A1"><cfRule type="iconSet" priority="1"><iconSet iconSet="3Arrows" showValue="0"><cfvo type="num" val="0"/><cfvo type="num" val="5"/><cfvo type="num" val="10"/></iconSet></cfRule></conditionalFormatting>"#;
    let plain_bytes = worksheet_package(&worksheet(""));
    let icon_bytes = worksheet_package(&worksheet(icon));
    let mut plain = WorkbookReader::open(&plain_bytes).unwrap();
    let mut icons = WorkbookReader::open(&icon_bytes).unwrap();
    assert_eq!(icons.text(0, 0, 0, 0, 0).unwrap()["text"], "7\n");
    let mut cache = gridcraft_engine::cf::CfCache::new();
    assert!(cache.look(&icons.workbook, 0, CellRef::new(0, 0)).unwrap().icon.is_some());
    assert!(icons.info()["warnings"].as_array().unwrap().iter()
        .any(|v| v.as_str().unwrap().contains("icons are omitted")));
    let reference = plain.render(0, 0.0, 0.0, 1.0, 320, 80).unwrap().1;
    assert_eq!(icons.render(0, 0.0, 0.0, 1.0, 320, 80).unwrap().1, reference);
    let image = image::load_from_memory(&reference).unwrap().to_rgb8();
    assert!(image.pixels().filter(|p| p.0.iter().all(|c| *c < 100)).count() > 5, "the saved numeral has actual ink");
    let printed = super::super::render(&icon_bytes, 3, 0, 800, || false).unwrap();
    assert_eq!(printed.data, super::super::render(&plain_bytes, 3, 0, 800, || false).unwrap().data);
    assert!(printed.note.contains("icons omitted"));

    // Data bars are rendered, so their authored hide-value setting remains effective.
    let bar = r#"<conditionalFormatting sqref="A1"><cfRule type="dataBar" priority="1"><dataBar showValue="0"><cfvo type="num" val="0"/><cfvo type="num" val="10"/><color rgb="FF2255CC"/></dataBar></cfRule></conditionalFormatting>"#;
    let mut hidden = WorkbookReader::open(&worksheet_package(&worksheet(bar))).unwrap();
    let mut visible = WorkbookReader::open(&worksheet_package(&worksheet(&bar.replace("showValue=\"0\"", "showValue=\"1\"")))).unwrap();
    let mut cache = gridcraft_engine::cf::CfCache::new();
    let look = cache.look(&hidden.workbook, 0, CellRef::new(0, 0)).unwrap();
    assert!(look.hide_value && look.bar.is_some());
    assert_eq!(hidden.text(0, 0, 0, 0, 0).unwrap()["text"], "7\n");
    assert_ne!(hidden.render(0, 0.0, 0.0, 1.0, 320, 80).unwrap().1,
        visible.render(0, 0.0, 0.0, 1.0, 320, 80).unwrap().1);
}

#[test]
fn imported_negative_date_offsets_keep_saved_local_time_in_render_and_tsv() {
    let xml = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="d"><v>2024-03-15T10:30:00-05:30</v></c><c r="B1" t="d"><v>2024-03-15T10:30:00+05:30</v></c><c r="C1" t="d"><v>2024-03-15T10:30:00Z</v></c></row><row r="2"><c r="A2" t="d"><v>10:30:00-05:30</v></c></row></sheetData></worksheet>"#;
    let mut reader = WorkbookReader::open(&worksheet_package(xml)).unwrap();
    for col in 0..3 {
        assert_eq!(reader.workbook.sheets[0].value(CellRef::new(0, col)).as_f64(), Some(45366.4375));
    }
    assert_eq!(reader.workbook.sheets[0].value(CellRef::new(1, 0)).as_f64(), Some(0.4375));
    assert_eq!(reader.text(0, 0, 0, 0, 2).unwrap()["text"], "45366.4375\t45366.4375\t45366.4375\n");
    assert_eq!(reader.text(0, 1, 0, 1, 0).unwrap()["text"], "0.4375\n");
    let mut reference = WorkbookReader::open(&worksheet_package(&xml.replace("-05:30", "Z"))).unwrap();
    let rendered = reader.render(0, 0.0, 0.0, 2.0, 640, 120).unwrap().1;
    assert_eq!(rendered, reference.render(0, 0.0, 0.0, 2.0, 640, 120).unwrap().1);
    let image = image::load_from_memory(&rendered).unwrap().to_rgb8();
    assert!(image.pixels().filter(|p| p.0.iter().all(|c| *c < 100)).count() > 20);
}

fn worksheet_with_styles(worksheet: &str, styles: &str) -> Vec<u8> {
    let bytes = worksheet_package(worksheet);
    let mut input = zip::ZipArchive::new(Cursor::new(bytes)).unwrap();
    let mut output = zip::ZipWriter::new(Cursor::new(Vec::new()));
    for index in 0..input.len() {
        let mut entry = input.by_index(index).unwrap();
        let entry_name = entry.name().unwrap().into_owned();
        output.start_file(&entry_name, zip::write::SimpleFileOptions::default()).unwrap();
        if entry_name == "xl/styles.xml" { output.write_all(styles.as_bytes()).unwrap(); }
        else { std::io::copy(&mut entry, &mut output).unwrap(); }
    }
    output.finish().unwrap().into_inner()
}

#[test]
fn imported_default_xf_preserves_formats_blank_fills_and_explicit_overrides() {
    let default_xf = r#"<xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>"#;
    let styles = r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="2"><font/><font><b/></font></fonts><fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="solid"><fgColor rgb="FFCC2211"/></patternFill></fill></fills><borders count="1"><border/></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="2"><xf numFmtId="2" fontId="1" fillId="1" borderId="0" applyNumberFormat="1" applyFont="1" applyFill="1"/><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellXfs></styleSheet>"#;
    let xml = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><sheetData><row r="1"><c r="A1"><v>1.2</v></c><c r="B1" s="0"><f>1+1</f><v>2.5</v></c><c r="C1" s="1"><v>3.5</v></c></row><row r="2" s="1" customFormat="1"><c r="A2" s="0"><v>4.5</v></c></row></sheetData></worksheet>"#;
    let mut reader = WorkbookReader::open(&worksheet_with_styles(xml, styles)).unwrap();
    let default = reader.workbook.styles.get(gridcraft_model::StyleId::DEFAULT);
    assert_eq!(default.num_fmt.as_str(), "0.00");
    assert!(default.font.bold);
    assert_eq!(default.fill, gridcraft_model::Fill::solid(Color::Rgb(0xcc2211)));
    assert_eq!(reader.text(0, 0, 0, 0, 2).unwrap()["text"], "1.20\t2.50\t3.5\n");
    assert_eq!(reader.text(0, 1, 0, 1, 0).unwrap()["text"], "4.50\n");
    let sheet = reader.sheet(0).unwrap();
    let columns = sheet["columnEdges"].as_array().unwrap();
    let rows = sheet["rowEdges"].as_array().unwrap();
    let width = columns[2].as_f64().unwrap() as u32;
    let height = rows[1].as_f64().unwrap() as u32;

    // The same authored style at nonzero XF1 is an independent native rendering reference.
    let explicit_styles = styles.replace("<cellXfs count=\"2\">", &format!("<cellXfs count=\"3\">{default_xf}"));
    let explicit_xml = xml.replace("s=\"1\"", "s=\"2\"").replace("s=\"0\"", "s=\"1\"")
        .replace("r=\"A1\"", "r=\"A1\" s=\"1\"");
    let mut explicit = WorkbookReader::open(&worksheet_with_styles(&explicit_xml, &explicit_styles)).unwrap();
    assert_eq!(reader.render(0, 0.0, 0.0, 1.0, width, height).unwrap().1,
        explicit.render(0, 0.0, 0.0, 1.0, width, height).unwrap().1);
    let full = reader.render(0, 0.0, 0.0, 1.0, 400, 80).unwrap().1;
    let image = image::load_from_memory(&full).unwrap().to_rgb8();
    let blank_column = columns[3].as_f64().unwrap() as u32 + 5;
    assert_eq!(image.get_pixel(blank_column, 5).0, [0xcc, 0x22, 0x11], "an absent D1 cell uses the imported default fill");
    let inherited_column = columns[1].as_f64().unwrap() as u32 + 5;
    assert_eq!(image.get_pixel(inherited_column, height + 5).0, [255, 255, 255], "absent B2 keeps its explicit row-format override");
    assert!(!reader.workbook.styles.get(reader.workbook.sheets[0].style_id(CellRef::new(0, 2))).font.bold);
}

#[test]
fn imported_default_xf_keeps_visible_fills_with_sparse_overflow_neighbours() {
    let styles = r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font/></fonts><fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="solid"><fgColor rgb="FFCC2211"/></patternFill></fill></fills><borders count="1"><border/></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs><cellXfs count="2"><xf numFmtId="0" fontId="0" fillId="1" borderId="0" applyFill="1"/><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellXfs></styleSheet>"#;
    for gridlines in [0, 1] {
        let xml = format!(r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="{gridlines}"/></sheetViews><cols><col min="2" max="2" style="1"/></cols><sheetData><row r="1"><c r="A1" s="1"/><c r="F1"><f>1+1</f><v>7</v></c><c r="SR1" t="inlineStr"><is><t>FAR</t></is></c></row><row r="2" s="1" customFormat="1"><c r="A2" s="0"/></row><row r="3" s="0" customFormat="1"/></sheetData></worksheet>"#);
        let mut reader = WorkbookReader::open(&worksheet_with_styles(&xml, styles)).unwrap();
        let reference_xml = xml.replace(r#"<c r="SR1" t="inlineStr"><is><t>FAR</t></is></c>"#, "");
        let mut reference = WorkbookReader::open(&worksheet_with_styles(&reference_xml, styles)).unwrap();
        let sheet = &reader.workbook.sheets[0];
        let rows = LineIndex::new(&sheet.rows, sheet.default_row_height, ROWS);
        let cols = LineIndex::new(&sheet.cols, sheet.default_col_width, COLUMNS);
        let last_row = rows.at(792.0 / 0.25);
        let last_col = cols.at(1192.0 / 0.25);
        assert!(u64::from(last_row + 1) * u64::from(last_col + 1) <= 60_000);
        assert!(u64::from(last_row + 1) * 512 > 60_000, "far SR1 enters the previous sparse branch");
        assert_eq!(reader.text(0, 0, 5, 0, 5).unwrap()["text"], "7\n");
        assert_eq!(reader.render(0, 0.0, 0.0, 0.0625, 1024, 1024).err().as_deref(),
            Some("Worksheet formatting exceeds the visible-cell limit; zoom in or reduce the print range"));
        let actual = reader.render(0, 0.0, 0.0, 0.25, 1192, 792).unwrap().1;
        assert_eq!(actual, reference.render(0, 0.0, 0.0, 0.25, 1192, 792).unwrap().1,
            "offscreen stored neighbours must not erase visible formatting or gridlines");
        let image = image::load_from_memory(&actual).unwrap().to_rgb8();
        let center = |row, col| (((cols.start(col) + cols.start(col + 1)) * 0.125) as u32,
            ((rows.start(row) + rows.start(row + 1)) * 0.125) as u32);
        for (row, col, expected) in [
            (0, 0, [255, 255, 255]), // Explicit stored no-fill overrides the workbook default.
            (0, 1, [255, 255, 255]), // An absent cell inherits its no-fill column.
            (0, 3, [0xcc, 0x22, 0x11]), // An absent cell uses the imported default.
            (1, 2, [255, 255, 255]), // An absent cell inherits its no-fill row.
            (1, 0, [0xcc, 0x22, 0x11]), // Stored XF0 overrides that no-fill row.
            (2, 1, [0xcc, 0x22, 0x11]), // Explicit row XF0 takes precedence over the column.
        ] {
            let (x, y) = center(row, col);
            assert_eq!(image.get_pixel(x, y).0, expected, "row={row}, col={col}, gridlines={gridlines}");
        }
    }
}

#[test]
fn oversized_absent_cell_formatting_is_an_error_while_plain_sparse_rendering_remains_available() {
    use gridcraft_engine::cmd::print::{layouts, render_pdf, render_raster, render_raster_region, PrintOptions};
    use gridcraft_model::Fill;
    let xml = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><sheetData><row r="1"><c r="A1"><f>1+1</f><v>7</v></c></row></sheetData></worksheet>"#;
    let mut plain = WorkbookReader::open(&worksheet_package(xml)).unwrap();
    let mut fill = Style::default();
    fill.fill = Fill::solid(Color::Rgb(0xcc2211));
    let fill = plain.workbook.styles.intern(fill);
    // Unrelated row/column formatting must not reject a large plain viewport.
    plain.workbook.sheet_mut(0).unwrap().rows.insert(9000, LineInfo { style: Some(fill), ..Default::default() });
    plain.workbook.sheet_mut(0).unwrap().cols.insert(511, LineInfo { style: Some(fill), ..Default::default() });
    let mut font_only = Style::default();
    font_only.font.bold = true;
    let font_only = plain.workbook.styles.intern(font_only);
    plain.workbook.sheet_mut(0).unwrap().rows.insert(0, LineInfo { style: Some(font_only), ..Default::default() });
    let baseline = plain.render(0, 0.0, 0.0, 0.0625, 1024, 1024).unwrap().1;
    assert!(!baseline.is_empty());
    let expected = "Worksheet formatting exceeds the visible-cell limit; zoom in or reduce the print range";
    for row_style in [true, false] {
        let mut styled = plain.workbook.clone();
        if row_style { styled.sheet_mut(0).unwrap().rows.insert(0, LineInfo { style: Some(fill), ..Default::default() }); }
        else { styled.sheet_mut(0).unwrap().cols.insert(0, LineInfo { style: Some(fill), ..Default::default() }); }
        let mut reader = WorkbookReader::from_workbook(styled, String::new()).unwrap();
        assert_eq!(reader.render(0, 0.0, 0.0, 0.0625, 1024, 1024).err().as_deref(), Some(expected));
        assert_eq!(reader.text(0, 0, 0, 0, 0).unwrap()["text"], "7\n", "render limits must not evaluate or discard saved values");

        // Compact authored rows fit more than 60,000 cells on one page at the existing 10% scale floor.
        reader.workbook.sheet_mut(0).unwrap().default_row_height = 12.0;
        // Print/PDF entry points must propagate the same failure, never partial success.
        reader.workbook.sheet_mut(0).unwrap().print.print_area = Some(RangeRef::new(CellRef::new(0, 0), CellRef::new(699, 99)));
        let pages = layouts(&reader.workbook, &PrintOptions { fit_to_page: Some(true), ..Default::default() });
        assert_eq!(pages.iter().map(|page| page.pages.len()).sum::<usize>(), 1);
        let (ri, ci) = pages[0].pages[0];
        let (r0, r1) = pages[0].row_bands[ri];
        let (c0, c1) = pages[0].col_bands[ci];
        assert!(u64::from(r1 - r0 + 1) * u64::from(c1 - c0 + 1) > 60_000);
        assert_eq!(render_pdf(&reader.workbook, &pages, "Document", "").err().as_deref(), Some(expected));
        assert_eq!(render_raster(&reader.workbook, &pages, "Document", "", 612, 792, 1.0, 1, 1).err().as_deref(), Some(expected));
        assert_eq!(render_raster_region(&reader.workbook, &pages, "Document", "", 612, 792,
            1.0, 1.0, 0.0, 0.0, 1, 1).err().as_deref(), Some(expected));
    }
}

#[test]
fn imported_long_wrapped_cell_keeps_saved_text_and_reports_the_line_limit() {
    let styles = r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font><sz val="11"/><name val="Courier New"/></font></fonts><fills count="1"><fill><patternFill patternType="none"/></fill></fills><borders count="1"><border/></borders><cellXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" applyAlignment="1"><alignment wrapText="1" vertical="top"/></xf></cellXfs></styleSheet>"#;
    let package = |text: &str| {
        let xml = format!(r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><cols><col min="1" max="1" width="5" customWidth="1"/></cols><sheetData><row r="1" ht="120" customHeight="1"><c r="A1" t="inlineStr"><is><t xml:space="preserve">{text}</t></is></c></row></sheetData></worksheet>"#);
        worksheet_with_styles(&xml, styles)
    };
    let text = "W".repeat(32_767); // Excel's ordinary maximum cell text length.
    let mut reader = WorkbookReader::open(&package(&text)).unwrap();
    assert_eq!(reader.text(0, 0, 0, 0, 0).unwrap()["text"], format!("{text}\n"));
    assert_eq!(reader.render(0, 0.0, 0.0, 1.0, 160, 160).err().as_deref(),
        Some("Worksheet wrapped text exceeds the line limit"));
    assert_eq!(super::super::render(&package(&text), 3, 0, 800, || false).err().as_deref(),
        Some("Worksheet wrapped text exceeds the line limit"));

    // A supported long cell must draw exactly its explicit native-width line equivalent.
    let text = "W".repeat(1200);
    let mut supported = WorkbookReader::open(&package(&text)).unwrap();
    let width = supported.workbook.sheets[0].col_width(0) - 4.0;
    // Grid's raster Courier maps to this exact pinned WordCraft face/shaper.
    // Use core's existing direct font dependency, without adding gridcraft-pdf to Cargo.
    let face = wordcraft_fonts::word::resolve("Courier New", false, false).face;
    let size = 11.0f32 / 0.75;
    let native_width = |text: &str| {
        let glyphs = wordcraft_fonts::shape(&face, text, &[], |c| c).expect("the bundled Word fixture must shape successfully");
        assert!(!glyphs.is_empty() && glyphs.iter().all(|g| g.gid != 0),
            "The native width oracle requires actual covered W glyphs");
        glyphs.iter().fold(0.0f32, |x, g| x + g.x_advance as f32 * (size / face.upem.max(1.0) as f32))
    };
    let glyph = native_width("W");
    assert!(glyph > 0.0);
    let count = (width / glyph).floor() as usize;
    assert!((2..=10).contains(&count));
    assert!(native_width(&"W".repeat(count)) <= width);
    assert!(native_width(&"W".repeat(count + 1)) > width);
    let explicit = text.as_bytes().chunks(count).map(|part| std::str::from_utf8(part).unwrap()).collect::<Vec<_>>().join("\n");
    let mut reference = WorkbookReader::open(&package(&explicit)).unwrap();
    let actual = supported.render(0, 0.0, 0.0, 1.0, 160, 160).unwrap().1;
    assert_eq!(actual, reference.render(0, 0.0, 0.0, 1.0, 160, 160).unwrap().1);
    let image = image::load_from_memory(&actual).unwrap().to_rgb8();
    assert!(image.pixels().filter(|p| p.0.iter().all(|c| *c < 100)).count() > 40);
    assert_eq!(supported.text(0, 0, 0, 0, 0).unwrap()["text"], format!("{text}\n"));
}

#[test]
fn imported_filtered_rows_keep_small_visible_fills_and_hidden_origin_merges() {
    let styles = r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font/></fonts><fills count="1"><fill><patternFill patternType="solid"><fgColor rgb="FFCC2211"/></patternFill></fill></fills><borders count="1"><border/></borders><cellXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" applyFill="1"/></cellXfs></styleSheet>"#;
    let package = |hidden: bool| {
        let last = if hidden { 12_002 } else { 2 };
        let mut rows = String::from(r#"<row r="1"><c r="A1" t="inlineStr"><is><t>TOP</t></is></c></row>"#);
        if hidden {
            rows.push_str(r#"<row r="2" hidden="1"><c r="B2" t="inlineStr"><is><t>MERGED</t></is></c></row>"#);
            for row in 3..last { rows.push_str(&format!(r#"<row r="{row}" hidden="1"/>"#)); }
        }
        rows.push_str(&format!(r#"<row r="{last}"><c r="A{last}" t="inlineStr"><is><t>BOTTOM</t></is></c>{}</row>"#,
            if hidden { "" } else { r#"<c r="B2" t="inlineStr"><is><t>MERGED</t></is></c>"# }));
        let xml = format!(r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><sheetData>{rows}</sheetData><mergeCells count="1"><mergeCell ref="B2:C{last}"/></mergeCells></worksheet>"#);
        worksheet_with_styles(&xml, styles)
    };
    let mut filtered = WorkbookReader::open(&package(true)).unwrap();
    let mut compact = WorkbookReader::open(&package(false)).unwrap();
    assert_eq!(filtered.workbook.sheets[0].rows.values().filter(|row| row.hidden).count(), 12_000);
    let geometry = filtered.sheet(0).unwrap();
    assert_eq!(geometry["rowEdges"][1], geometry["rowEdges"][12_001]);
    assert_eq!(filtered.text(0, 0, 0, 12_001, 2).unwrap()["text"], compact.text(0, 0, 0, 1, 2).unwrap()["text"]);
    let actual = filtered.render(0, 0.0, 0.0, 1.0, 400, 40).unwrap().1;
    assert_eq!(actual, compact.render(0, 0.0, 0.0, 1.0, 400, 40).unwrap().1);
    let image = image::load_from_memory(&actual).unwrap().to_rgb8();
    assert_eq!(image.get_pixel(390, 10).0, [0xcc, 0x22, 0x11]);
    assert!(image.pixels().filter(|p| p.0.iter().all(|c| *c < 100)).count() > 40);
    assert_eq!(filtered.text(0, 12_001, 1, 12_001, 2).unwrap()["text"], "MERGED\t\n");
    // The existing oversized_absent_cell_formatting... fixture separately retains
    // the same truthful error for >60,000 positive-area paint candidates.
}

fn worksheet_print_areas(name: &str, area: &str) -> Vec<u8> {
    let xml = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>FIRST</t></is></c><c r="D1" t="inlineStr"><is><t>SECOND</t></is></c></row></sheetData></worksheet>"#;
    let bytes = worksheet_package(xml);
    let mut input = zip::ZipArchive::new(Cursor::new(bytes)).unwrap();
    let mut output = zip::ZipWriter::new(Cursor::new(Vec::new()));
    for index in 0..input.len() {
        let mut entry = input.by_index(index).unwrap();
        let entry_name = entry.name().unwrap().into_owned();
        output.start_file(&entry_name, zip::write::SimpleFileOptions::default()).unwrap();
        if entry_name == "xl/workbook.xml" {
            output.write_all(format!(r#"<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="{name}" sheetId="1" r:id="rId1"/></sheets><definedNames><definedName name="_xlnm.Print_Area" localSheetId="0">{area}</definedName></definedNames></workbook>"#).as_bytes()).unwrap();
        } else { std::io::copy(&mut entry, &mut output).unwrap(); }
    }
    output.finish().unwrap().into_inner()
}

#[test]
fn imported_disjoint_print_areas_report_failure_without_losing_grid_content() {
    let bytes = worksheet_print_areas("Sheet1", "Sheet1!$A$1:$B$2,Sheet1!$D$1:$E$2");
    let mut reader = WorkbookReader::open(&bytes).unwrap();
    assert!(reader.info()["warnings"].as_array().unwrap().iter().any(|v| v.as_str().unwrap().contains("Disjoint")));
    assert_eq!(reader.text(0, 0, 0, 0, 3).unwrap()["text"], "FIRST\t\t\tSECOND\n");
    let grid = reader.render(0, 0.0, 0.0, 1.0, 400, 80).unwrap().1;
    assert!(image::load_from_memory(&grid).unwrap().to_rgb8().pixels().filter(|p| p.0.iter().all(|c| *c < 100)).count() > 20);
    let expected = "Disjoint worksheet print areas are unsupported; use Normal grid view or a single print area";
    assert_eq!(super::super::render(&bytes, 3, 0, 800, || false).err().as_deref(), Some(expected));
    assert_eq!(super::super::render_region(&bytes, 3, 0, super::super::Region {
        left: 0.0, top: 0.0, right: 0.5, bottom: 0.5, width: 100, height: 100,
    }, || false).err().as_deref(), Some(expected));
    assert_eq!(reader.text(0, 0, 3, 0, 3).unwrap()["text"], "SECOND\n");

    // Both a comma and an escaped apostrophe belong to this single sheet name.
    let single = worksheet_print_areas("Q1, Q2's", "'Q1, Q2''s'!$A$1:$B$2");
    let (workbook, report) = gridcraft_xlsx::read_xlsx(&single).unwrap();
    assert!(!report.unsupported_print_areas);
    assert_eq!(workbook.sheets[0].print.print_area, RangeRef::parse("A1:B2"));
    let printed = super::super::render(&single, 3, 0, 800, || false).unwrap();
    assert_eq!(printed.pages, 1);
    assert!(image::load_from_memory(&printed.data).unwrap().to_rgb8().pixels().filter(|p| p.0.iter().all(|c| *c < 100)).count() > 10);
}


#[test]
fn imported_text_box_keeps_the_501st_line_and_reports_the_shared_line_limit() {
    use gridcraft_engine::cmd::print::{layouts, render_pdf, PrintOptions};
    use gridcraft_model::{Shape, ShapeKind};

    let package = |prefix: usize, tail: &str| {
        let mut book = Workbook::new();
        let sheet = book.sheet_mut(0).unwrap();
        sheet.show_gridlines = false;
        sheet.print.gridlines = false;
        sheet.shapes.push(Shape {
            id: 1, kind: ShapeKind::TextBox,
            anchor: Anchor { cell: CellRef::new(0, 0), dx: 0.0, dy: 0.0,
                width: 240.0, height: 12_000.0, mode: AnchorMode::MoveOnly },
            fill: Color::Auto, line: Color::Auto,
            text: format!("{}{tail}", "\n".repeat(prefix)),
            format: Default::default(), math: Default::default(),
        });
        gridcraft_xlsx::write_xlsx(&book).unwrap()
    };
    let bytes = package(500, "TAIL_501");
    let mut reader = WorkbookReader::open(&bytes).unwrap();
    let shape = &reader.workbook.sheets[0].shapes[0];
    assert_eq!(shape.kind, ShapeKind::TextBox);
    assert_eq!(shape.text, format!("{}TAIL_501", "\n".repeat(500)));
    assert_eq!(shape.text.split('\n').count(), 501);
    assert!(shape.anchor.height > 9000.0);

    // Only the 501st line has ink: a preceding blank paragraph is still a real line.
    // Place that line in the viewport using the existing 11pt/120% shape line spacing.
    let line_height = 11.0 / 0.75 * 1.2;
    let top = 500.0 * line_height - 40.0;
    let actual = reader.render(0, 0.0, top, 1.0, 160, 80).unwrap().1;
    let image = image::load_from_memory(&actual).unwrap().to_rgb8();
    let dark = |pixel: &image::Rgb<u8>| pixel.0.iter().all(|c| *c < 100);
    assert!(image.enumerate_pixels().filter(|(_, y, pixel)| (32..68).contains(y) && dark(pixel)).count() > 40,
        "The imported tail beyond the old 500-line truncation must paint at its own baseline");
    let mut blank = WorkbookReader::open(&package(500, "")).unwrap();
    let control = image::load_from_memory(&blank.render(0, 0.0, top, 1.0, 160, 80).unwrap().1)
        .unwrap().to_rgb8();
    assert_eq!(control.pixels().filter(|pixel| dark(pixel)).count(), 0,
        "The witness must not be supplied by a frame, gridline or earlier paragraph");

    let pages = layouts(&reader.workbook, &PrintOptions { fit_to_page: Some(false), ..Default::default() });
    let (pdf, count) = render_pdf(&reader.workbook, &pages, "Text box", "").unwrap();
    assert!(count > 1);
    assert!(pdf.windows(b"(TAIL_501)".len()).any(|bytes| bytes == b"(TAIL_501)"),
        "The shared print traversal must retain the accepted tail command too");

    let too_many = package(2000, "TAIL_2001");
    let mut oversized = WorkbookReader::open(&too_many).unwrap();
    assert_eq!(oversized.workbook.sheets[0].shapes[0].text.split('\n').count(), 2001);
    let error = "Worksheet wrapped text exceeds the line limit";
    assert_eq!(oversized.render(0, 0.0, 0.0, 1.0, 160, 80).err().as_deref(), Some(error));
    assert_eq!(super::super::render(&too_many, 3, 0, 800, || false).err().as_deref(), Some(error));
}


#[test]
fn imported_vertical_cell_keeps_its_501st_grapheme_and_bounds_work() {
    let package = |prefix: usize, tail: &str| {
        let mut book = Workbook::new();
        let mut style = Style::default();
        style.align.rotation = 255;
        style.align.v = gridcraft_model::VAlign::Top;
        let style = book.styles.intern(style);
        let sheet = book.sheet_mut(0).unwrap();
        sheet.show_gridlines = false;
        sheet.print.gridlines = false;
        sheet.set_value(CellRef::new(0, 0), CellValue::Text(format!("{}{tail}", " ".repeat(prefix)).into()));
        sheet.set_style(CellRef::new(0, 0), style);
        sheet.merges.push(RangeRef::new(CellRef::new(0, 0), CellRef::new(999, 0)));
        gridcraft_xlsx::write_xlsx(&book).unwrap()
    };
    let text = format!("{}E\u{301}", " ".repeat(500));
    let mut reader = WorkbookReader::open(&package(500, "E\u{301}")).unwrap();
    assert_eq!(reader.text(0, 0, 0, 0, 0).unwrap()["text"], format!("{text}\n"));
    let line_height = 11.0 / 0.75 * 1.2;
    let top = 500.0 * line_height - 20.0;
    let actual = image::load_from_memory(&reader.render(0, 0.0, top, 1.0, 80, 60).unwrap().1).unwrap().to_rgb8();
    let dark = |p: &image::Rgb<u8>| p.0.iter().all(|c| *c < 100);
    assert!(actual.pixels().filter(|p| dark(p)).count() > 10,
        "The 501st grapheme must paint inside the tall imported merge");
    let mut blank = WorkbookReader::open(&package(500, "")).unwrap();
    let control = image::load_from_memory(&blank.render(0, 0.0, top, 1.0, 80, 60).unwrap().1).unwrap().to_rgb8();
    assert_eq!(control.pixels().filter(|p| dark(p)).count(), 0);
    let mut oversized = WorkbookReader::open(&package(2000, "E")).unwrap();
    assert_eq!(oversized.render(0, 0.0, 0.0, 1.0, 80, 60).err().as_deref(),
        Some("Worksheet stacked text exceeds the line limit"));
}

#[test]
fn imported_picture_detail_keeps_available_source_pixels() {
    use gridcraft_engine::cmd::print::{layouts, render_raster_region, PrintOptions};
    use gridcraft_pdf::PdfDoc;
    let pixels = image::RgbaImage::from_fn(1200, 100, |x, _| {
        let v = if x % 2 == 0 { 0 } else { 255 };
        image::Rgba([v, v, v, 255])
    });
    let mut png = Cursor::new(Vec::new());
    image::DynamicImage::ImageRgba8(pixels.clone()).write_to(&mut png, image::ImageFormat::Png).unwrap();
    let mut book = Workbook::new();
    let sheet = book.sheet_mut(0).unwrap();
    sheet.print.gridlines = false;
    sheet.images.push(Image { id: 1, anchor: Anchor { cell: CellRef::new(0, 0),
        dx: 0.0, dy: 0.0, width: 480.0, height: 40.0, mode: AnchorMode::MoveOnly },
        data: png.into_inner().into(), mime: "image/png".into(), alt: "Detail witness".into() });
    let reader = WorkbookReader::open(&gridcraft_xlsx::write_xlsx(&book).unwrap()).unwrap();
    let pages = layouts(&reader.workbook, &PrintOptions { fit_to_page: Some(false), ..Default::default() });
    assert_eq!(pages.iter().map(|p| p.pages.len()).sum::<usize>(), 1);
    let page = &pages[0];
    assert_eq!(page.scale, 1.0);
    for scale in [4.0, 8.0] {
        let dx = -(page.margins[0] as f64 + 80.0) * scale;
        let dy = -(page.margins[2] as f64 + 5.0) * scale;
        let actual = render_raster_region(&reader.workbook, &pages, "", "", 256, 80,
            scale, scale, dx, dy, 1, 1).unwrap();
        // Independent oracle: the source's exact RGBA pixels are drawn without the XLSX decoder.
        let mut expected = PdfDoc::new_raster_region(256, 80, scale, scale, dx, dy).unwrap();
        expected.add_page(page.page_w, page.page_h).image_rgba(
            gridcraft_pdf::Rect::new(page.margins[0], page.margins[2], 360.0, 30.0),
            pixels.as_raw(), [1200, 100]);
        let expected = expected.finish_raster().unwrap();
        assert_eq!(actual.pixels, expected.pixels, "The {scale}x crop must not use the old 750px downsample");
    }
}

#[test]
fn imported_conditional_formats_combine_disjoint_properties_and_keep_priority() {
    use gridcraft_model::{Fill, PatternType};
    let styles = r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font/></fonts><fills count="1"><fill><patternFill patternType="none"/></fill></fills><borders count="1"><border/></borders><cellXfs count="1"><xf fontId="0" fillId="0" borderId="0"/></cellXfs><dxfs count="3"><dxf><font><b/></font></dxf><dxf><fill><patternFill patternType="solid"><fgColor rgb="FF009944"/></patternFill></fill></dxf><dxf><fill><patternFill patternType="solid"><fgColor rgb="FFDD1100"/></patternFill></fill></dxf></dxfs></styleSheet>"#;
    let xml = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><sheetData><row r="1"><c r="A1"><v>7</v></c></row></sheetData><conditionalFormatting sqref="A1"><cfRule type="cellIs" dxfId="0" priority="1" operator="greaterThan"><formula>0</formula></cfRule><cfRule type="cellIs" dxfId="1" priority="2" operator="greaterThan"><formula>0</formula></cfRule><cfRule type="cellIs" dxfId="2" priority="3" operator="greaterThan"><formula>0</formula></cfRule></conditionalFormatting></worksheet>"#;
    let mut reader = WorkbookReader::open(&worksheet_with_styles(xml, styles)).unwrap();
    let at = CellRef::new(0, 0);
    let look = gridcraft_engine::cf::CfCache::new().look(&reader.workbook, 0, at).unwrap().style.unwrap();
    assert!(look.font.bold);
    assert_eq!(look.fill, Fill::solid(Color::Rgb(0x009944)));
    let rendered = image::load_from_memory(&reader.render(0, 0.0, 0.0, 1.0, 80, 40).unwrap().1).unwrap().to_rgb8();
    assert_eq!(rendered.get_pixel(5, 5).0, [0, 0x99, 0x44]);
    reader.workbook.sheet_mut(0).unwrap().cond_formats[0].stop_if_true = true;
    let stopped = gridcraft_engine::cf::CfCache::new().look(&reader.workbook, 0, at).unwrap().style.unwrap();
    assert!(stopped.font.bold);
    assert_eq!(stopped.fill.pattern, PatternType::None);
}

#[test]
fn imported_conditional_defaults_differ_from_absent_properties_and_roundtrip() {
    use gridcraft_model::{BorderStyle, PatternType};
    use gridcraft_model::style::differential as dxf;
    let styles = r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><numFmts count="1"><numFmt numFmtId="164" formatCode="[Red]0"/></numFmts><fonts count="1"><font><b/></font></fonts><fills count="1"><fill><patternFill patternType="solid"><fgColor rgb="FFDD1100"/></patternFill></fill></fills><borders count="1"><border><left style="thin"/></border></borders><cellXfs count="1"><xf numFmtId="164" fontId="0" fillId="0" borderId="0"/></cellXfs><dxfs count="2"><dxf><font><b val="0"/><color auto="1"/></font><fill><patternFill patternType="none"/></fill><border><left style="none"/></border></dxf><dxf><font><b/><i/><color rgb="FF2255CC"/></font><fill><patternFill patternType="solid"><fgColor rgb="FF009944"/></patternFill></fill><border><left style="thick"/></border></dxf></dxfs></styleSheet>"#;
    let xml = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1"><v>7</v></c></row></sheetData><conditionalFormatting sqref="A1"><cfRule type="cellIs" dxfId="0" priority="1" operator="greaterThan"><formula>0</formula></cfRule><cfRule type="cellIs" dxfId="1" priority="2" operator="greaterThan"><formula>0</formula></cfRule></conditionalFormatting></worksheet>"#;
    let reader = WorkbookReader::open(&worksheet_with_styles(xml, styles)).unwrap();
    let roundtrip = gridcraft_xlsx::read_xlsx(&gridcraft_xlsx::write_xlsx(&reader.workbook).unwrap()).unwrap().0;
    for workbook in [&reader.workbook, &roundtrip] {
        let look = gridcraft_engine::cf::CfCache::new().look(workbook, 0, CellRef::new(0, 0)).unwrap().style.unwrap();
        assert!(!look.font.bold);
        assert!(look.font.italic, "Missing italic on the first rule must not suppress the second rule");
        assert_eq!(look.font.color, Color::Auto);
        assert_eq!(look.fill.pattern, PatternType::None);
        assert_eq!(look.borders.left.style, BorderStyle::None);
        assert_eq!(look.dxf_defaults & (dxf::BOLD | dxf::COLOR | dxf::FILL | dxf::LEFT),
            dxf::BOLD | dxf::COLOR | dxf::FILL | dxf::LEFT);
        let mut cell = workbook.styles.get(workbook.sheets[0].style_id(CellRef::new(0, 0))).clone();
        cell.apply_differential(&look, look.differential_fields());
        assert!(!cell.font.bold);
        assert!(cell.font.italic);
        assert_eq!(cell.fill.pattern, PatternType::None);
        assert_eq!(cell.borders.left.style, BorderStyle::None);
        let mut automatic = WorkbookReader::from_workbook(workbook.clone(), String::new()).unwrap();
        let mut neutral_book = workbook.clone();
        let mut neutral = neutral_book.styles.get(neutral_book.sheets[0].style_id(CellRef::new(0, 0))).clone();
        neutral.num_fmt = gridcraft_model::NumFmt::default();
        let id = neutral_book.styles.intern(neutral);
        neutral_book.sheet_mut(0).unwrap().set_style(CellRef::new(0, 0), id);
        let mut no_number_colour = WorkbookReader::from_workbook(neutral_book, String::new()).unwrap();
        assert_eq!(automatic.render(0, 0.0, 0.0, 1.0, 80, 40).unwrap().1,
            no_number_colour.render(0, 0.0, 0.0, 1.0, 80, 40).unwrap().1,
            "Explicit automatic CF colour overrides a red number format");
    }
}

#[test]
fn imported_blank_default_overrides_roundtrip_without_retaining_plain_blanks() {
    let styles = r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font/></fonts><fills count="2"><fill><patternFill patternType="solid"><fgColor rgb="FFCC2211"/></patternFill></fill><fill><patternFill patternType="none"/></fill></fills><borders count="1"><border/></borders><cellXfs count="2"><xf fontId="0" fillId="0" borderId="0"/><xf fontId="0" fillId="1" borderId="0"/></cellXfs></styleSheet>"#;
    let xml = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><cols><col min="2" max="2" style="1"/><col min="3" max="3" style="0"/></cols><sheetData><row r="1"><c r="A1" s="0"/><c r="B1" s="0"/></row><row r="2" s="1" customFormat="1"><c r="A2" s="0"/></row></sheetData></worksheet>"#;
    let reader = WorkbookReader::open(&worksheet_with_styles(xml, styles)).unwrap();
    let roundtrip = gridcraft_xlsx::read_xlsx(&gridcraft_xlsx::write_xlsx(&reader.workbook).unwrap()).unwrap().0;
    for book in [&reader.workbook, &roundtrip] {
        let sheet = &book.sheets[0];
        assert!(sheet.cell(CellRef::new(0, 0)).is_none(), "A plain default blank stays elided");
        assert!(sheet.cell(CellRef::new(0, 1)).is_some(), "B1 overrides its no-fill column");
        assert!(sheet.cell(CellRef::new(1, 0)).is_some(), "A2 overrides its no-fill row");
        assert_eq!(sheet.style_id(CellRef::new(0, 1)), gridcraft_model::StyleId::DEFAULT);
        assert_eq!(sheet.style_id(CellRef::new(1, 0)), gridcraft_model::StyleId::DEFAULT);
        assert_eq!(sheet.cols.get(&2).unwrap().style, Some(gridcraft_model::StyleId::DEFAULT));
    }
}

#[test]
fn imported_stretched_picture_detail_keeps_both_sampling_axes() {
    use gridcraft_engine::cmd::print::{layouts, render_raster_region, PrintOptions};
    use gridcraft_pdf::PdfDoc;
    let pixels = image::RgbaImage::from_fn(400, 400, |x, y| {
        let v = if (x + y) % 2 == 0 { 0 } else { 255 };
        image::Rgba([v, v, v, 255])
    });
    let mut png = Cursor::new(Vec::new());
    image::DynamicImage::ImageRgba8(pixels.clone()).write_to(&mut png, image::ImageFormat::Png).unwrap();
    for (width, height) in [(80.0, 400.0), (400.0, 80.0)] {
        let mut book = Workbook::new();
        let sheet = book.sheet_mut(0).unwrap();
        sheet.print.gridlines = false;
        sheet.images.push(Image { id: 1, anchor: Anchor { cell: CellRef::new(0, 0),
            dx: 0.0, dy: 0.0, width, height, mode: AnchorMode::MoveOnly }, data: png.get_ref().clone().into(),
            mime: "image/png".into(), alt: "Authored stretch".into() });
        let reader = WorkbookReader::open(&gridcraft_xlsx::write_xlsx(&book).unwrap()).unwrap();
        let pages = layouts(&reader.workbook, &PrintOptions { fit_to_page: Some(false), ..Default::default() });
        assert_eq!(pages.iter().map(|p| p.pages.len()).sum::<usize>(), 1);
        let page = &pages[0];
        assert_eq!(page.scale, 1.0);
        let scale = 2.0;
        let dx = -(page.margins[0] as f64 + 5.0) * scale;
        let dy = -(page.margins[2] as f64 + 5.0) * scale;
        let actual = render_raster_region(&reader.workbook, &pages, "", "", 192, 192,
            scale, scale, dx, dy, 1, 1).unwrap();
        let mut expected = PdfDoc::new_raster_region(192, 192, scale, scale, dx, dy).unwrap();
        expected.add_page(page.page_w, page.page_h).image_rgba(
            gridcraft_pdf::Rect::new(page.margins[0], page.margins[2], width * 0.75, height * 0.75),
            pixels.as_raw(), [400, 400]);
        assert_eq!(actual.pixels, expected.finish_raster().unwrap().pixels,
            "A {width}×{height} anchor requires the original square pixels along its stretched axis");
    }
}

#[test]
fn imported_conditional_fill_and_color_scale_share_priority() {
    use gridcraft_engine::cmd::print::{layouts, render_raster_region, PrintOptions};
    use gridcraft_model::style::differential as dxf;
    let styles = r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font/></fonts><fills count="1"><fill><patternFill patternType="none"/></fill></fills><borders count="1"><border/></borders><cellXfs count="1"><xf fontId="0" fillId="0" borderId="0"/></cellXfs><dxfs count="4"><dxf><fill><patternFill patternType="solid"><fgColor rgb="FFDD1100"/></patternFill></fill></dxf><dxf><font><b/></font></dxf><dxf><fill><patternFill patternType="none"/></fill></dxf><dxf><font><b/></font><fill><patternFill patternType="solid"><fgColor rgb="FFDD1100"/></patternFill></fill></dxf></dxfs></styleSheet>"#;
    let cell_rule = |style, priority, stop| format!(
        r#"<cfRule type="cellIs" dxfId="{style}" priority="{priority}" stopIfTrue="{stop}" operator="greaterThan"><formula>0</formula></cfRule>"#);
    let scale_rule = |priority| format!(
        r#"<cfRule type="colorScale" priority="{priority}"><colorScale><cfvo type="num" val="0"/><cfvo type="num" val="10"/><color rgb="FF009944"/><color rgb="FF009944"/></colorScale></cfRule>"#);
    let red = [0xdd, 0x11, 0x00];
    let green = [0x00, 0x99, 0x44];
    let white = [0xff; 3];
    // XML order deliberately opposes priority in the first case.
    for (name, rules, expected, scale_wins, bold, fill_fields) in [
        ("solid first", format!("{}{}", scale_rule(2), cell_rule(0, 1, 0)), red, false, false, dxf::FILL),
        ("scale first", format!("{}{}", cell_rule(0, 2, 0), scale_rule(1)), green, true, false, 0),
        ("absent fill", format!("{}{}", cell_rule(1, 1, 0), scale_rule(2)), green, true, true, 0),
        ("explicit no fill", format!("{}{}", cell_rule(2, 1, 0), scale_rule(2)), white, false, false, dxf::FILL),
        ("stop if true", format!("{}{}", cell_rule(1, 1, 1), scale_rule(2)), white, false, true, 0),
        ("lower font survives", format!("{}{}", scale_rule(1), cell_rule(3, 2, 0)), green, true, true, 0),
    ] {
        let xml = format!(r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><sheetData><row r="1"><c r="A1"><v>7</v></c></row></sheetData><conditionalFormatting sqref="A1">{rules}</conditionalFormatting></worksheet>"#);
        let mut reader = WorkbookReader::open(&worksheet_with_styles(&xml, styles)).unwrap();
        let look = gridcraft_engine::cf::CfCache::new().look(&reader.workbook, 0, CellRef::new(0, 0)).unwrap();
        assert_eq!(look.scale_fill, scale_wins.then_some(green), "{name}: color-scale ownership");
        let differential = look.style.unwrap_or_default();
        assert_eq!(differential.font.bold, bold, "{name}: unrelated font");
        assert_eq!(differential.differential_fields() & dxf::FILL, fill_fields, "{name}: differential ownership");
        let normal = image::load_from_memory(&reader.render(0, 0.0, 0.0, 1.0, 80, 40).unwrap().1).unwrap().to_rgb8();
        assert_eq!(normal.get_pixel(5, 5).0, expected, "{name}: Normal viewport");
        let pages = layouts(&reader.workbook, &PrintOptions { fit_to_page: Some(false), ..Default::default() });
        assert_eq!(pages.iter().map(|page| page.pages.len()).sum::<usize>(), 1);
        let page = &pages[0];
        let print = render_raster_region(&reader.workbook, &pages, "", "", 80, 40, 1.0, 1.0,
            -f64::from(page.margins[0]), -f64::from(page.margins[2]), 1, 1).unwrap();
        let at = (5 * print.width as usize + 5) * 4;
        assert_eq!(&print.pixels[at..at + 3], expected.as_slice(), "{name}: print region");
    }
}

#[test]
fn imported_stacked_text_honors_cell_alignment_in_normal_and_print() {
    use gridcraft_engine::cmd::print::{layouts, render_raster_region, PrintOptions};
    for (horizontal, vertical, horizontal_third, vertical_third) in [
        ("left", "top", 0, 0), ("center", "center", 1, 1), ("right", "bottom", 2, 2),
    ] {
        let styles = format!(r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font><sz val="11"/></font></fonts><fills count="1"><fill><patternFill patternType="none"/></fill></fills><borders count="1"><border/></borders><cellXfs count="1"><xf fontId="0" fillId="0" borderId="0" applyAlignment="1"><alignment horizontal="{horizontal}" vertical="{vertical}" textRotation="255"/></xf></cellXfs></styleSheet>"#);
        let xml = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><cols><col min="1" max="1" width="26" customWidth="1"/></cols><sheetData><row r="1" ht="120" customHeight="1"><c r="A1" t="inlineStr"><is><t>AB</t></is></c></row></sheetData></worksheet>"#;
        let mut reader = WorkbookReader::open(&worksheet_with_styles(xml, &styles)).unwrap();
        assert_eq!(reader.text(0, 0, 0, 0, 0).unwrap()["text"], "AB\n");
        let width = f64::from(reader.workbook.sheets[0].col_width(0));
        let height = f64::from(reader.workbook.sheets[0].row_height(0));
        let normal = image::load_from_memory(&reader.render(0, 0.0, 0.0, 1.0, 256, 192).unwrap().1).unwrap().to_rgba8();
        let pages = layouts(&reader.workbook, &PrintOptions { fit_to_page: Some(false), ..Default::default() });
        assert_eq!(pages.iter().map(|page| page.pages.len()).sum::<usize>(), 1);
        let page = &pages[0];
        assert_eq!(page.scale, 1.0);
        let print = render_raster_region(&reader.workbook, &pages, "", "", 256, 192, 1.0, 1.0,
            -f64::from(page.margins[0]), -f64::from(page.margins[2]), 1, 1).unwrap();
        let print = image::RgbaImage::from_raw(print.width, print.height, print.pixels).unwrap();
        // Broad, authored cell thirds are independent of glyph metrics and layout formulas.
        for (mode, image, cell_width, cell_height) in [
            ("Normal", normal, width, height), ("Print", print, width * 0.75, height * 0.75),
        ] {
            let mut left = u32::MAX; let mut top = u32::MAX;
            let mut right = 0; let mut bottom = 0; let mut count = 0;
            for (x, y, pixel) in image.enumerate_pixels() {
                if pixel[0] < 100 && pixel[1] < 100 && pixel[2] < 100 {
                    left = left.min(x); right = right.max(x);
                    top = top.min(y); bottom = bottom.max(y); count += 1;
                }
            }
            assert!(count > 10, "{mode}: {horizontal}/{vertical} must paint both stacked letters");
            assert!(f64::from(left) >= cell_width * f64::from(horizontal_third) / 3.0 &&
                f64::from(right) < cell_width * f64::from(horizontal_third + 1) / 3.0,
                "{mode}: {horizontal}/{vertical} horizontal bounds {left}..{right} in width {cell_width}");
            assert!(f64::from(top) >= cell_height * f64::from(vertical_third) / 3.0 &&
                f64::from(bottom) < cell_height * f64::from(vertical_third + 1) / 3.0,
                "{mode}: {horizontal}/{vertical} vertical bounds {top}..{bottom} in height {cell_height}");
        }
    }
    // Rotated saved numbers must retain their digits when the rotated line fits.
    // The sparse and merged imports share the same Normal/print drawing path.
    for (rotation, width, merge) in [(90, 4, ""), (180, 4, ""),
        (60, 8, ""), (150, 8, ""), (90, 4, "<mergeCells count=\"1\"><mergeCell ref=\"A1:A2\"/></mergeCells>")] {
        let styles = format!(r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font><sz val="11"/></font></fonts><fills count="1"><fill><patternFill patternType="none"/></fill></fills><borders count="1"><border/></borders><cellXfs count="1"><xf numFmtId="1" fontId="0" fillId="0" borderId="0" applyAlignment="1"><alignment horizontal="left" vertical="top" textRotation="{rotation}"/></xf></cellXfs></styleSheet>"#);
        let xml = format!(r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><cols><col min="1" max="1" width="{width}" customWidth="1"/></cols><sheetData><row r="1" ht="150" customHeight="1"><c r="A1"><v>123456789</v></c></row></sheetData>{merge}</worksheet>"#);
        let mut numeric = WorkbookReader::open(&worksheet_with_styles(&xml, &styles)).unwrap();
        let at = CellRef::new(0, 0);
        assert_eq!(numeric.text(0, 0, 0, 0, 0).unwrap()["text"], "123456789\n");
        let mut reference = numeric.workbook.clone();
        reference.sheet_mut(0).unwrap().set_value(at, CellValue::Text("123456789".into()));
        let mut text = WorkbookReader::from_workbook(reference, String::new()).unwrap();
        let expected = text.render(0, 0.0, 0.0, 1.0, 128, 256).unwrap().1;
        let image = image::load_from_memory(&expected).unwrap().to_rgb8();
        assert!(image.pixels().filter(|p| p[0] < 100 && p[1] < 100 && p[2] < 100).count() > 100,
            "rotation {rotation}: reference digits must be visible");
        assert_eq!(numeric.render(0, 0.0, 0.0, 1.0, 128, 256).unwrap().1, expected,
            "rotation {rotation}: Normal retains saved digits");
        let print = |book: &Workbook| {
            let pages = layouts(book, &PrintOptions { fit_to_page: Some(false), ..Default::default() });
            assert_eq!(pages.iter().map(|page| page.pages.len()).sum::<usize>(), 1);
            let page = &pages[0];
            render_raster_region(book, &pages, "", "", 128, 256, 1.0, 1.0,
                -f64::from(page.margins[0]), -f64::from(page.margins[2]), 1, 1).unwrap().pixels
        };
        assert_eq!(print(&numeric.workbook), print(&text.workbook),
            "rotation {rotation}: print retains saved digits");
    }
}

#[test]
fn imported_wrapped_cell_keeps_authored_leading_spaces_in_normal_and_print() {
    use gridcraft_engine::cmd::print::{layouts, render_raster_region, PrintOptions};
    let styles = r#"<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font/></fonts><fills count="1"><fill><patternFill patternType="none"/></fill></fills><borders count="1"><border/></borders><cellXfs count="1"><xf fontId="0" fillId="0" borderId="0"><alignment horizontal="left" vertical="top" wrapText="1"/></xf></cellXfs></styleSheet>"#;
    let xml = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><cols><col min="1" max="1" width="40" customWidth="1"/></cols><sheetData><row r="1" ht="40" customHeight="1"><c r="A1" t="inlineStr"><is><t xml:space="preserve">   Indented total</t></is></c></row></sheetData></worksheet>"#;
    let mut wrapped = WorkbookReader::open(&worksheet_with_styles(xml, styles)).unwrap();
    let at = CellRef::new(0, 0);
    assert_eq!(wrapped.text(0, 0, 0, 0, 0).unwrap()["text"], "   Indented total\n");
    let mut reference_book = wrapped.workbook.clone();
    let mut style = reference_book.styles.get(reference_book.sheets[0].style_id(at)).clone();
    assert!(style.align.wrap);
    style.align.wrap = false; // The authored line already fits; wrap must not move its ink.
    let id = reference_book.styles.intern(style);
    reference_book.sheet_mut(0).unwrap().set_style(at, id);
    let mut unwrapped = WorkbookReader::from_workbook(reference_book, String::new()).unwrap();

    for scale in [1.0, 4.0] {
        let expected = unwrapped.render(0, 0.0, 0.0, scale, 640, 160).unwrap().1;
        let image = image::load_from_memory(&expected).unwrap().to_rgb8();
        assert!(image.pixels().filter(|p| p.0.iter().all(|v| *v < 100)).count() > 20,
            "The reference contains actual text ink");
        assert!(wrapped.render(0, 0.0, 0.0, scale, 640, 160).unwrap().1 == expected,
            "Normal view retains indentation at scale {scale}");
    }

    let print = |book: &Workbook| {
        let pages = layouts(book, &PrintOptions { fit_to_page: Some(false), ..Default::default() });
        assert_eq!(pages.iter().map(|p| p.pages.len()).sum::<usize>(), 1);
        let page = &pages[0];
        render_raster_region(book, &pages, "", "", 640, 160, 4.0, 4.0,
            -f64::from(page.margins[0]) * 4.0, -f64::from(page.margins[2]) * 4.0, 1, 1).unwrap()
    };
    assert!(print(&wrapped.workbook).pixels == print(&unwrapped.workbook).pixels,
        "Print detail retains the same authored indentation");
}

#[test]
fn imported_1904_chart_values_keep_the_workbook_epoch_in_labels_and_raster() {
    use gridcraft_core::DateSystem;
    use gridcraft_model::NumFmt;
    let mut book = Workbook::new();
    book.date_system = DateSystem::D1904;
    let dates = book.styles.intern(Style { num_fmt: NumFmt::new("yyyy-mm-dd"), ..Default::default() });
    let mut chart = workbook().sheets[0].charts[0].clone();
    chart.kind = ChartKind::Line;
    chart.title = None;
    chart.legend = LegendPos::None;
    chart.series[0].categories = Some("Sheet1!$A$1:$A$2".into());
    chart.series[0].values = "Sheet1!$B$1:$B$2".into();
    let sheet = book.sheet_mut(0).unwrap();
    for (row, category, value) in [(0, 100.0, 0.0), (1, 101.0, 1.0)] {
        for (column, value) in [(0, category), (1, value)] {
            let cell = CellRef::new(row, column);
            sheet.set_value(cell, CellValue::Number(value));
            sheet.set_style(cell, dates);
        }
    }
    sheet.charts.push(chart);
    let mut reader = WorkbookReader::open(&gridcraft_xlsx::write_xlsx(&book).unwrap()).unwrap();
    assert_eq!(reader.workbook.date_system, DateSystem::D1904);
    assert_eq!(reader.text(0, 0, 1, 1, 1).unwrap()["text"], "1904-01-01\n1904-01-02\n");
    let chart = &reader.workbook.sheets[0].charts[0];
    let data = gridcraft_chart::resolve(&reader.workbook, 0, chart);
    assert_eq!(data.categories, vec!["1904-04-10", "1904-04-11"]);
    assert_eq!(data.series[0].values, vec![Some(0.0), Some(1.0)]);
    let prims = gridcraft_chart::render_with_date_system(chart, &data, 800.0, 500.0,
        &gridcraft_chart::ApproxMeasure, reader.workbook.date_system);
    let texts: Vec<_> = prims.iter().filter_map(|p| match p {
        gridcraft_chart::Prim::Text { text, .. } => Some(text.as_str()), _ => None,
    }).collect();
    for expected in ["1904-04-10", "1904-04-11", "1904-01-01", "1904-01-02"] {
        assert!(texts.contains(&expected), "missing {expected}: {texts:?}");
    }
    assert!(!texts.iter().any(|text| text.starts_with("1900-") || text.starts_with("1899-")));
    // Remove dated categories and crop below the cells: only numeric chart text can
    // distinguish these pixels. This exercises the actual worksheet/print caller.
    reader.workbook.sheet_mut(0).unwrap().charts[0].series[0].categories = None;
    let mut old_epoch = reader.workbook.clone();
    old_epoch.date_system = DateSystem::D1900;
    let mut comparison = WorkbookReader::from_workbook(old_epoch, String::new()).unwrap();
    let top = reader.sheet(0).unwrap()["rowEdges"][8].as_f64().unwrap();
    let current = reader.render(0, 0.0, top, 1.0, 440, 240).unwrap().1;
    let old = comparison.render(0, 0.0, top, 1.0, 440, 240).unwrap().1;
    assert_ne!(current, old, "The workbook date epoch must reach numeric chart raster text");
    assert_eq!(gridcraft_chart::format_number(1.0, "yyyy-mm-dd", None), "1900-01-01");
}

#[test]
fn imported_optional_part_warnings_survive_grid_and_print_metadata() {
    let xml = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1"><v>42</v></c></row></sheetData></worksheet>"#;
    let mut input = zip::ZipArchive::new(Cursor::new(worksheet_package(xml))).unwrap();
    let mut output = zip::ZipWriter::new(Cursor::new(Vec::new()));
    for index in 0..input.len() {
        let mut entry = input.by_index(index).unwrap();
        let entry_name = entry.name().unwrap().into_owned();
        if entry_name == "xl/styles.xml" { continue; } // Optional styles are recoverable; saved values remain.
        output.start_file(&entry_name, zip::write::SimpleFileOptions::default()).unwrap();
        std::io::copy(&mut entry, &mut output).unwrap();
    }
    let bytes = output.finish().unwrap().into_inner();
    let mut reader = WorkbookReader::open(&bytes).unwrap();
    let warnings = reader.info()["warnings"].as_array().unwrap().clone();
    let warning = warnings.iter().filter_map(Value::as_str)
        .find(|warning| warning.contains("missing part xl/styles.xml")).unwrap();
    assert!(warning.starts_with("Import: "));
    assert!(warnings.iter().any(|warning| warning.as_str().unwrap().starts_with("Saved values;")));
    assert_eq!(reader.text(0, 0, 0, 0, 0).unwrap()["text"], "42\n");
    let (_, grid) = reader.render(0, 0.0, 0.0, 2.0, 320, 120).unwrap();
    let printed = super::super::render(&bytes, 3, 0, 800, || false).unwrap();
    assert!(printed.note.starts_with("GridCraft worksheet print geometry;"));
    assert!(printed.note.contains(warning));
    assert!(printed.note.len() <= 8192);
    assert!(warnings.len() <= 64 && warnings.iter().all(|warning| warning.as_str().unwrap().encode_utf16().count() <= 2048));
    for png in [&grid, &printed.data] {
        let image = image::load_from_memory(png).unwrap().to_rgb8();
        assert!(image.pixels().filter(|pixel| pixel.0.iter().all(|value| *value < 100)).count() > 5,
            "The recovered cell must retain visible ink in both views");
    }
}

#[test]
fn import_warning_summary_deduplicates_and_marks_bounded_unicode_detail() {
    let mut report = gridcraft_xlsx::ReadReport::default();
    assert!(import_warning(&report).is_none());
    report.warnings = vec![" ".into(), "same".into(), " same ".into(), "next".into()];
    assert_eq!(import_warning(&report).as_deref(), Some("Import: same; next"));
    for warnings in [vec!["😀".repeat(1000)], (0..1000).map(|index| format!("warning {index}")).collect()] {
        report.warnings = warnings;
        let note = import_warning(&report).unwrap();
        assert!(note.starts_with("Import: "));
        assert!(note.ends_with("; additional import warning detail omitted."));
        assert!(note.len() <= 2048 && note.encode_utf16().count() <= 2048);
    }
}


#[test]
fn imported_python_cells_preserve_cached_values_in_copy_grid_and_print() {
    // Benign code deliberately disagrees with the saved result. Opening a
    // document must display its saved cells without running its code.
    let source = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>
        <row r="1"><c r="A1" cm="1"><f t="array" ref="A1:A2">_xlfn._xlws.PY("1+1",0)</f><v>41</v></c></row>
        <row r="2"><c r="A2"><v>73</v></c></row></sheetData></worksheet>"#;
    let bytes = worksheet_package(source);
    let plain = worksheet_package(&source.replace(
        r#"<f t="array" ref="A1:A2">_xlfn._xlws.PY("1+1",0)</f>"#, ""));
    let mut reader = WorkbookReader::open(&bytes).unwrap();
    let cell = reader.workbook.sheet(0).unwrap().cell(CellRef::new(0, 0)).unwrap();
    assert_eq!(cell.py.as_ref().unwrap().code, "1+1");
    assert!(cell.formula.is_none());
    assert_eq!(reader.text(0, 0, 0, 1, 0).unwrap()["text"], "41\n73\n");
    let actual = reader.render(0, 0.0, 0.0, 1.0, 200, 100).unwrap().1;
    let expected = WorkbookReader::open(&plain).unwrap().render(0, 0.0, 0.0, 1.0, 200, 100).unwrap().1;
    let actual = image::load_from_memory(&actual).unwrap().to_rgba8();
    let expected = image::load_from_memory(&expected).unwrap().to_rgba8();
    assert_eq!(actual, expected, "Python metadata must not change the saved-value viewport");
    assert!(actual.pixels().any(|p| p[0] < 100 && p[1] < 100 && p[2] < 100));
    assert_eq!(super::super::render(&bytes, 3, 0, 800, || false).unwrap().data,
        super::super::render(&plain, 3, 0, 800, || false).unwrap().data);
}

// Structured Office Math only: no GridCraft source description or LaTeX text fallback.
fn imported_equation_package() -> Vec<u8> {
    let worksheet = r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheetViews><sheetView workbookViewId="0" showGridLines="0"/></sheetViews><sheetData><row r="1"><c r="A1"><f>1+1</f><v>73</v></c></row><row r="27"><c r="F27"><v>1</v></c></row></sheetData><drawing r:id="rIdDrawing"/></worksheet>"#;
    let math = [
        r#"<m:rad><m:radPr><m:degHide m:val="1"/></m:radPr><m:deg/><m:e><m:r><m:t>x</m:t></m:r></m:e></m:rad>"#,
        r#"<m:nary><m:naryPr><m:chr m:val="&#x2211;"/><m:limLoc m:val="undOvr"/></m:naryPr><m:sub><m:r><m:t>i=1</m:t></m:r></m:sub><m:sup><m:r><m:t>n</m:t></m:r></m:sup><m:e><m:r><m:t>i</m:t></m:r></m:e></m:nary>"#,
        r#"<m:r><m:rPr><m:scr m:val="double-struck"/></m:rPr><m:t>R</m:t></m:r>"#,
    ];
    let mut drawing = String::from(r#"<xdr:wsDr xmlns:xdr="http://schemas.openxmlformats.org/drawingml/2006/spreadsheetDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:a14="http://schemas.microsoft.com/office/drawing/2010/main" xmlns:m="http://schemas.openxmlformats.org/officeDocument/2006/math">"#);
    for (index, equation) in math.into_iter().enumerate() {
        drawing.push_str(&format!(r#"<xdr:oneCellAnchor><xdr:from><xdr:col>0</xdr:col><xdr:colOff>0</xdr:colOff><xdr:row>{}</xdr:row><xdr:rowOff>0</xdr:rowOff></xdr:from><xdr:ext cx="3048000" cy="762000"/><xdr:sp><xdr:nvSpPr><xdr:cNvPr id="{}" name="Equation"/><xdr:cNvSpPr txBox="1"/></xdr:nvSpPr><xdr:spPr><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></xdr:spPr><xdr:txBody><a:bodyPr/><a:lstStyle/><a:p><a14:m><m:oMathPara><m:oMath>{equation}</m:oMath></m:oMathPara></a14:m></a:p></xdr:txBody></xdr:sp><xdr:clientData/></xdr:oneCellAnchor>"#, 2 + index * 6, index + 1));
    }
    drawing.push_str("</xdr:wsDr>");
    assert!(!drawing.contains('\\') && !drawing.contains("descr="));
    let mut input = zip::ZipArchive::new(Cursor::new(worksheet_package(worksheet))).unwrap();
    let mut output = zip::ZipWriter::new(Cursor::new(Vec::new()));
    for index in 0..input.len() {
        let mut entry = input.by_index(index).unwrap();
        let name = entry.name().unwrap().into_owned();
        output.start_file(&name, zip::write::SimpleFileOptions::default()).unwrap();
        if name == "[Content_Types].xml" {
            let mut xml = String::new();
            entry.read_to_string(&mut xml).unwrap();
            let drawing_type = r#"<Override PartName="/xl/drawings/drawing1.xml" ContentType="application/vnd.openxmlformats-officedocument.drawing+xml"/>"#;
            output.write_all(xml.replace("</Types>", &format!("{drawing_type}</Types>")).as_bytes()).unwrap();
        } else { std::io::copy(&mut entry, &mut output).unwrap(); }
    }
    for (name, xml) in [
        ("xl/worksheets/_rels/sheet1.xml.rels", r#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rIdDrawing" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/drawing" Target="../drawings/drawing1.xml"/></Relationships>"#),
        ("xl/drawings/drawing1.xml", drawing.as_str()),
    ] {
        output.start_file(name, zip::write::SimpleFileOptions::default()).unwrap();
        output.write_all(xml.as_bytes()).unwrap();
    }
    output.finish().unwrap().into_inner()
}

#[test]
fn imported_office_math_is_prepared_once_for_grid_and_print_without_calculating_cells() {
    use gridcraft_engine::cmd::print::{PrintOptions, layouts, render_raster_region, render_sheet_region};
    let bytes = imported_equation_package();
    let (cold, _) = gridcraft_xlsx::read_xlsx_for_viewing(&bytes).unwrap();
    let shapes = &cold.sheets[0].shapes;
    assert_eq!(shapes.len(), 3);
    assert_eq!(shapes.iter().map(|shape| shape.text.as_str()).collect::<Vec<_>>(),
        vec![r"\sqrt{x}", r"\sum_{i=1}^{n} {i}", r"\mathbb{R}"]);
    assert!(shapes.iter().all(|shape| shape.kind == gridcraft_model::ShapeKind::Equation && shape.math.get(&shape.text).is_none()));
    let mut warm = cold.clone();
    warm.refresh_equations();
    assert!(warm.sheets[0].shapes.iter().all(|shape| matches!(shape.math.get(&shape.text), Some(Ok(_)))));
    let grid = |book: &Workbook| {
        let sheet = &book.sheets[0];
        let rows = LineIndex::new(&sheet.rows, sheet.default_row_height, ROWS);
        let columns = LineIndex::new(&sheet.cols, sheet.default_col_width, COLUMNS);
        let image = render_sheet_region(book, 0, &rows, &columns, &mut None, 0.0, 0.0, 600, 600, 1.0, ROWS, COLUMNS).unwrap();
        super::super::encode_png(image.width, image.height, image.pixels)
    };
    let expected = grid(&warm);
    assert_ne!(grid(&cold), expected, "the source fallback must be distinguishable from equation drawing");
    let mut reader = WorkbookReader::open(&bytes).unwrap();
    reader.sheet(0).unwrap();
    assert_eq!(reader.text(0, 0, 0, 0, 0).unwrap()["text"], "73\n");
    assert!(reader.workbook.sheets[0].shapes.iter().all(|shape| shape.math.get(&shape.text).is_none()),
        "opening, metadata and copy do not need equation layout");
    assert_eq!(reader.render(0, 0.0, 0.0, 1.0, 600, 600).unwrap().1, expected);
    let retained = std::sync::Arc::clone(&reader.workbook.sheets[0]);
    let remaining = reader.equation_bytes_remaining;
    reader.render(0, 700.0, 0.0, 1.0, 200, 200).unwrap();
    assert_eq!(reader.render(0, 0.0, 0.0, 1.0, 600, 600).unwrap().1, expected);
    assert_eq!(reader.equation_bytes_remaining, remaining, "panning must not lay out the equations again");
    assert!(std::sync::Arc::ptr_eq(&retained, &reader.workbook.sheets[0]), "panning must not copy the prepared sheet");
    for (old, current) in retained.shapes.iter().zip(&reader.workbook.sheets[0].shapes) {
        assert!(std::ptr::eq(old.math.get(&old.text).unwrap().unwrap(), current.math.get(&current.text).unwrap().unwrap()));
    }
    assert_eq!(reader.workbook.sheets[0].value(CellRef::new(0, 0)).as_f64(), Some(73.0));
    let page = super::super::render(&bytes, 3, 0, 800, || false).unwrap();
    let pages = layouts(&warm, &PrintOptions { all_sheets: true, ..Default::default() });
    assert_eq!(pages.len(), 1);
    assert_eq!(pages[0].pages.len(), 1);
    let printed = |book: &Workbook| {
        let view = super::super::RasterView::full_page(pages[0].page_w as f64, pages[0].page_h as f64, page.width, page.height).unwrap();
        let image = render_raster_region(book, &pages, "Document", "", page.width, page.height,
            view.scale_x, view.scale_y, view.x, view.y, 1, 1).unwrap();
        super::super::encode_png(image.width, image.height, image.pixels)
    };
    assert_ne!(printed(&cold), printed(&warm));
    assert_eq!(page.data, printed(&warm), "the public print adapter must prepare imported equations too");
}

#[test]
fn equation_preparation_preserves_budget_and_cached_errors_across_sheet_visits() {
    let (mut book, _) = gridcraft_xlsx::read_xlsx_for_viewing(&imported_equation_package()).unwrap();
    let mut other = (*book.sheets[0]).clone();
    other.name = "Other".into();
    book.sheets.push(std::sync::Arc::new(other));
    let mut reader = WorkbookReader::from_workbook(book, String::new()).unwrap();
    assert_eq!(reader.equation_bytes_remaining, gridcraft_model::MAX_EQUATION_LAYOUT_BYTES);
    // A small remaining balance models earlier sheets consuming the shared workbook budget.
    reader.equation_bytes_remaining = reader.workbook.sheets[0].shapes[0].text.len();
    reader.render(0, 0.0, 0.0, 1.0, 600, 600).unwrap();
    assert_eq!(reader.equation_bytes_remaining, 0);
    assert!(matches!(reader.workbook.sheets[0].shapes[0].math.get(&reader.workbook.sheets[0].shapes[0].text), Some(Ok(_))));
    assert!(reader.workbook.sheets[1].shapes.iter().all(|shape| shape.math.get(&shape.text).is_none()));
    reader.render(1, 0.0, 0.0, 1.0, 600, 600).unwrap();
    assert!(reader.workbook.sheets[1].shapes.iter().all(|shape| shape.math.get(&shape.text)
        .is_some_and(|result| result.is_err_and(|error| error.message == gridcraft_model::EQUATION_BUDGET_MESSAGE))));
    reader.render(0, 0.0, 0.0, 1.0, 600, 600).unwrap();
    assert_eq!(reader.equation_bytes_remaining, 0);
}

#[test]
fn equation_preparation_checks_cancellation_between_layouts() {
    let (mut book, _) = gridcraft_xlsx::read_xlsx_for_viewing(&imported_equation_package()).unwrap();
    let sheet = book.sheet_mut(0).unwrap();
    let mut remaining = gridcraft_model::MAX_EQUATION_LAYOUT_BYTES;
    let mut checks = 0;
    let result = prepare_sheet_equations(sheet, &mut remaining, &mut || {
        checks += 1;
        if checks == 2 { Err("CANCELLED".into()) } else { Ok(()) }
    });
    assert_eq!(result.unwrap_err(), "CANCELLED");
    assert_eq!(checks, 2);
    assert!(matches!(sheet.shapes[0].math.get(&sheet.shapes[0].text), Some(Ok(_))));
    assert!(sheet.shapes[1].math.get(&sheet.shapes[1].text).is_none());
    assert_eq!(remaining, gridcraft_model::MAX_EQUATION_LAYOUT_BYTES - sheet.shapes[0].text.len());
    prepare_sheet_equations(sheet, &mut remaining, &mut || Ok(())).unwrap();
    assert_eq!(remaining, gridcraft_model::MAX_EQUATION_LAYOUT_BYTES - sheet.shapes.iter().map(|shape| shape.text.len()).sum::<usize>());
}


include!("semantic_tests.rs");


include!("raw_transport_tests.rs");
