//! Complete, bounded raster-image enclosures from the same pinned public layout models.
//! Nonempty regions require opaque rectangular pictures; unsupported alpha/geometry is unknown.
//! An empty list proves only image absence, never page opacity.
use deckcraft_geom::{Affine, Rect};
use deckcraft_model::{resolve::{self, Ctx}, style::{Fill, PictureFill, PictureMode}, Presentation, Shape, ShapeKind};
pub use crate::raster_image_common::ImageRegions;
use crate::raster_image_common::{Regions, opaque_encoding, rectangular_transform};
#[cfg(test)]
use crate::raster_image_common::LIMIT;
pub use crate::sheet_image_regions::sheet_viewport;
// Compile-time identity check: DeckCraft reexports the same locked Kurbo types.
const _: fn(Affine, Rect) -> (kurbo::Affine, kurbo::Rect) = |a, r| (a, r);
fn opaque_slide_media(bytes: &std::sync::Arc<Vec<u8>>) -> bool {
    opaque_encoding(bytes) || deckcraft_render::cached_source_opacity(bytes) == Some(true)
}
fn opaque_picture(pres: &Presentation, fill: &PictureFill) -> bool {
    fill.alpha.unwrap_or(1.0) == 1.0 && fill.crop == [0.0; 4]
        && fill.adjust == Default::default()
        && matches!(&fill.mode, PictureMode::Stretch { fill_rect } if *fill_rect == [0.0; 4])
        && pres.media(fill.media).is_some_and(|m| opaque_slide_media(&m.data))
}
pub fn word_view<'a>(doc: &'a wordcraft_doc::Document, page: &wordcraft_layout::Page, view: Affine,
    width: u32, height: u32, pending: &mut Vec<&'a str>, check: &mut impl FnMut() -> Result<(), String>) -> Result<ImageRegions, String> {
    use wordcraft_layout::display::page_display;
    check()?;
    // Page pictures are drawn separately from the public display list. Until their
    // decoded tile/stretch coverage is available, absence cannot be asserted.
    if doc.settings.page_picture.is_some() { return Ok(None); }
    let mut out = Regions::new(width, height);
    let draws = page_display(doc, page, &crate::word_reader_display());
    word_draws(doc, &draws, view, WordClip::Unbounded, 0, &mut 0, &mut out, pending, check)?;
    if out.items.is_none() { pending.clear(); }
    Ok(out.items)
}

#[derive(Clone, Copy)]
enum WordClip { Unbounded, Bounds(Rect), Unknown }

fn word_draws<'a>(doc: &'a wordcraft_doc::Document, items: &[wordcraft_layout::display::Draw],
    view: Affine, clip: WordClip, depth: usize, visited: &mut usize, out: &mut Regions, pending: &mut Vec<&'a str>,
    check: &mut impl FnMut() -> Result<(), String>) -> Result<(), String> {
    use wordcraft_layout::display::Draw;
    for item in items {
        if out.items.is_none() { break; }
        if *visited % 128 == 0 { check()?; }
        *visited += 1;
        if *visited > 32_768 || depth > 32 { out.items = None; break; }
        match item {
            Draw::Image { rect, alpha, media, crop, .. } => {
                if *alpha == 0.0 { continue; }
                if *alpha != 1.0 || !crop.iter().all(|v| v.is_finite())
                    || matches!(clip, WordClip::Unknown) {
                    out.items = None; continue;
                }
                let Some((name, data)) = doc.media.get_key_value(media) else {
                    out.items = None; continue;
                };
                let header_opaque = opaque_encoding(data);
                // The regular decoder computes an exact opacity flag while premultiplying RGBA.
                // Keep uncertain coverage (e.g. cropped or unsupported sources) on the fallback path.
                if !header_opaque && (crop != &[0.0; 4] || !data.starts_with(b"\x89PNG\r\n\x1a\n")
                    || data.get(12..16) != Some(b"IHDR") || !matches!(data.get(25), Some(4 | 6))) {
                    out.items = None; continue;
                }
                let before = out.items.as_ref().map_or(0, Vec::len);
                let clipping = match clip { WordClip::Bounds(r) => Some(r), _ => None };
                out.add_clipped(Rect::new(rect.x as f64, rect.y as f64, rect.right() as f64,
                    rect.bottom() as f64), view, clipping);
                if !header_opaque && out.items.as_ref().is_some_and(|items| items.len() > before) {
                    pending.push(name.as_str());
                }
            }
            Draw::Figure { draws, .. } => word_draws(doc, draws, view, clip, depth + 1, visited, out, pending, check)?,
            Draw::Turned { x, y, turn, items } => {
                let m = Affine::new(Draw::turn_matrix(*turn, *x, *y).map(f64::from));
                word_draws(doc, items, view * m, clip, depth + 1, visited, out, pending, check)?;
            }
            Draw::Rotated { cx, cy, spin, items } => {
                let m = Affine::new(spin.matrix(*cx, *cy).map(f64::from));
                word_draws(doc, items, view * m, clip, depth + 1, visited, out, pending, check)?;
            }
            Draw::Clip { rect, items } => {
                let r = Rect::new(rect.x as f64, rect.y as f64, rect.right() as f64, rect.bottom() as f64);
                let next = if rectangular_transform(view) && [r.x0, r.y0, r.x1, r.y1].iter().all(|v| v.is_finite()) {
                    let r = view.transform_rect_bbox(r);
                    let r = match clip { WordClip::Bounds(old) => old.intersect(r), _ => r };
                    if r.width() <= 0.0 || r.height() <= 0.0 { continue; }
                    if matches!(clip, WordClip::Unknown) { WordClip::Unknown } else { WordClip::Bounds(r) }
                } else { WordClip::Unknown };
                word_draws(doc, items, view, next, depth + 1, visited, out, pending, check)?;
            }
            _ => {}
        }
    }
    Ok(())
}

fn picture(fill: Option<&Fill>) -> bool { matches!(fill, Some(Fill::Picture(_))) }
fn slide_shapes(ctx: &Ctx, shapes: &[Shape], parent: Affine, depth: usize,
    out: &mut Regions, visited: &mut usize, check: &mut impl FnMut() -> Result<(), String>) -> Result<(), String> {
    for s in shapes {
        if out.items.is_none() { break; }
        *visited += 1;
        if *visited % 128 == 0 { check()?; }
        if *visited > 32_768 || depth > 32 { out.items = None; break; }
        if s.hidden { continue; }
        let x = resolve::xfrm(ctx, s);
        if !x.is_finite() { continue; } // The renderer skips the same invalid shape.
        let m = parent * x.affine();
        match &s.kind {
            ShapeKind::Group { children, child } => {
                let r = Rect::new(child.x, child.y, child.x + child.w, child.y + child.h);
                slide_shapes(ctx, children, parent * deckcraft_geom::group_child_affine(&x, r), depth + 1, out, visited, check)?;
            }
            ShapeKind::Table(t) => {
                // Table cell layout is private to the renderer. Do not guess its image bounds.
                if t.rows.iter().any(|r| r.cells.iter().any(|c| picture(c.fill.as_ref()))) { out.items = None; }
            }
            ShapeKind::Chart(c) => {
                if picture(c.chart_fill.as_ref()) || picture(c.plot_fill.as_ref()) { out.items = None; }
            }
            ShapeKind::Ink { .. } => {}
            ShapeKind::Opaque { preview: Some(_), .. } => { out.items = None; }
            _ => {
                let (fill, _) = resolve::fill(ctx, s);
                let is_image = matches!(&s.kind, ShapeKind::Picture { .. })
                    || matches!(&s.kind, ShapeKind::Media(media) if media.poster.is_some()) || picture(fill.as_ref());
                if !is_image { continue; }
                let (effects, _) = resolve::effects(ctx, s);
                if effects.as_ref().is_some_and(|e| e.reflection.is_some() || e.soft_edge.is_some()) {
                    out.items = None; continue;
                }
                let opaque = match &s.kind {
                    ShapeKind::Picture { fill } => opaque_picture(ctx.pres, fill),
                    ShapeKind::Media(media) => media.poster.and_then(|id| ctx.pres.media(id))
                        .is_some_and(|m| opaque_slide_media(&m.data)),
                    _ => match &fill { Some(Fill::Picture(p)) => opaque_picture(ctx.pres, p), _ => false },
                };
                if !opaque || (!matches!(&s.kind, ShapeKind::Media(_)) && s.geom.preset_name() != Some("rect")) {
                    out.items = None; continue;
                }
                out.add(Rect::new(0.0, 0.0, x.w, x.h), m);
            }
        }
    }
    Ok(())
}

pub fn slide_view(pres: &Presentation, index: usize, view: Affine, width: u32, height: u32,
    check: &mut impl FnMut() -> Result<(), String>) -> Result<ImageRegions, String> {
    let Some(slide) = pres.slides.get(index) else { return Ok(None) };
    let Some(ctx) = Ctx::for_slide(pres, slide) else { return Ok(None) };
    let mut out = Regions::new(width, height);
    let (background, _) = resolve::background(&ctx, Some(slide));
    if let Fill::Picture(fill) = &background {
        if !opaque_picture(pres, fill) { return Ok(None); }
        out.add(Rect::new(0.0, 0.0, pres.slide_size.width, pres.slide_size.height), view);
    }
    let mut visited = 0;
    let (show_layout, show_master) = resolve::show_master_shapes(slide, ctx.layout);
    if show_master {
        let mc = Ctx::for_master(pres, ctx.master);
        for s in &ctx.master.shapes {
            if s.ph.is_none() { slide_shapes(&mc, std::slice::from_ref(s), view, 0, &mut out, &mut visited, check)?; }
        }
    }
    if show_layout && let Some(layout) = ctx.layout {
        let lc = Ctx::for_layout(pres, ctx.master, layout);
        for s in &layout.shapes {
            if s.ph.is_none() { slide_shapes(&lc, std::slice::from_ref(s), view, 0, &mut out, &mut visited, check)?; }
        }
    }
    slide_shapes(&ctx, &slide.shapes, view, 0, &mut out, &mut visited, check)?;
    Ok(out.items)
}

pub fn sheet_view(wb: &gridcraft_model::Workbook, lay: &gridcraft_engine::cmd::print::SheetLayout,
    view: Affine, width: u32, height: u32, check: &mut impl FnMut() -> Result<(), String>) -> Result<ImageRegions, String> {
    let Some(sh) = wb.sheet(lay.sheet) else { return Ok(None) };
    let Some(&(ri, ci)) = lay.pages.first() else { return Ok(None) };
    let (Some(&rows), Some(&cols)) = (lay.row_bands.get(ri), lay.col_bands.get(ci)) else { return Ok(None) };
    let mut out = Regions::new(width, height);
    if sh.images.is_empty() { return Ok(out.items); }
    // Same public print layout, repeated-title offsets and f32 accumulation as draw_document.
    let size = |range: (u32, u32), row: bool| -> f32 {
        (range.0..=range.1).map(|i| if row { sh.row_height(i) } else { sh.col_width(i) }).sum()
    };
    let title = |range: Option<(u32, u32)>, band: (u32, u32)| range.filter(|r| r.0 < band.0).map(|r| (r.0, r.1.min(band.0 - 1)));
    let tr = title(lay.title_rows, rows); let tc = title(lay.title_cols, cols);
    let rh = tr.map(|r| size(r, true)).unwrap_or(0.0); let cw = tc.map(|c| size(c, false)).unwrap_or(0.0);
    let k = 0.75 * lay.scale;
    let aw = (lay.page_w - lay.margins[0] - lay.margins[1]).max(36.0);
    let ah = (lay.page_h - lay.margins[2] - lay.margins[3]).max(36.0);
    let content_w = (lay.heading_w + (cw + size(cols, false))) * k;
    let content_h = (lay.heading_h + (rh + size(rows, true))) * k;
    let ox = lay.margins[0] + if lay.settings.center_h { ((aw - content_w) / 2.0).max(0.0) } else { 0.0 };
    let oy = lay.margins[2] + if lay.settings.center_v { ((ah - content_h) / 2.0).max(0.0) } else { 0.0 };
    let bx = ox + lay.heading_w * k + cw * k; let by = oy + lay.heading_h * k + rh * k;
    let ex = (cols.0..=cols.1).fold(bx, |x, c| x + sh.col_width(c) * k);
    let ey = (rows.0..=rows.1).fold(by, |y, r| y + sh.row_height(r) * k);
    let sx = sh.col_left(cols.0); let sy = sh.row_top(rows.0);
    for (i, image) in sh.images.iter().enumerate() {
        if i % 128 == 0 { check()?; }
        let a = &image.anchor;
        let x = bx + ((sh.col_left(a.cell.col) + a.dx as f64 - sx) as f32) * k;
        let y = by + ((sh.row_top(a.cell.row) + a.dy as f64 - sy) as f32) * k;
        let right = x + a.width.max(0.0) * k; let bottom = y + a.height.max(0.0) * k;
        if ![x, y, right, bottom, bx, by, ex, ey].iter().all(|v| v.is_finite()) { return Ok(None); }
        let clipped = Rect::new(x.max(bx) as f64, y.max(by) as f64, right.min(ex) as f64, bottom.min(ey) as f64);
        if clipped.width() <= 0.0 || clipped.height() <= 0.0 { continue; }
        if !opaque_encoding(&image.data) { return Ok(None); }
        out.add(clipped, view);
        if out.items.is_none() { break; }
    }
    Ok(out.items)
}


#[cfg(test)]
mod tests {
    use super::*;
    use wordcraft_layout::display::Draw;
    fn word_picture(doc: &mut wordcraft_doc::Document) -> Draw {
        let pixels = image::RgbImage::from_pixel(2, 2, image::Rgb([20, 80, 150]));
        let mut bytes = std::io::Cursor::new(Vec::new());
        pixels.write_to(&mut bytes, image::ImageFormat::Png).unwrap();
        Draw::Image { rect: wordcraft_geom::Rect::new(0.0, 0.0, 20.0, 10.0),
            media: doc.add_media(bytes.into_inner(), "png"), crop: [0.0; 4], alpha: 1.0,
            fx: Default::default(), alt: String::new(), decorative: false }
    }
    #[test] fn alpha_png_proof_is_requested_only_for_visible_unambiguous_picture_bounds() {
        let mut doc = wordcraft_doc::Document::new();
        let rgb = word_picture(&mut doc);
        let pixels = image::RgbaImage::from_pixel(2, 2, image::Rgba([20, 80, 150, 255]));
        let mut png = std::io::Cursor::new(Vec::new());
        pixels.write_to(&mut png, image::ImageFormat::Png).unwrap();
        let name = doc.add_media(png.into_inner(), "png");
        let rgba = |x, crop| Draw::Image { rect: wordcraft_geom::Rect::new(x, 5.0, 10.0, 8.0),
            media: name.clone(), crop, alpha: 1.0, fx: Default::default(), alt: String::new(), decorative: false };
        let mut needed = Vec::new();
        let mut out = Regions::new(100, 100);
        word_draws(&doc, &[rgb, rgba(25.0, [0.0; 4]), rgba(200.0, [0.0; 4])], Affine::IDENTITY,
            WordClip::Unbounded, 0, &mut 0, &mut out, &mut needed, &mut || Ok(())).unwrap();
        assert_eq!(out.items, Some(vec![[0.0, 0.0, 0.2, 0.1], [0.25, 0.05, 0.35, 0.13]]));
        assert_eq!(needed, [name.as_str()]);
        let mut out = Regions::new(100, 100);
        word_draws(&doc, &[rgba(25.0, [0.1; 4])], Affine::IDENTITY, WordClip::Unbounded,
            0, &mut 0, &mut out, &mut Vec::new(), &mut || Ok(())).unwrap();
        assert!(out.items.is_none());
    }
    #[test] fn nested_word_figures_turns_and_clips_preserve_actual_image_bounds() {
        let mut doc = wordcraft_doc::Document::new();
        let photo = word_picture(&mut doc);
        let draws = [Draw::Clip {
            rect: wordcraft_geom::Rect::new(42.0, 22.0, 6.0, 14.0),
            items: vec![Draw::Figure { alt: String::new(), kind: None, draws: vec![Draw::Turned {
                x: 50.0, y: 20.0, turn: wordcraft_doc::props::TextDirection::Down, items: vec![photo],
            }] }],
        }];
        let mut out = Regions::new(200, 200);
        word_draws(&doc, &draws, Affine::scale(2.0), WordClip::Unbounded, 0, &mut 0, &mut out, &mut Vec::new(), &mut || Ok(())).unwrap();
        assert_eq!(out.items, Some(vec![[0.42, 0.22, 0.48, 0.36]]));
    }
    #[test] fn page_background_picture_cannot_be_reported_as_no_images() {
        let mut doc = wordcraft_doc::Document::new();
        let photo = word_picture(&mut doc);
        let Draw::Image { media, .. } = photo else { unreachable!() };
        doc.settings.page_picture = Some(wordcraft_doc::PagePicture {
            media, fill_type: "tile".into(), ..Default::default()
        });
        let page = wordcraft_layout::Page { w: 100.0, h: 100.0, ..Default::default() };
        assert!(word_view(&doc, &page, Affine::IDENTITY, 100, 100, &mut Vec::new(), &mut || Ok(())).unwrap().is_none());
    }
    #[test] fn fully_clipped_nested_image_proves_no_visible_image() {
        let mut doc = wordcraft_doc::Document::new();
        let photo = word_picture(&mut doc);
        let draws = [Draw::Clip {
            rect: wordcraft_geom::Rect::new(40.0, 40.0, 10.0, 10.0),
            items: vec![Draw::Figure { alt: String::new(), kind: None, draws: vec![photo] }],
        }];
        let mut out = Regions::new(100, 100);
        word_draws(&doc, &draws, Affine::IDENTITY, WordClip::Unbounded, 0, &mut 0, &mut out, &mut Vec::new(), &mut || Ok(())).unwrap();
        assert_eq!(out.items, Some(vec![]));
    }
    #[test] fn mirrored_word_images_are_rectangular_but_oblique_rotations_are_unknown() {
        let mut doc = wordcraft_doc::Document::new();
        let photo = word_picture(&mut doc);
        let mirrored = [Draw::Rotated { cx: 50.0, cy: 50.0,
            spin: wordcraft_geom::Spin::new(0.0, true, false), items: vec![photo.clone()] }];
        let mut out = Regions::new(100, 100);
        word_draws(&doc, &mirrored, Affine::IDENTITY, WordClip::Unbounded, 0, &mut 0, &mut out, &mut Vec::new(), &mut || Ok(())).unwrap();
        assert_eq!(out.items, Some(vec![[0.8, 0.0, 1.0, 0.1]]));
        let rotated = [Draw::Rotated { cx: 50.0, cy: 50.0,
            spin: wordcraft_geom::Spin::new(30.0, false, false), items: vec![photo] }];
        let mut out = Regions::new(100, 100);
        word_draws(&doc, &rotated, Affine::IDENTITY, WordClip::Unbounded, 0, &mut 0, &mut out, &mut Vec::new(), &mut || Ok(())).unwrap();
        assert!(out.items.is_none(), "a rotated raster still renders, but its enclosing box is not opaque");
    }
    #[test] fn nested_word_images_retain_alpha_unknown_and_cancellation() {
        let mut doc = wordcraft_doc::Document::new();
        let mut photo = word_picture(&mut doc);
        if let Draw::Image { alpha, .. } = &mut photo { *alpha = 0.5; }
        let draws = [Draw::Figure { alt: String::new(), kind: None, draws: vec![photo] }];
        let mut out = Regions::new(100, 100);
        word_draws(&doc, &draws, Affine::IDENTITY, WordClip::Unbounded, 0, &mut 0, &mut out, &mut Vec::new(), &mut || Ok(())).unwrap();
        assert!(out.items.is_none());
        let error = word_draws(&doc, &draws, Affine::IDENTITY, WordClip::Unbounded, 0, &mut 0,
            &mut Regions::new(100, 100), &mut Vec::new(), &mut || Err("cancelled".into())).unwrap_err();
        assert_eq!(error, "cancelled");
    }
    #[test] fn complete_bounds_clip_without_claiming_unsupported_or_overflowed_geometry() {
        let mut out = Regions::new(100, 200);
        assert_eq!(out.items.as_ref().unwrap().len(), 0);
        out.add(Rect::new(-10.0, 20.0, 50.0, 250.0), Affine::IDENTITY);
        assert_eq!(out.items, Some(vec![[0.0, 0.1, 0.5, 1.0]]));
        out.add(Rect::new(0.0, 0.0, 10.0, 10.0), Affine::rotate(0.3));
        assert!(out.items.is_none());
        let mut out = Regions::new(100, 100);
        for _ in 0..=LIMIT { out.add(Rect::new(0.0, 0.0, 10.0, 10.0), Affine::IDENTITY); }
        assert!(out.items.is_none());
    }
}
