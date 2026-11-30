use gridcraft_pdf::{Font, Page, PdfDoc, Point, RasterImage, Rect};

const IDENTITY: [f64; 4] = [1.0, 1.0, 0.0, 0.0];

fn render(width: u32, height: u32, view: [f64; 4], draw: impl FnOnce(&mut Page)) -> RasterImage {
    let [sx, sy, dx, dy] = view;
    let mut document = PdfDoc::new_raster_region(width, height, sx, sy, dx, dy).unwrap();
    draw(document.add_page(width as f32, height as f32));
    document.finish_raster().unwrap()
}

fn pixel(image: &RasterImage, x: u32, y: u32) -> [u8; 4] {
    assert!(x < image.width && y < image.height);
    let offset = ((y * image.width + x) * 4) as usize;
    image.pixels[offset..offset + 4].try_into().unwrap()
}

fn same_pixels(actual: &RasterImage, expected: &RasterImage) {
    assert_eq!(
        (actual.width, actual.height),
        (expected.width, expected.height)
    );
    assert_eq!(actual.pixels.len(), expected.pixels.len());
    let difference = actual
        .pixels
        .chunks_exact(4)
        .zip(expected.pixels.chunks_exact(4))
        .enumerate()
        .find(|(_, (a, b))| a != b);
    assert!(
        difference.is_none(),
        "first unequal RGBA pixel: {difference:?}"
    );
}

#[test]
fn ordinary_clip_applies_to_each_paint_without_isolating_a_group() {
    let image = render(4, 4, IDENTITY, |page| {
        page.save();
        page.clip_rect(0.5, 0.0, 3.5, 4.0);
        page.fill_rect(0.0, 0.0, 4.0, 4.0, [0, 0, 0]);
        page.fill_rect(0.0, 0.0, 4.0, 4.0, [0, 0, 0]);
        page.restore();
    });
    // Half-pixel ordinary clipping applies to both paints. In the pinned lowp
    // pipeline white -> 127 -> 64. An isolated group would produce 127 once.
    for y in 0..4 {
        for x in 0..4 {
            assert_eq!(
                pixel(&image, x, y),
                if x == 0 {
                    [64, 64, 64, 255]
                } else {
                    [0, 0, 0, 255]
                }
            );
        }
    }
}

#[test]
fn nested_fractional_clips_intersect_without_multiplying_edge_coverage() {
    let image = render(4, 4, IDENTITY, |page| {
        page.save();
        page.clip_rect(0.5, 0.0, 3.5, 4.0);
        page.save();
        page.clip_rect(0.5, 0.0, 3.5, 4.0);
        page.fill_rect(0.0, 0.0, 4.0, 4.0, [0, 0, 0]);
        page.restore();
        page.restore();
    });
    // Intersecting an identical rectangle changes no coverage. Two isolated
    // clip masks would incorrectly attenuate this edge twice, producing 191.
    for y in 0..4 {
        for x in 0..4 {
            assert_eq!(
                pixel(&image, x, y),
                if x == 0 {
                    [127, 127, 127, 255]
                } else {
                    [0, 0, 0, 255]
                }
            );
        }
    }
}

#[test]
fn fractional_clip_preserves_straight_alpha_image_colors() {
    let image = render(2, 1, IDENTITY, |page| {
        page.save();
        page.clip_rect(0.5, 0.0, 1.5, 1.0);
        page.image_rgba(
            Rect::new(0.0, 0.0, 2.0, 1.0),
            &[200, 40, 80, 180, 0, 90, 220, 255],
            [2, 1],
        );
        page.restore();
    });
    // The first texel premultiplies to [141,28,56,180], then receives mask128
    // over white. Neither clipping nor image decoding may premultiply twice.
    assert_eq!(image.pixels, [235, 179, 193, 255, 0, 90, 220, 255]);
}

#[test]
fn nested_clips_preserve_translucent_image_source_over() {
    let paint = |page: &mut Page, rect| {
        page.image_rgba(rect, &[255, 0, 0, 128], [1, 1]);
        page.image_rgba(rect, &[0, 0, 255, 128], [1, 1]);
    };
    let actual = render(32, 24, IDENTITY, |page| {
        page.save();
        page.clip_rect(4.5, 3.25, 24.0, 18.5);
        page.save();
        page.clip_rect(8.25, 6.5, 22.0, 14.25);
        paint(page, Rect::new(0.0, 0.0, 32.0, 24.0));
        page.restore();
        page.restore();
    });
    let expected = render(32, 24, IDENTITY, |page| {
        // Independently intersected rectangle: [8.25,28.5] x [6.5,20.75].
        paint(page, Rect::new(8.25, 6.5, 20.25, 14.25));
    });
    same_pixels(&actual, &expected);
    assert_eq!(pixel(&actual, 12, 10), [127, 64, 192, 255]);
    assert_eq!(pixel(&actual, 0, 0), [255; 4]);
    assert_ne!(
        pixel(&actual, 8, 10),
        pixel(&actual, 12, 10),
        "fractional edge remains antialiased"
    );
}

#[test]
fn full_canvas_clips_preserve_grid_chart_and_alpha_composition() {
    for top in [14.666687_f32, 14.666666_f32] {
        let draw = |page: &mut Page, clipped: bool| {
            if clipped {
                page.save();
                page.clip_rect(0.0, 0.0, 64.0, 48.0);
            }
            if clipped {
                page.save();
                page.clip_rect(0.0, 0.0, 64.0, 48.0);
            }
            page.stroke_line(0.0, top, 64.0, top, 0.46666667, [176; 3]);
            if clipped {
                page.restore();
            }
            if clipped {
                page.save();
                page.clip_rect(0.0, 0.0, 64.0, 48.0);
            }
            page.fill_rect(8.0, top, 48.0, 24.0, [255; 3]);
            page.rect_stroke(8.0, top, 48.0, 24.0, 1.0, [217; 3]);
            page.image_rgba(
                Rect::new(20.25, 22.5, 16.5, 8.25),
                &[200, 40, 80, 180],
                [1, 1],
            );
            if clipped {
                page.restore();
                page.restore();
            }
        };
        let direct = render(64, 48, IDENTITY, |page| draw(page, false));
        let clipped = render(64, 48, IDENTITY, |page| draw(page, true));
        same_pixels(&clipped, &direct);
        assert_eq!(pixel(&clipped, 16, 14), [219, 219, 219, 255]);
    }
}

#[test]
fn empty_and_disjoint_clips_restore_without_hiding_later_paints() {
    for rect in [
        Rect::new(3.0, 3.0, 0.0, 2.0),
        Rect::new(3.0, 3.0, 2.0, 0.0),
        Rect::new(3.0, 3.0, -2.0, 2.0),
        Rect::new(3.0, 3.0, 2.0, -2.0),
        Rect::new(7.0, 7.0, 1.0, 1.0),
    ] {
        let actual = render(8, 8, IDENTITY, |page| {
            page.save();
            page.clip_rect(2.0, 2.0, 4.0, 4.0);
            page.save();
            page.clip_rect(rect.x, rect.y, rect.width, rect.height);
            page.fill_rect(0.0, 0.0, 8.0, 8.0, [255, 0, 0]);
            page.restore();
            page.fill_rect(2.0, 2.0, 1.0, 1.0, [0, 255, 0]);
            page.restore();
            page.restore(); // The documented extra restore is harmless.
            page.fill_rect(0.0, 0.0, 1.0, 1.0, [0; 3]);
        });
        for y in 0..8 {
            for x in 0..8 {
                let expected = if (x, y) == (0, 0) {
                    [0, 0, 0, 255]
                } else if (x, y) == (2, 2) {
                    [0, 255, 0, 255]
                } else {
                    [255; 4]
                };
                assert_eq!(
                    pixel(&actual, x, y),
                    expected,
                    "empty clip {rect:?}, pixel ({x},{y})"
                );
            }
        }
    }
}

#[test]
fn transformed_clip_uses_page_view_after_rotated_text() {
    let actual = render(64, 48, [1.5, 2.0, -2.25, 0.5], |page| {
        // Leaves a glyph transform in the renderer, but no visible ink.
        page.text_rotated(
            Point::new(-200.0, -200.0),
            12.0,
            Font::Helvetica,
            [0; 3],
            "A",
            0.37,
        );
        page.save();
        page.clip_rect(6.0, 4.0, 24.0, 16.0);
        page.save();
        page.clip_rect(10.0, 8.0, 28.0, 20.0);
        page.fill_rect(0.0, 0.0, 64.0, 48.0, [40, 90, 160]);
        page.restore();
        page.restore();
    });
    let expected = render(64, 48, IDENTITY, |page| {
        // Page intersection [10,30] x [8,20], transformed independently.
        page.fill_rect(12.75, 16.5, 30.0, 24.0, [40, 90, 160]);
    });
    same_pixels(&actual, &expected);
    assert_eq!(pixel(&actual, 20, 20), [40, 90, 160, 255]);
    assert_eq!(pixel(&actual, 0, 0), [255; 4]);
}

#[test]
fn restore_unwinds_to_saved_depth_and_finish_unwinds_remaining_clips() {
    let draw = |page: &mut Page, close: bool| {
        page.save();
        page.clip_rect(2.0, 2.0, 28.0, 20.0);
        page.save();
        page.clip_rect(4.0, 4.0, 20.0, 12.0);
        page.clip_rect(8.0, 6.0, 12.0, 8.0); // Two clips at one saved depth.
        page.save();
        page.restore(); // A save without a clip must not remove either clip.
        page.fill_rect(0.0, 0.0, 32.0, 24.0, [255, 0, 0]);
        page.restore(); // Removes both inner clips, retaining the outer clip.
        page.fill_rect(0.0, 16.0, 32.0, 8.0, [0, 0, 255]);
        page.save();
        page.clip_rect(0.0, 0.0, 0.0, 0.0);
        page.fill_rect(0.0, 0.0, 32.0, 24.0, [0; 3]);
        if close {
            page.restore();
            page.restore();
        }
    };
    let finished_open = render(32, 24, IDENTITY, |page| draw(page, false));
    let restored = render(32, 24, IDENTITY, |page| draw(page, true));
    let expected = render(32, 24, IDENTITY, |page| {
        page.fill_rect(8.0, 6.0, 12.0, 8.0, [255, 0, 0]);
        page.fill_rect(2.0, 16.0, 28.0, 6.0, [0, 0, 255]);
    });
    same_pixels(&finished_open, &expected);
    same_pixels(&restored, &expected);
}
