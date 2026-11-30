use kurbo::{Affine, Rect};
use crate::raster_image_common::{ImageRegions, Regions, opaque_encoding};

/// Opaque image rectangles in the same nonpaginated, translated viewport coordinates.
pub fn sheet_viewport(sheet: &gridcraft_model::Sheet, rows: &gridcraft_model::LineIndex,
    columns: &gridcraft_model::LineIndex, x: f64, y: f64, scale: f64, width: u32, height: u32,
    check: &mut impl FnMut() -> Result<(), String>) -> Result<ImageRegions, String> {
    let mut out = Regions::new(width, height);
    for (i, image) in sheet.images.iter().enumerate() {
        if i % 128 == 0 { check()?; }
        let anchor = &image.anchor;
        let left = (columns.start(anchor.cell.col) + anchor.dx as f64 - x) * scale;
        let top = (rows.start(anchor.cell.row) + anchor.dy as f64 - y) * scale;
        let right = left + anchor.width.max(0.0) as f64 * scale;
        let bottom = top + anchor.height.max(0.0) as f64 * scale;
        if right <= 0.0 || bottom <= 0.0 || left >= width as f64 || top >= height as f64 { continue; }
        if !opaque_encoding(&image.data) { return Ok(None); }
        out.add(Rect::new(left, top, right, bottom), Affine::IDENTITY);
        if out.items.is_none() { break; }
    }
    Ok(out.items)
}
