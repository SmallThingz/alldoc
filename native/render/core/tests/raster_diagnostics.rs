#![cfg(feature = "raster-diagnostics")]

use gridcraft_pdf::raster_diagnostic::{PathEl, RasterDiagnosticSink, RasterEvent, Stroke};
use gridcraft_pdf::{Font, PdfDoc, Point, RasterImage, Rect};
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct State {
    starts: Vec<(u32, u32, [u64; 6], String)>,
    saves: Vec<usize>,
    restores: Vec<(usize, usize, bool)>,
    clips: Vec<([u64; 4], [u64; 6], usize)>,
    union_clips: Vec<(Vec<[u64; 4]>, [u64; 6], usize)>,
    fills: usize,
    texts: usize,
    glyph_runs: usize,
    glyph_results: usize,
    lines: Vec<Line>,
    strokes: Vec<SubmittedStroke>,
    omitted: Vec<(&'static str, Option<[f64; 4]>)>,
    omitted_draws: Vec<u64>,
    finishes: Vec<Option<String>>,
}

struct Line {
    draw: u64,
    object: Option<usize>,
    primitive: usize,
    raw: Vec<[u32; 2]>,
    mapped: Vec<[u32; 2]>,
    xf: [u32; 3],
    color: [u8; 4],
    width: u32,
    dash: bool,
    computed_width: u32,
    computed_dash: Vec<u32>,
    computed_color: [u8; 3],
}

struct SubmittedStroke {
    draw: u64,
    path: Vec<PathEl>,
    transform: [u64; 6],
    stroke: Stroke,
    color: [u8; 3],
}

struct Capture {
    select: bool,
    state: Mutex<State>,
}

impl Capture {
    fn new(select: bool) -> Self {
        Self {
            select,
            state: Mutex::new(State::default()),
        }
    }
}

impl RasterDiagnosticSink for Capture {
    fn select_text(&self, _: &str) -> bool {
        self.select
    }
    fn select_line(&self, _: &[[f32; 2]], _: f32, _: [u8; 3]) -> bool {
        self.select
    }
    fn event(&self, event: RasterEvent<'_>) {
        let mut s = self.state.lock().unwrap();
        match event {
            RasterEvent::Start {
                width,
                height,
                view,
                level,
            } => {
                s.starts
                    .push((width, height, view.map(f64::to_bits), level.to_owned()));
            }
            RasterEvent::Save { depth } => s.saves.push(depth),
            RasterEvent::Restore { from, to, finish } => s.restores.push((from, to, finish)),
            RasterEvent::Clip {
                rect,
                transform,
                depth,
            } => {
                s.clips
                    .push((rect.map(f64::to_bits), transform.map(f64::to_bits), depth));
            }
            RasterEvent::ClipRects { rects, transform, depth } => {
                s.union_clips.push((rects.iter().map(|r| r.map(f64::to_bits)).collect(),
                    transform.map(f64::to_bits), depth));
            }
            RasterEvent::FillRect { .. } => s.fills += 1,
            RasterEvent::TextStart { .. } => s.texts += 1,
            RasterEvent::GlyphRun { glyphs, .. } => {
                assert!(!glyphs.is_empty());
                s.glyph_runs += 1;
            }
            RasterEvent::GlyphResult { success, .. } => {
                assert!(success);
                s.glyph_results += 1;
            }
            RasterEvent::BoldPath {
                path,
                transform,
                stroke,
                empty,
                ..
            } => {
                assert_eq!(empty, path.is_empty());
                assert_eq!(transform.is_none(), empty);
                assert_eq!(stroke.is_none(), empty);
            }
            RasterEvent::LinePrimitive {
                draw,
                object,
                primitive,
                points,
                mapped,
                xf,
                color,
                width,
                dash,
                computed_width,
                computed_dash,
                computed_color,
            } => {
                s.lines.push(Line {
                    draw,
                    object,
                    primitive,
                    raw: points.iter().map(|p| p.map(f32::to_bits)).collect(),
                    mapped: mapped.iter().map(|p| p.map(f32::to_bits)).collect(),
                    xf: xf.map(f32::to_bits),
                    color,
                    width: width.to_bits(),
                    dash,
                    computed_width: computed_width.to_bits(),
                    computed_dash: computed_dash.iter().map(|v| v.to_bits()).collect(),
                    computed_color,
                });
            }
            RasterEvent::Stroke {
                draw,
                path,
                transform,
                stroke,
                color,
            } => {
                s.strokes.push(SubmittedStroke {
                    draw,
                    path: path.to_vec(),
                    transform: transform.map(f64::to_bits),
                    stroke: stroke.clone(),
                    color,
                });
            }
            RasterEvent::Omitted { draw, kind, bounds } => {
                s.omitted.push((kind, bounds));
                s.omitted_draws.push(draw);
            }
            RasterEvent::SemanticClips { .. } | RasterEvent::LayerStart { .. } | RasterEvent::LayerEnd => {
                panic!("This ordinary raster fixture must not silently omit semantic layer events");
            }
            RasterEvent::Finish { error } => s.finishes.push(error.map(str::to_owned)),
        }
    }
}

fn scene(capture: Option<Arc<Capture>>) -> RasterImage {
    let mut doc = PdfDoc::new_raster_region(64, 48, 1.5, 2.0, -2.25, 0.5).unwrap();
    if let Some(capture) = capture {
        doc.set_raster_diagnostic(capture).unwrap();
    }
    let page = doc.add_page(64.0, 48.0);
    // A glyph transform must not leak into either the recorded or actual clip transform.
    page.text_rotated(
        Point::new(-200.0, -200.0),
        12.0,
        Font::Helvetica,
        [0; 3],
        "A",
        0.37,
    );
    page.text_rotated(
        Point::new(4.0, 8.0),
        8.0,
        Font::HelveticaBold,
        [35, 74, 115],
        "capture",
        0.0,
    );
    page.save();
    page.clip_rect(3.0, 2.0, 28.0, 18.0);
    page.save();
    page.clip_rect(8.0, 4.0, 0.0, 6.0);
    page.fill_rect(0.0, 0.0, 64.0, 48.0, [255, 0, 0]);
    page.restore();
    page.image_rgba(
        Rect::new(8.0, 8.0, 4.0, 2.0),
        &[200, 40, 80, 180, 0, 90, 220, 255],
        [2, 1],
    );
    page.save();
    page.clip_rect(12.25, 6.5, 12.0, 8.0);
    page.fill_rect(12.0, 10.0, 8.0, 2.0, [40, 90, 160]);
    page.restore();
    page.restore();
    page.save();
    page.clip_rect(0.0, 0.0, 2.0, 2.0);
    page.fill_rect(0.0, 0.0, 64.0, 48.0, [0, 128, 0]);
    // finish must report and unwind this remaining clip exactly once.
    doc.finish_raster().unwrap()
}

#[test]
fn capture_keeps_transformed_nested_empty_clip_and_alpha_pixels_exact() {
    let plain = scene(None);
    let capture = Arc::new(Capture::new(true));
    let observed = scene(Some(capture.clone()));
    assert_eq!(observed.pixels, plain.pixels);
    assert!(observed.pixels.chunks_exact(4).any(|p| p != [255; 4]));
    let s = capture.state.lock().unwrap();
    assert_eq!(s.starts.len(), 1);
    assert_eq!((s.starts[0].0, s.starts[0].1), (64, 48));
    let view = [1.5_f64, 0.0, 0.0, 2.0, -2.25, 0.5].map(f64::to_bits);
    assert_eq!(s.starts[0].2, view);
    assert!(!s.starts[0].3.is_empty());
    assert_eq!(s.saves, [0, 1, 1, 0]);
    assert_eq!(
        s.restores,
        [(2, 1, false), (2, 1, false), (1, 0, false), (1, 0, true)]
    );
    assert_eq!(s.clips.len(), 4);
    assert!(s.clips.iter().all(|(_, transform, _)| *transform == view));
    assert_eq!(s.clips[1].0, [8.0_f64, 4.0, 8.0, 10.0].map(f64::to_bits));
    assert_eq!(s.fills, 3);
    assert_eq!(s.texts, 2);
    assert!(s.glyph_runs >= 2);
    assert_eq!(s.glyph_runs, s.glyph_results);
    assert_eq!(s.omitted.len(), 1);
    assert_eq!(s.omitted[0].0, "image");
    assert!(s.omitted[0].1.is_some());
    assert_eq!(s.finishes, [None]);
}

#[test]
fn selected_line_records_raw_mapped_and_submitted_path_bits() {
    let capture = Arc::new(Capture::new(true));
    let mut doc = PdfDoc::new_raster_region(64, 32, 1.0, 1.0, 0.0, 0.0).unwrap();
    doc.set_raster_diagnostic(capture.clone()).unwrap();
    let page = doc.add_page(64.0, 32.0);
    let raw = [[f32::from_bits(0x3f80_0001), 2.5_f32], [30.25, 15.125]];
    let xf = [3.25_f32, -1.75, 1.125];
    let mapped: Vec<[f32; 2]> = raw
        .iter()
        .map(|p| [xf[0] + p[0] * xf[2], xf[1] + p[1] * xf[2]])
        .collect();
    let color = [79, 129, 189];
    let width = 1.25_f32;
    let computed_width = (width * xf[2]).max(0.1);
    let dash = [3.0 * xf[2], 2.0 * xf[2]];
    page.set_raster_diagnostic_object(Some(9));
    page.raster_diagnostic_line(
        4,
        &raw,
        &mapped,
        xf,
        [79, 129, 189, 255],
        width,
        true,
        computed_width,
        &dash,
        color,
    );
    page.polyline(&mapped, computed_width, color, &dash);
    let image = doc.finish_raster().unwrap();
    assert!(image.pixels.chunks_exact(4).any(|p| p != [255; 4]));
    let s = capture.state.lock().unwrap();
    assert_eq!(s.lines.len(), 1);
    assert_eq!(s.strokes.len(), 1);
    let line = &s.lines[0];
    let stroke = &s.strokes[0];
    assert_eq!(line.draw, stroke.draw);
    assert!(line.draw > 0);
    assert_eq!((line.object, line.primitive), (Some(9), 4));
    assert_eq!(line.raw, raw.map(|p| p.map(f32::to_bits)));
    assert_eq!(
        line.mapped,
        mapped
            .iter()
            .map(|p| p.map(f32::to_bits))
            .collect::<Vec<_>>()
    );
    assert_eq!(line.xf, xf.map(f32::to_bits));
    assert_eq!(line.color, [79, 129, 189, 255]);
    assert_eq!(line.width, width.to_bits());
    assert!(line.dash);
    assert_eq!(line.computed_width, computed_width.to_bits());
    assert_eq!(line.computed_dash, dash.map(f32::to_bits));
    assert_eq!(line.computed_color, color);
    assert_eq!(stroke.color, color);
    assert_eq!(
        stroke.transform,
        [1.0_f64, 0.0, 0.0, 1.0, 0.0, 0.0].map(f64::to_bits)
    );
    assert_eq!(
        stroke.stroke.width.to_bits(),
        (computed_width as f64).to_bits()
    );
    assert_eq!(stroke.stroke.miter_limit.to_bits(), 10.0_f64.to_bits());
    assert_eq!(stroke.stroke.dash_offset.to_bits(), 0.0_f64.to_bits());
    assert_eq!(
        stroke
            .stroke
            .dash_pattern
            .iter()
            .map(|v| v.to_bits())
            .collect::<Vec<_>>(),
        dash.map(|v| (v as f64).to_bits())
    );
    assert_eq!(format!("{:?}", stroke.stroke.start_cap), "Butt");
    assert_eq!(format!("{:?}", stroke.stroke.end_cap), "Butt");
    assert_eq!(format!("{:?}", stroke.stroke.join), "Round");
    assert_eq!(stroke.path.len(), 2);
    match (&stroke.path[0], &stroke.path[1]) {
        (PathEl::MoveTo(a), PathEl::LineTo(b)) => {
            assert_eq!(
                [a.x.to_bits(), a.y.to_bits()],
                mapped[0].map(|v| (v as f64).to_bits())
            );
            assert_eq!(
                [b.x.to_bits(), b.y.to_bits()],
                mapped[1].map(|v| (v as f64).to_bits())
            );
        }
        other => panic!("Unexpected submitted line path: {other:?}"),
    }
    assert!(s.omitted.is_empty());
    assert_eq!(s.finishes, [None]);
}

#[test]
fn omitted_draws_and_failed_finish_are_explicit() {
    let capture = Arc::new(Capture::new(false));
    let mut doc = PdfDoc::new_raster_region(32, 24, 1.0, 1.0, 0.0, 0.0).unwrap();
    doc.set_raster_diagnostic(capture.clone()).unwrap();
    let page = doc.add_page(32.0, 24.0);
    page.text_rotated(
        Point::new(1.0, 10.0),
        8.0,
        Font::Helvetica,
        [0; 3],
        "plain",
        0.0,
    );
    page.stroke_line(1.0, 12.0, 20.0, 12.0, 1.0, [0; 3]);
    page.image_rgba(Rect::new(2.0, 14.0, 2.0, 2.0), &[0, 0, 0, 255], [1, 1]);
    doc.finish_raster().unwrap();
    let s = capture.state.lock().unwrap();
    assert_eq!(s.omitted.len(), 3);
    assert_eq!(s.omitted[0], ("text", None));
    assert_eq!(s.omitted[1].0, "stroke");
    assert!(s.omitted[1].1.is_some());
    assert_eq!(s.omitted[2].0, "image");
    assert!(s.omitted[2].1.is_some());
    assert_eq!(s.texts, 0);
    assert_eq!(s.glyph_runs, 0);
    assert_eq!(s.finishes, [None]);
    drop(s);

    let failed = Arc::new(Capture::new(true));
    let mut doc = PdfDoc::new_raster_region(8, 8, 1.0, 1.0, 0.0, 0.0).unwrap();
    doc.set_raster_diagnostic(failed.clone()).unwrap();
    doc.add_page(8.0, 8.0).text_rotated(
        Point::new(0.0, 4.0),
        12.0,
        Font::Helvetica,
        [0; 3],
        &"A".repeat(256 * 1024 + 1),
        0.0,
    );
    assert!(doc.finish_raster().is_err());
    let s = failed.state.lock().unwrap();
    assert_eq!(s.starts.len(), 1);
    assert_eq!(s.glyph_runs, 0);
    assert_eq!(s.finishes.len(), 1);
    assert!(
        s.finishes[0]
            .as_ref()
            .is_some_and(|error| !error.is_empty())
    );
}

#[test]
fn worksheet_chart_traversal_binds_object_and_actual_line_draw() {
    use gridcraft_core::{CellRef, Value};
    use gridcraft_engine::cmd::print::{
        render_sheet_region_with_diagnostics, render_sheet_region_with_text_cache,
    };
    use gridcraft_model::{
        Anchor, Chart, ChartKind, Color, LegendPos, LineIndex, Series, Workbook,
    };
    let mut workbook = Workbook::new();
    let sheet = workbook.sheet_mut(0).unwrap();
    sheet.default_col_width = 40.0;
    sheet.default_row_height = 20.0;
    sheet.show_gridlines = false;
    for (row, (category, value)) in [("A", 1.0), ("B", 3.0), ("C", 2.0)].iter().enumerate() {
        sheet.set_value(CellRef::new(row as u32, 0), Value::from(*category));
        sheet.set_value(CellRef::new(row as u32, 1), Value::Number(*value));
    }
    sheet.charts.push(Chart {
        data_table: None, hole_size: 75, first_slice_angle: 0,
        id: 17,
        kind: ChartKind::Line,
        anchor: Anchor {
            cell: CellRef::new(2, 3),
            width: 180.0,
            height: 140.0,
            ..Anchor::default()
        },
        title: None,
        series: vec![Series {
            categories: Some("Sheet1!$A$1:$A$3".into()),
            values: "Sheet1!$B$1:$B$3".into(),
            color: Some(Color::rgb(79, 129, 189)),
            ..Series::default()
        }],
        legend: LegendPos::None,
        data_labels: false,
        gridlines: false,
        style: 0,
        x_title: None,
        y_title: None,
        source: None,
        by_rows: false,
        show_hidden_data: false,
        pivot: None,
    });
    let sheet = workbook.sheet(0).unwrap();
    let rows = LineIndex::new(&sheet.rows, sheet.default_row_height, 64);
    let cols = LineIndex::new(&sheet.cols, sheet.default_col_width, 32);
    let mut plain_cf = None;
    let plain = render_sheet_region_with_text_cache(
        &workbook,
        0,
        &rows,
        &cols,
        &mut plain_cf,
        0.0,
        0.0,
        360,
        240,
        1.0,
        64,
        32,
        None,
    )
    .unwrap();
    let capture = Arc::new(Capture::new(true));
    let mut observed_cf = None;
    let observed = render_sheet_region_with_diagnostics(
        &workbook,
        0,
        &rows,
        &cols,
        &mut observed_cf,
        0.0,
        0.0,
        360,
        240,
        1.0,
        64,
        32,
        None,
        Some(capture.clone()),
    )
    .unwrap();
    assert_eq!(observed.pixels, plain.pixels);
    let s = capture.state.lock().unwrap();
    let series: Vec<_> = s
        .lines
        .iter()
        .filter(|line| line.color == [79, 129, 189, 255])
        .collect();
    assert_eq!(
        series.len(),
        1,
        "The real chart must emit its connected three-point series"
    );
    let line = series[0];
    assert_eq!(
        line.object,
        Some(0),
        "Object index belongs to the actual chart loop"
    );
    assert!(line.primitive > 0);
    assert_eq!(line.raw.len(), 3);
    assert_eq!(line.xf, [120.0_f32, 40.0, 1.0].map(f32::to_bits));
    assert_eq!(line.mapped.len(), line.raw.len());
    let [ox, oy, k] = line.xf.map(f32::from_bits);
    for (raw, mapped) in line.raw.iter().zip(&line.mapped) {
        let [x, y] = raw.map(f32::from_bits);
        assert_eq!(*mapped, [(ox + x * k).to_bits(), (oy + y * k).to_bits()]);
    }
    let submitted: Vec<_> = s
        .strokes
        .iter()
        .filter(|stroke| stroke.draw == line.draw)
        .collect();
    assert_eq!(submitted.len(), 1);
    assert_eq!(submitted[0].color, [79, 129, 189]);
    assert_eq!(submitted[0].path.len(), line.mapped.len());
    for (element, expected) in submitted[0].path.iter().zip(&line.mapped) {
        let point = match element {
            PathEl::MoveTo(point) | PathEl::LineTo(point) => point,
            _ => panic!("Line unexpectedly changed path type"),
        };
        assert_eq!(
            [point.x.to_bits(), point.y.to_bits()],
            expected.map(|bits| (f32::from_bits(bits) as f64).to_bits())
        );
    }
    assert!(s.glyph_runs > 0);
    assert_eq!(s.glyph_runs, s.glyph_results);
    assert_eq!(s.finishes, [None]);
}

#[test]
fn skipped_selected_line_keeps_unique_ids_and_does_not_select_later_draws() {
    let capture = Arc::new(Capture::new(true));
    let mut doc = PdfDoc::new_raster_region(24, 16, 1.0, 1.0, 0.0, 0.0).unwrap();
    doc.set_raster_diagnostic(capture.clone()).unwrap();
    let page = doc.add_page(24.0, 16.0);
    let single = [[2.0_f32, 2.0]];
    let color = [79, 129, 189];
    page.set_raster_diagnostic_object(Some(0));
    page.raster_diagnostic_line(
        7,
        &single,
        &single,
        [0.0, 0.0, 1.0],
        [79, 129, 189, 255],
        1.0,
        false,
        1.0,
        &[],
        color,
    );
    page.polyline(&single, 1.0, color, &[]);
    // This draw has no chart-primitive selection and must stay omitted.
    page.stroke_line(0.0, 4.0, 12.0, 4.0, 1.0, [0; 3]);
    let valid = [[2.0_f32, 8.0], [18.0, 8.0]];
    page.raster_diagnostic_line(
        8,
        &valid,
        &valid,
        [0.0, 0.0, 1.0],
        [79, 129, 189, 255],
        1.0,
        false,
        1.0,
        &[],
        color,
    );
    page.polyline(&valid, 1.0, color, &[]);
    doc.finish_raster().unwrap();
    let s = capture.state.lock().unwrap();
    assert_eq!(s.lines.len(), 2);
    assert_eq!(s.strokes.len(), 1);
    assert_eq!((s.lines[0].primitive, s.lines[1].primitive), (7, 8));
    assert!(s.lines[0].draw > 0 && s.lines[0].draw < s.lines[1].draw);
    assert_eq!(s.strokes[0].draw, s.lines[1].draw);
    assert_eq!(s.omitted.len(), 2);
    assert_eq!(s.omitted[0], ("skipped-polyline", None));
    assert_eq!(s.omitted_draws[0], s.lines[0].draw);
    assert_eq!(s.omitted[1].0, "stroke");
    assert!(s.omitted_draws[1] > s.lines[0].draw && s.omitted_draws[1] < s.lines[1].draw);
    assert_eq!(s.finishes, [None]);
}
