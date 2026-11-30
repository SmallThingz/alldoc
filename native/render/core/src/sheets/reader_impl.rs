pub const ROWS: u32 = 16_384;
pub const COLUMNS: u32 = 512;
const JSON_LIMIT: usize = 512 * 1024;
const COMMAND_LIMIT: usize = 1024;
const SELECTION_MERGES: usize = 4096;
const FIDELITY: &str = "VISUAL_GRID_BEST_EFFORT";

struct Geometry {
    sheet: usize,
    rows: LineIndex,
    columns: LineIndex,
    cf: Option<gridcraft_engine::cf::CfCache>,
    equations_prepared: bool,
}

pub struct WorkbookReader {
    workbook: Workbook,
    sheets: Vec<Value>,
    geometry: Option<Geometry>,
    warnings: Vec<String>,
    text_cache: gridcraft_engine::cmd::print::RasterTextCache,
    equation_bytes_remaining: usize,
}

// Equation layouts are derived drawing data, never cell calculation. Prepare only the
// selected sheet before painting; metadata/copy and unvisited sheets need no layouts.
pub(super) fn prepare_sheet_equations(sheet: &mut Sheet, remaining: &mut usize,
    check: &mut dyn FnMut() -> Result<(), String>) -> Result<(), String> {
    for shape in &mut sheet.shapes {
        if shape.kind != gridcraft_model::ShapeKind::Equation || shape.math.get(&shape.text).is_some() {
            continue;
        }
        check()?;
        let cost = shape.text.len().max(1);
        if cost > *remaining {
            shape.math.refuse(&shape.text, gridcraft_model::EQUATION_BUDGET_MESSAGE);
            continue;
        }
        *remaining -= cost;
        shape.math.refresh(&shape.text);
        check()?;
    }
    Ok(())
}

fn check(start: Instant) -> Result<(), String> {
    if start.elapsed() > Duration::from_secs(15) { Err("Worksheet request time limit".into()) } else { Ok(()) }
}

pub(super) fn has_icon_sets(workbook: &Workbook) -> bool {
    workbook.sheets.iter().any(|sheet| sheet.cond_formats.iter()
        .any(|format| matches!(format.rule, gridcraft_model::CfRule::IconSet { .. })))
}

impl WorkbookReader {
    fn from_workbook(mut workbook: Workbook, note: String) -> Result<Self, String> {
        if workbook.sheets.is_empty() || workbook.sheets.len() > super::MAX_PAGES {
            return Err("Worksheet count exceeds reader budget".into());
        }
        let mut sheets = Vec::new();
        let mut cells = 0usize;
        let mut direction = false;
        let mut selection_limited = false;
        for index in 0..workbook.sheets.len() {
            let sheet = &workbook.sheets[index];
            // Whole-column/row formatting commonly extends beyond actual content. Keep only
            // the bounded viewport's overrides, without changing the actual cell limits.
            let trim_rows = sheet.rows.last_key_value().is_some_and(|(&row, _)| row >= ROWS);
            let trim_columns = sheet.cols.last_key_value().is_some_and(|(&col, _)| col >= COLUMNS);
            if trim_rows || trim_columns {
                let sheet = workbook.sheet_mut(index).ok_or("Worksheet unavailable")?;
                if trim_rows { sheet.rows.retain(|row, _| *row < ROWS); }
                if trim_columns { sheet.cols.retain(|col, _| *col < COLUMNS); }
            }
            let sheet = &workbook.sheets[index];
            let used = sheet.used_range();
            validate_sheet(sheet, used)?;
            cells = cells.checked_add(sheet.cells.len()).ok_or("Worksheet cell count overflow")?;
            if cells > 131_072 { return Err("Worksheet cells exceed reader budget".into()); }
            if sheet.visibility != Visibility::Visible { continue; }
            selection_limited |= sheet.merges.len() > SELECTION_MERGES;
            let rows = LineIndex::new(&sheet.rows, sheet.default_row_height, ROWS);
            let columns = LineIndex::new(&sheet.cols, sheet.default_col_width, COLUMNS);
            let width = columns.start(COLUMNS);
            let height = rows.start(ROWS);
            if !width.is_finite() || !height.is_finite() || !(1.0..=1e9).contains(&width) || !(1.0..=1e9).contains(&height) {
                return Err("Worksheet geometry exceeds reader budget".into());
            }
            let mut used_rows = used.map_or(0, |r| r.end.row + 1);
            let mut used_columns = used.map_or(0, |r| r.end.col + 1);
            for range in &sheet.merges {
                used_rows = used_rows.max(range.end.row + 1);
                used_columns = used_columns.max(range.end.col + 1);
            }
            for anchor in sheet.images.iter().map(|v| &v.anchor).chain(sheet.charts.iter().map(|v| &v.anchor))
                .chain(sheet.shapes.iter().map(|v| &v.anchor)) {
                used_rows = used_rows.max(rows.at(rows.start(anchor.cell.row) + anchor.dy as f64 + anchor.height as f64) + 1);
                used_columns = used_columns.max(columns.at(columns.start(anchor.cell.col) + anchor.dx as f64 + anchor.width as f64) + 1);
            }
            let (freeze_rows, freeze_columns) = sheet.freeze.unwrap_or((0, 0));
            direction |= sheet.right_to_left;
            sheets.push(json!({"index":index,"name":sheet.name,"rowCount":ROWS,"columnCount":COLUMNS,
                "usedRows":used_rows.min(ROWS),"usedColumns":used_columns.min(COLUMNS),"width":width,"height":height,
                "showGridlines":sheet.show_gridlines,"showHeadings":sheet.show_headings,"rightToLeft":sheet.right_to_left,
                "freezeRows":freeze_rows.min(ROWS),"freezeColumns":freeze_columns.min(COLUMNS)}));
        }
        if sheets.is_empty() { return Err("Workbook has no visible worksheet".into()); }
        let mut warnings = vec!["Saved values; unsupported chart expressions and formula-only conditional formatting are omitted.".into()];
        if !note.is_empty() { warnings.push(note); }
        if has_icon_sets(&workbook) {
            warnings.push("Conditional-format icons are omitted; their saved values remain visible.".into());
        }
        if selection_limited {
            warnings.push("Some merged cell ranges cannot be copied in Normal view; use Text view for those ranges.".into());
        }
        if direction { warnings.push("Worksheet direction is retained as metadata; viewport content is not mirrored.".into()); }
        Ok(Self { workbook, sheets, geometry: None, warnings, text_cache: Default::default(),
            equation_bytes_remaining: gridcraft_model::MAX_EQUATION_LAYOUT_BYTES })
    }

    pub fn info(&self) -> Value {
        let active = self.workbook.active_sheet();
        let active = if self.sheets.iter().any(|v| v["index"].as_u64() == Some(active as u64)) { active }
            else { self.sheets[0]["index"].as_u64().unwrap_or(0) as usize };
        json!({"version":1,"fidelity":FIDELITY,"activeSheet":active,"sheets":self.sheets,"warnings":self.warnings})
    }

    fn prepare(&mut self, index: usize) -> Result<(), String> {
        if !self.sheets.iter().any(|v| v["index"].as_u64() == Some(index as u64)) { return Err("Worksheet unavailable".into()); }
        if self.geometry.as_ref().is_some_and(|g| g.sheet == index) { return Ok(()); }
        let sheet = self.workbook.sheet(index).ok_or("Worksheet unavailable")?;
        self.geometry = Some(Geometry { sheet: index,
            rows: LineIndex::new(&sheet.rows, sheet.default_row_height, ROWS),
            columns: LineIndex::new(&sheet.cols, sheet.default_col_width, COLUMNS),
            cf: if sheet.cond_formats.is_empty() { None } else { Some(gridcraft_engine::cf::CfCache::new()) },
            equations_prepared: false });
        Ok(())
    }

    pub fn sheet(&mut self, index: usize) -> Result<Value, String> {
        self.prepare(index)?;
        let geometry = self.geometry.as_ref().ok_or("Worksheet geometry unavailable")?;
        let mut result = self.sheets.iter().find(|v| v["index"].as_u64() == Some(index as u64))
            .cloned().ok_or("Worksheet unavailable")?;
        result["rowEdges"] = json!((0..=ROWS).map(|i| geometry.rows.start(i)).collect::<Vec<_>>());
        result["columnEdges"] = json!((0..=COLUMNS).map(|i| geometry.columns.start(i)).collect::<Vec<_>>());
        let sheet = self.workbook.sheet(index).ok_or("Worksheet unavailable")?;
        result["merges"] = json!(sheet.merges.iter().take(SELECTION_MERGES)
            .map(|r| [r.start.row, r.start.col, r.end.row, r.end.col]).collect::<Vec<_>>());
        // One conservative rectangle bounds omitted metadata without growing the wire budget.
        let omitted = sheet.merges.iter().skip(SELECTION_MERGES).copied().reduce(|a, b| a.union(&b));
        result["omittedMergeBounds"] = omitted.map_or(Value::Null, |r|
            json!([r.start.row, r.start.col, r.end.row, r.end.col]));
        Ok(result)
    }

    pub fn text(&mut self, index: usize, first_row: u32, first_column: u32, last_row: u32, last_column: u32) -> Result<Value, String> {
        let start = Instant::now();
        if first_row > last_row || first_column > last_column || last_row >= ROWS || last_column >= COLUMNS
            || u64::from(last_row - first_row + 1) * u64::from(last_column - first_column + 1) > 65_536 {
            return Err("Selection exceeds worksheet copy limit".into());
        }
        self.prepare(index)?;
        let sheet = self.workbook.sheet(index).ok_or("Worksheet unavailable")?;
        let visible_rows: Vec<_> = (first_row..=last_row).filter(|&row| !sheet.is_row_hidden(row)).collect();
        let mut merged_origins = std::collections::BTreeMap::new();
        if !visible_rows.is_empty() && (first_row != last_row || first_column != last_column) {
            // A hidden origin can still supply the text of a visible merged cell.
            // Emit it once at the first selected visible coordinate of that merge.
            for merge in &sheet.merges {
                check(start)?;
                if !sheet.is_row_hidden(merge.start.row) || merge.end.col < first_column || merge.start.col > last_column {
                    continue;
                }
                let next = visible_rows.partition_point(|&row| row < merge.start.row);
                if let Some(&row) = visible_rows.get(next).filter(|&&row| row <= merge.end.row) {
                    let target = gridcraft_core::CellRef::new(row, first_column.max(merge.start.col));
                    merged_origins.entry(target).or_insert(merge.start);
                }
            }
        }
        let mut text = String::new();
        for row in visible_rows {
            for column in first_column..=last_column {
                check(start)?;
                let at = gridcraft_core::CellRef::new(row, column);
                // A single covered cell still copies its visible merged value beyond the UI metadata cap.
                let at = if first_row == last_row && first_column == last_column {
                    sheet.merges.iter().find(|r| r.contains(at)).map_or(at, |r| r.start)
                } else { merged_origins.get(&at).copied().unwrap_or(at) };
                let cell = gridcraft_engine::display::cell_text(&self.workbook, sheet, at);
                let quote = cell.contains(['\t', '\n', '\r', '"']);
                let bytes = cell.len() + if quote { 2 + cell.bytes().filter(|b| *b == b'"').count() } else { 0 };
                let separator = usize::from(column > first_column);
                if text.len() + bytes + separator + 1 > 131_072 { return Err("Selection exceeds worksheet copy limit".into()); }
                if column > first_column { text.push('\t'); }
                if quote {
                    text.push('"');
                    for ch in cell.chars() { if ch == '"' { text.push('"'); } text.push(ch); }
                    text.push('"');
                } else { text.push_str(&cell); }
            }
            text.push('\n');
        }
        Ok(json!({"sheet":index,"firstRow":first_row,"firstColumn":first_column,
            "lastRow":last_row,"lastColumn":last_column,"text":text}))
    }

    pub fn render(&mut self, index: usize, x: f64, y: f64, scale: f64, width: u32, height: u32) -> Result<(Value, Vec<u8>), String> {
        self.render_inner(index, x, y, scale, width, height, None, None)
    }

    fn render_inner(&mut self, index: usize, x: f64, y: f64, scale: f64, width: u32, height: u32,
        reader: Option<ReaderPalette>, diagnostic: Option<raster_diagnostics::Request>) -> Result<(Value, Vec<u8>), String> {
        self.render_with_encoding(index, x, y, scale, width, height, reader, diagnostic, false)
    }

    // Both transports use this one renderer. Public/direct callers retain their PNG contract.
    fn render_with_encoding(&mut self, index: usize, x: f64, y: f64, scale: f64, width: u32, height: u32,
        reader: Option<ReaderPalette>, diagnostic: Option<raster_diagnostics::Request>, prefer_raw: bool)
        -> Result<(Value, Vec<u8>), String> {
        let start = Instant::now();
        #[cfg(test)]
        tests::record_render_stage(0, start);
        if ![x, y, scale].iter().all(|v| v.is_finite()) || x < 0.0 || y < 0.0 || !(0.0625..=256.0).contains(&scale)
            || width == 0 || height == 0 || width > super::REGION_MAX_SIDE || height > super::REGION_MAX_SIDE
            || u64::from(width) * u64::from(height) > super::OUTPUT_PIXELS {
            return Err("Invalid worksheet viewport".into());
        }
        self.prepare(index)?;
        #[cfg(test)]
        tests::record_render_stage(1, start);
        let geometry = self.geometry.as_mut().ok_or("Worksheet geometry unavailable")?;
        if x > geometry.columns.start(COLUMNS) || y > geometry.rows.start(ROWS) { return Err("Worksheet origin is out of range".into()); }
        if !geometry.equations_prepared {
            let sheet = self.workbook.sheet_mut(index).ok_or("Worksheet unavailable")?;
            prepare_sheet_equations(sheet, &mut self.equation_bytes_remaining, &mut || check(start))?;
            geometry.equations_prepared = true;
        }
        #[cfg(test)]
        tests::record_render_stage(2, start);
        let sheet = self.workbook.sheet(index).ok_or("Worksheet unavailable")?;
        // Object-level transparent shape/sparkline backgrounds are not yet admitted. Decide for
        // the whole sheet, never the current viewport or zoom. Charts have an opaque authored
        // canvas; images stay on their original image_rgba path.
        let applied_reader = reader.filter(|_| sheet.shapes.is_empty() && sheet.sparklines.is_empty());
        let regions = super::image_regions::sheet_viewport(sheet, &geometry.rows, &geometry.columns, x, y, scale,
            width, height, &mut || check(start))?;
        #[cfg(test)]
        tests::record_render_stage(3, start);
        #[cfg(feature = "raster-diagnostics")]
        let capture = diagnostic.map(raster_diagnostics::Capture::new);
        let image = gridcraft_engine::cmd::print::render_sheet_region_reader(&self.workbook, index, &geometry.rows,
            &geometry.columns, &mut geometry.cf, x, y, width, height, scale, ROWS, COLUMNS, Some(&self.text_cache), applied_reader,
            #[cfg(feature = "raster-diagnostics")]
            capture.as_ref().map(|capture| capture.clone() as std::sync::Arc<dyn gridcraft_engine::cmd::print::raster_diagnostic::RasterDiagnosticSink>))?;
        #[cfg(test)]
        tests::record_render_stage(4, start);
        check(start)?;
        #[cfg(test)]
        tests::record_render_stage(5, start);
        if prefer_raw && (image.width != width || image.height != height) {
            return Err("Worksheet raster dimensions changed".into());
        }
        let (data, raw) = encode_sheet_raster(image.width, image.height, image.pixels, prefer_raw, &mut || check(start))?;
        #[cfg(test)]
        tests::record_render_stage(6, start);
        if data.len() > super::OUTPUT_LIMIT { return Err("Worksheet output exceeds reader budget".into()); }
        check(start)?;
        let mut metadata = json!({"sheet":index,"x":x,"y":y,"scale":scale,"width":width,"height":height,
            "rasterRegions":regions,"fidelity":FIDELITY});
        if prefer_raw {
            metadata["rasterEncoding"] = json!(if raw { RAW_RASTER_ENCODING } else { "png" });
            if raw { metadata["rowBytes"] = json!(u64::from(width) * 4); }
        }
        if let Some(palette) = reader {
            metadata["readerPalette"] = palette_json(palette, applied_reader.is_some());
        }
        #[cfg(feature = "raster-diagnostics")]
        if let Some(capture) = capture { capture.finish(&mut metadata); }
        #[cfg(not(feature = "raster-diagnostics"))]
        if let Some(request) = diagnostic { request.unsupported(&mut metadata); }
        Ok((metadata, data))
    }
}

fn parse_palette(value: &Value) -> Result<ReaderPalette, String> {
    if value["version"].as_u64() != Some(1) { return Err("Unsupported worksheet reader palette".into()); }
    let color = |key: &str| -> Result<[u8; 3], String> {
        let color = value[key].as_u64().filter(|c| *c <= 0xff_ffff).ok_or("Invalid worksheet reader color")?;
        Ok([(color >> 16) as u8, (color >> 8) as u8, color as u8])
    };
    let palette = ReaderPalette { paper: color("paper")?, body: color("body")? };
    if !palette.valid() { return Err("Worksheet reader text has insufficient contrast".into()); }
    Ok(palette)
}
fn palette_json(palette: ReaderPalette, applied: bool) -> Value {
    let color = |c: [u8; 3]| (u32::from(c[0]) << 16) | (u32::from(c[1]) << 8) | u32::from(c[2]);
    json!({"version":1,"paper":color(palette.paper),"body":color(palette.body),"applied":applied})
}

fn validate_sheet(sheet: &Sheet, used: Option<gridcraft_core::RangeRef>) -> Result<(), String> {
    let size = |v: f32| v.is_finite() && (0.0..=65_536.0).contains(&v);
    if sheet.name.len() > 256 || !size(sheet.default_col_width) || !size(sheet.default_row_height)
        || sheet.default_col_width == 0.0 || sheet.default_row_height == 0.0
        || sheet.rows.iter().any(|(i, v)| *i >= ROWS || v.size.is_some_and(|s| !size(s)))
        || sheet.cols.iter().any(|(i, v)| *i >= COLUMNS || v.size.is_some_and(|s| !size(s)))
        || used.is_some_and(|r| r.end.row >= ROWS || r.end.col >= COLUMNS)
        || sheet.merges.iter().any(|r| r.end.row >= ROWS || r.end.col >= COLUMNS) {
        return Err("Worksheet dimensions exceed reader budget".into());
    }
    for anchor in sheet.images.iter().map(|v| &v.anchor).chain(sheet.charts.iter().map(|v| &v.anchor))
        .chain(sheet.shapes.iter().map(|v| &v.anchor)) {
        if anchor.cell.row >= ROWS || anchor.cell.col >= COLUMNS ||
            ![anchor.dx, anchor.dy, anchor.width, anchor.height].iter().all(|v| v.is_finite() && v.abs() <= 1e7) {
            return Err("Worksheet drawing geometry exceeds reader budget".into());
        }
    }
    Ok(())
}


// Raw is an opt-in transport for opaque final surfaces, not a different painting path.
const RAW_RASTER_ENCODING: &str = "rgba8888-premul-srgb-v1";
fn raw_raster_length(width: u32, height: u32) -> Option<usize> {
    if width == 0 || height == 0 || width > super::REGION_MAX_SIDE || height > super::REGION_MAX_SIDE { return None; }
    let pixels = u64::from(width).checked_mul(u64::from(height))?;
    let bytes = pixels.checked_mul(4)?;
    if pixels > super::OUTPUT_PIXELS || bytes > super::OUTPUT_LIMIT as u64 { return None; }
    usize::try_from(bytes).ok()
}

fn encode_sheet_raster(width: u32, height: u32, pixels: Vec<u8>, prefer_raw: bool,
    check: &mut dyn FnMut() -> Result<(), String>) -> Result<(Vec<u8>, bool), String> {
    if prefer_raw {
        let expected = u64::from(width).checked_mul(u64::from(height)).and_then(|n| n.checked_mul(4))
            .ok_or("Worksheet raster length overflow")?;
        if pixels.len() as u64 != expected { return Err("Worksheet raster length changed".into()); }
        if raw_raster_length(width, height).is_some() {
            let mut opaque = true;
            for block in pixels.chunks(64 * 1024) {
                check()?;
                if block.chunks_exact(4).any(|pixel| pixel[3] != 255) { opaque = false; break; }
            }
            check()?;
            if opaque { return Ok((pixels, true)); } // Move the owned raster, never clone or unpremultiply it.
        }
    }
    check()?;
    let data = super::encode_png(width, height, pixels);
    check()?;
    Ok((data, false))
}
