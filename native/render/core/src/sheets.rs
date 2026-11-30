//! Bounded resident worksheet reader. Saved workbook values only; no calculation or I/O from content.
use gridcraft_model::{LineIndex, Sheet, Visibility, Workbook};
use gridcraft_engine::cmd::print::ReaderPalette;
use serde_json::{Value, json};
use std::io::{BufRead, Read, Write};
use std::path::Path;
use std::time::{Duration, Instant};

#[path = "raster_diagnostics.rs"]
mod raster_diagnostics;

include!("sheets/reader_impl.rs");

// One bounded summary fits both the 2,048-unit sheet warning and 8-KiB page note.
// Keep recovery usable while making omitted warning detail explicit.
pub(super) fn import_warning(report: &gridcraft_xlsx::ReadReport) -> Option<String> {
    const OMITTED: &str = "; additional import warning detail omitted.";
    let limit = 2048 - OMITTED.len();
    let mut note = String::from("Import: ");
    let mut seen = std::collections::HashSet::new();
    for warning in report.warnings.iter().map(|warning| warning.trim()) {
        if warning.is_empty() || !seen.insert(warning) { continue; }
        let separator = if seen.len() == 1 { "" } else { "; " };
        if note.len() + separator.len() + warning.len() > limit {
            if note.len() + separator.len() <= limit {
                note.push_str(separator);
                let mut end = (limit - note.len()).min(warning.len());
                while !warning.is_char_boundary(end) { end -= 1; }
                note.push_str(&warning[..end]);
            }
            note.push_str(OMITTED);
            return Some(note);
        }
        note.push_str(separator);
        note.push_str(warning);
    }
    (!seen.is_empty()).then_some(note)
}

impl WorkbookReader {
    pub fn open(bytes: &[u8]) -> Result<Self, String> {
        let start = Instant::now();
        if bytes.is_empty() || bytes.len() > super::INPUT_LIMIT { return Err("Worksheet input limit is 16 MiB".into()); }
        let note = super::package(bytes, 3, &mut || check(start))?;
        let (workbook, report) = gridcraft_xlsx::read_xlsx_for_viewing(bytes).map_err(super::fail)?;
        super::fonts::admit_sheet();
        check(start)?;
        let mut reader = Self::from_workbook(workbook, note)?;
        if report.unsupported_print_areas {
            reader.warnings.push("Disjoint worksheet print areas are unsupported; Normal grid view remains available.".into());
        }
        if let Some(warning) = import_warning(&report) { reader.warnings.push(warning); }
        Ok(reader)
    }

}

include!("sheets/transport.rs");

fn integer(value: &Value, name: &str) -> Result<u32, String> {
    value[name].as_u64().and_then(|v| u32::try_from(v).ok()).ok_or_else(|| format!("Invalid worksheet {name}"))
}
fn number(value: &Value, name: &str) -> Result<f64, String> {
    value[name].as_f64().filter(|v| v.is_finite()).ok_or_else(|| format!("Invalid worksheet {name}"))
}

fn run(path: &Path, input: &mut impl BufRead, output: &mut impl Write) -> Result<(), String> {
    let file = std::fs::File::open(path).map_err(|_| "Worksheet input unavailable")?;
    let mut bytes = Vec::new();
    file.take(super::INPUT_LIMIT as u64 + 1).read_to_end(&mut bytes).map_err(|_| "Worksheet input read failed")?;
    let mut reader = WorkbookReader::open(&bytes)?;
    drop(bytes);
    frame(output, 1, 0, raster_capabilities(reader.info()), &[])?;
    while let Some(request) = command(input)? {
        let id = integer(&request, "id")?;
        if id == 0 { return Err("Worksheet command ID must be positive".into()); }
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<Option<(u32, Value, Vec<u8>)>, String> {
            match request["op"].as_str() {
                Some("close") => Ok(None),
                Some("sheet") => Ok(Some((2, reader.sheet(integer(&request, "sheet")? as usize)?, vec![]))),
                Some("text") => Ok(Some((4, reader.text(integer(&request, "sheet")? as usize,
                    integer(&request, "firstRow")?, integer(&request, "firstColumn")?,
                    integer(&request, "lastRow")?, integer(&request, "lastColumn")?)?, vec![]))),
                Some("render") => {
                    let sheet = integer(&request, "sheet")? as usize;
                    let x = number(&request, "x")?;
                    let y = number(&request, "y")?;
                    let scale = number(&request, "scale")?;
                    let width = integer(&request, "width")?;
                    let height = integer(&request, "height")?;
                    let diagnostic = request.get("diagnostic")
                        .map(|value| raster_diagnostics::Request::parse(value, id, x, y, scale)).transpose()?;
                    let palette = request.get("readerPalette").map(parse_palette).transpose()?;
                    let raw = parse_raster_encoding(request.get("rasterEncoding"))?;
                    let (metadata, image) = reader.render_with_encoding(sheet, x, y, scale, width, height, palette, diagnostic, raw)?;
                    Ok(Some((3, metadata, image)))
                }
                _ => Err("Unknown worksheet command".into()),
            }
        }));
        match result {
            Ok(Ok(None)) => return Ok(()),
            Ok(Ok(Some((kind, metadata, image)))) => frame(output, kind, id, metadata, &image)?,
            Ok(Err(message)) => frame(output, 0, id, json!({"message":message}), &[])?,
            Err(_) => { frame(output, 0, id, json!({"message":"Worksheet renderer stopped safely"}), &[])?; return Ok(()); }
        }
    }
    Ok(())
}

pub fn serve(path: &Path) -> i32 {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(||
        run(path, &mut std::io::stdin().lock(), &mut std::io::stdout().lock())));
    let message = match result { Ok(Ok(())) => return 0, Ok(Err(message)) => message, Err(_) => "Worksheet reader stopped safely".into() };
    let _ = frame(&mut std::io::stdout().lock(), 0, 0, json!({"message":message}), &[]);
    1
}

#[cfg(test)]
mod tests;
