//! Opt-in worksheet input evidence; no font discovery or rendering.
use serde_json::{Value, json};
const SCHEMA: u32 = 1;
#[cfg(feature = "raster-diagnostics")]
const LIMIT: usize = super::JSON_LIMIT;

#[derive(Clone)]
pub(super) struct Request {
    id: u32,
    kind: String,
    sheet_point: [f64; 2],
    local_point: [f64; 2],
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn diagnostic_request_is_explicit_and_finite() {
        let valid = json!({"schemaVersion":1,"target":{"kind":"heading","x":579,"y":43}});
        let request = Request::parse(&valid, 7, 512.0, 0.0, 1.0).unwrap();
        assert_eq!(request.local_point, [67.0, 43.0]);
        for bad in [
            json!(true),
            json!({"schemaVersion":2,"target":valid["target"]}),
            json!({"schemaVersion":1,"target":{"kind":"unknown","x":579,"y":43}}),
            json!({"schemaVersion":1,"target":{"kind":"heading","x":"579","y":43}}),
        ] {
            assert!(Request::parse(&bad, 7, 512.0, 0.0, 1.0).is_err());
        }
        assert!(Request::parse(&valid, 0, 512.0, 0.0, 1.0).is_err());
        assert!(Request::parse(&valid, 7, f64::MAX, 0.0, f64::MAX).is_err());
    }
    #[test]
    fn float64_wire_preserves_signed_zero_and_low_bits() {
        for value in [
            -0.0,
            0.0,
            579.35491943359375,
            67.354888916015625,
            f64::from_bits(1),
        ] {
            let wire = f64_bits(value);
            assert_eq!(wire.len(), 16);
            assert_eq!(u64::from_str_radix(&wire, 16).unwrap(), value.to_bits());
        }
    }
    #[cfg(not(feature = "raster-diagnostics"))]
    #[test]
    fn feature_off_returns_explicit_unsupported_metadata() {
        let request = Request::parse(
            &json!({"schemaVersion":1,"target":{"kind":"heading","x":579,"y":43}}),
            7,
            512.0,
            0.0,
            1.0,
        )
        .unwrap();
        let mut metadata = json!({"width":1080,"height":720,"rasterRegions":[]});
        request.unsupported(&mut metadata);
        assert_eq!(metadata["width"], 1080);
        assert_eq!(metadata["diagnostic"]["enabled"], false);
        assert_eq!(metadata["diagnostic"]["status"], "unsupported");
        assert_eq!(metadata["diagnostic"]["complete"], false);
    }
}
impl Request {
    pub(super) fn parse(
        value: &Value,
        id: u32,
        x: f64,
        y: f64,
        scale: f64,
    ) -> Result<Self, String> {
        let object = value
            .as_object()
            .ok_or("Invalid worksheet diagnostic request")?;
        if object.len() != 2
            || value["schemaVersion"].as_u64() != Some(u64::from(SCHEMA))
            || id == 0
        {
            return Err("Unsupported worksheet diagnostic schema".into());
        }
        let target = value["target"]
            .as_object()
            .ok_or("Invalid worksheet diagnostic target")?;
        let kind = value["target"]["kind"]
            .as_str()
            .filter(|v| matches!(*v, "heading" | "trend-series"))
            .ok_or("Unknown worksheet diagnostic target")?;
        if target.len() != 3 {
            return Err("Invalid worksheet diagnostic target".into());
        }
        let coordinate = |name: &str| {
            value["target"][name]
                .as_f64()
                .filter(|v| v.is_finite())
                .ok_or_else(|| format!("Invalid worksheet diagnostic {name}"))
        };
        let sheet_point = [coordinate("x")?, coordinate("y")?];
        let local_point = [(sheet_point[0] - x) * scale, (sheet_point[1] - y) * scale];
        if !local_point.iter().all(|v| v.is_finite()) {
            return Err("Invalid worksheet diagnostic transform".into());
        }
        Ok(Self {
            id,
            kind: kind.to_owned(),
            sheet_point,
            local_point,
        })
    }
    fn metadata(&self, enabled: bool, status: &str) -> Value {
        json!({"schemaVersion":SCHEMA,"feature":"raster-diagnostics","enabled":enabled,
            "requestId":self.id,"scope":"selected-inputs","status":status,"complete":false,
            "fullSceneComplete":false,"overflow":false,
            "target":{"kind":self.kind,"x":self.sheet_point[0],"y":self.sheet_point[1],
                "localXBits":f64_bits(self.local_point[0]),"localYBits":f64_bits(self.local_point[1])}})
    }
    #[cfg(not(feature = "raster-diagnostics"))]
    pub(super) fn unsupported(self, metadata: &mut Value) {
        metadata["diagnostic"] = self.metadata(false, "unsupported");
    }
}
fn f64_bits(value: f64) -> String {
    format!("{:016x}", value.to_bits())
}
#[cfg(feature = "raster-diagnostics")]
pub(super) use enabled::Capture;

#[cfg(feature = "raster-diagnostics")]
mod enabled {
    use super::*;
    use gridcraft_engine::cmd::print::raster_diagnostic::{
        FaceRef, PathEl, RasterDiagnosticSink, RasterEvent, Stroke,
    };
    use sha2::{Digest, Sha256};
    use std::collections::{BTreeMap, BTreeSet};
    use std::io::{self, Write};
    use std::sync::{Arc, Mutex};
    struct Font {
        id: u32,
        bytes: Arc<dyn AsRef<[u8]> + Send + Sync>,
        metadata: Value,
    }
    #[derive(Default)]
    struct State {
        events: Vec<Value>,
        fonts: Vec<Font>,
        clips: Vec<(Vec<[f64; 4]>, [f64; 6])>,
        saved: Vec<usize>,
        suspended_clips: Option<Vec<(Vec<[f64; 4]>, [f64; 6])>>,
        layers: usize,
        used: usize,
        counts: BTreeMap<&'static str, u64>,
        omitted: BTreeMap<&'static str, u64>,
        overflow: bool,
        invalid: bool,
        finished: bool,
        pending_lines: BTreeSet<u64>,
        pending_text: BTreeSet<u64>,
        pending_runs: BTreeSet<(u64, usize)>,
        pending_bold: BTreeSet<(u64, usize, usize)>,
    }
    pub(in crate::sheets) struct Capture {
        request: Request,
        state: Mutex<State>,
    }
    fn f32_bits(value: f32) -> String {
        format!("{:08x}", value.to_bits())
    }
    fn f32s(values: &[f32]) -> Vec<String> {
        values.iter().copied().map(f32_bits).collect()
    }
    fn f64s(values: &[f64]) -> Vec<String> {
        values.iter().copied().map(f64_bits).collect()
    }
    fn points(values: &[[f32; 2]]) -> Vec<Vec<String>> {
        values.iter().map(|v| f32s(v)).collect()
    }
    fn path(values: &[PathEl]) -> Vec<Value> {
        values
            .iter()
            .map(|v| match v {
                PathEl::MoveTo(p) => json!(["M", f64_bits(p.x), f64_bits(p.y)]),
                PathEl::LineTo(p) => json!(["L", f64_bits(p.x), f64_bits(p.y)]),
                PathEl::QuadTo(a, b) => json!([
                    "Q",
                    f64_bits(a.x),
                    f64_bits(a.y),
                    f64_bits(b.x),
                    f64_bits(b.y)
                ]),
                PathEl::CurveTo(a, b, c) => json!([
                    "C",
                    f64_bits(a.x),
                    f64_bits(a.y),
                    f64_bits(b.x),
                    f64_bits(b.y),
                    f64_bits(c.x),
                    f64_bits(c.y)
                ]),
                PathEl::ClosePath => json!(["Z"]),
            })
            .collect()
    }
    fn stroke(v: &Stroke) -> Value {
        json!({"width":f64_bits(v.width),"miterLimit":f64_bits(v.miter_limit),"join":format!("{:?}",v.join),
            "startCap":format!("{:?}",v.start_cap),"endCap":format!("{:?}",v.end_cap),
            "dashOffset":f64_bits(v.dash_offset),"dashPattern":f64s(&v.dash_pattern)})
    }
    fn text_cost(text: &str) -> usize {
        text.len().saturating_mul(6)
    }
    fn font_cost(face: FaceRef) -> usize {
        1024usize
            .saturating_add(text_cost(&face.family))
            .saturating_add(text_cost(&face.style))
            .saturating_add(text_cost(&face.legacy_family))
            .saturating_add(face.coords.len().saturating_mul(80))
    }
    fn transform_bounds(r: [f64; 4], t: [f64; 6]) -> [f64; 4] {
        let mut b = [
            f64::INFINITY,
            f64::INFINITY,
            f64::NEG_INFINITY,
            f64::NEG_INFINITY,
        ];
        for [x, y] in [[r[0], r[1]], [r[2], r[1]], [r[2], r[3]], [r[0], r[3]]] {
            let px = t[0] * x + t[2] * y + t[4];
            let py = t[1] * x + t[3] * y + t[5];
            b[0] = b[0].min(px);
            b[1] = b[1].min(py);
            b[2] = b[2].max(px);
            b[3] = b[3].max(py);
        }
        b
    }
    fn intersects_pixel(b: [f64; 4], p: [f64; 2]) -> bool {
        b.iter().all(|v| v.is_finite())
            && p[0].floor() + 1.0 >= b[0]
            && p[0].floor() <= b[2]
            && p[1].floor() + 1.0 >= b[1]
            && p[1].floor() <= b[3]
    }
    impl State {
        fn count(&mut self, name: &'static str) {
            *self.counts.entry(name).or_default() += 1;
        }
        fn fail_overflow(&mut self) {
            self.overflow = true;
            self.events.clear();
            self.fonts.clear();
            self.clips.clear();
            self.suspended_clips = None;
            self.layers = 0;
            self.saved.clear();
            self.used = 0;
            self.pending_lines.clear();
            self.pending_text.clear();
            self.pending_runs.clear();
            self.pending_bold.clear();
        }
        fn admit(&mut self, estimate: usize) -> bool {
            if self.overflow {
                return false;
            }
            let suspended = self.suspended_clips.as_ref().map_or(0, |clips|
                clips.iter().fold(0usize, |sum, (rects, _)|
                    sum.saturating_add(rects.len().saturating_mul(256).saturating_add(256))));
            let context = self.clip_cost().saturating_add(suspended)
                .saturating_add(self.saved.len().saturating_mul(16));
            if estimate > LIMIT.saturating_sub(self.used).saturating_sub(context) {
                self.fail_overflow();
                return false;
            }
            true
        }
        fn retain(&mut self, value: Value) {
            match serde_json::to_vec(&value) {
                Ok(bytes) if self.admit(bytes.len().saturating_add(1)) => {
                    self.used += bytes.len() + 1;
                    self.events.push(value);
                }
                _ => self.fail_overflow(),
            }
        }
        fn clip_cost(&self) -> usize {
            self.clips.iter().fold(0usize, |sum, (rects, _)|
                sum.saturating_add(rects.len().saturating_mul(256).saturating_add(256)))
        }
        fn clip_json(&self) -> Vec<Value> {
            self.clips
                .iter()
                .enumerate()
                .map(|(i, (rects, t))| {
                    if rects.len() == 1 { json!({"depth":i+1,"rect":f64s(&rects[0]),"transform":f64s(t)}) }
                    else { json!({"depth":i+1,"rects":rects.iter().map(|r| f64s(r)).collect::<Vec<_>>(),"transform":f64s(t)}) }
                })
                .collect()
        }
        fn omit(&mut self, kind: &'static str, bounds: Option<[f64; 4]>, point: [f64; 2]) {
            *self.omitted.entry(kind).or_default() += 1;
            self.count("omitted");
            match bounds {
                Some(b) if b.iter().all(|v| v.is_finite()) => {
                    if intersects_pixel(b, point) {
                        self.count("potentiallyInfluencingOmissions");
                    }
                }
                _ => self.count("unknownInfluenceOmissions"),
            }
        }
    }
    struct LimitWriter {
        remaining: usize,
    }
    impl Write for LimitWriter {
        fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
            if bytes.len() > self.remaining {
                return Err(io::Error::other(
                    "Diagnostic metadata exceeds worksheet frame",
                ));
            }
            self.remaining -= bytes.len();
            Ok(bytes.len())
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    impl Capture {
        pub(in crate::sheets) fn new(request: Request) -> Arc<Self> {
            Arc::new(Self {
                request,
                state: Mutex::new(State::default()),
            })
        }
        pub(in crate::sheets) fn finish(&self, metadata: &mut Value) {
            let mut state = self
                .state
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            let selected = state
                .counts
                .get(if self.request.kind == "heading" {
                    "selectedTextDraws"
                } else {
                    "selectedLines"
                })
                .copied()
                .unwrap_or(0);
            let complete = !state.overflow
                && !state.invalid
                && state.finished
                && selected > 0
                && state.pending_lines.is_empty()
                && state.pending_text.is_empty()
                && state.pending_runs.is_empty()
                && state.pending_bold.is_empty();
            let status = if state.overflow {
                "ineligible-overflow"
            } else if selected == 0 {
                "ineligible-no-match"
            } else if !complete {
                "ineligible-incomplete"
            } else {
                "captured"
            };
            let mut diagnostic = self.request.metadata(true, status);
            diagnostic["complete"] = json!(complete);
            diagnostic["overflow"] = json!(state.overflow);
            diagnostic["counts"] = json!(state.counts);
            diagnostic["countsComplete"] = json!(!state.overflow);
            diagnostic["omittedKinds"] = json!(state.omitted);
            diagnostic["pending"] = json!({"lines":state.pending_lines.len(),"textDraws":state.pending_text.len(),"glyphRuns":state.pending_runs.len(),"boldPaths":state.pending_bold.len()});
            diagnostic["architecture"] = json!(std::env::consts::ARCH);
            diagnostic["operatingSystem"] = json!(std::env::consts::OS);
            diagnostic["replayEligibility"] = json!(
                "selected-inputs-only; exact font bytes and pixel equivalence still required"
            );
            if !state.overflow {
                // Painting is finished. Hash held bytes without resolving or reading a font again.
                let fonts = std::mem::take(&mut state.fonts)
                    .into_iter()
                    .map(|mut font| {
                        let bytes = font.bytes.as_ref().as_ref();
                        font.metadata["sha256"] = json!(
                            Sha256::digest(bytes)
                                .iter()
                                .map(|byte| format!("{byte:02x}"))
                                .collect::<String>()
                        );
                        font.metadata["bytes"] = json!(bytes.len());
                        font.metadata
                    })
                    .collect::<Vec<_>>();
                diagnostic["fonts"] = json!(fonts);
                diagnostic["events"] = Value::Array(std::mem::take(&mut state.events));
            }
            metadata["diagnostic"] = diagnostic;
            if serde_json::to_writer(LimitWriter { remaining: LIMIT }, &metadata).is_err() {
                let mut fallback = self.request.metadata(true, "ineligible-overflow");
                fallback["overflow"] = json!(true);
                fallback["counts"] = json!(state.counts);
                fallback["countsComplete"] = json!(false);
                fallback["omittedKinds"] = json!(state.omitted);
                metadata["diagnostic"] = fallback;
            }
        }
    }

    impl RasterDiagnosticSink for Capture {
        fn select_text(&self, text: &str) -> bool {
            self.request.kind == "heading"
                && text == "Measurements — dense sheet, charts, wrapping and merged cells"
        }
        fn select_line(&self, points: &[[f32; 2]], width: f32, color: [u8; 3]) -> bool {
            if self.request.kind != "trend-series"
                || color != [79, 129, 189]
                || points.is_empty()
                || !width.is_finite()
            {
                return false;
            }
            let mut b = [
                f64::INFINITY,
                f64::INFINITY,
                f64::NEG_INFINITY,
                f64::NEG_INFINITY,
            ];
            for &[x, y] in points {
                if !x.is_finite() || !y.is_finite() {
                    return false;
                }
                b[0] = b[0].min(x as f64);
                b[1] = b[1].min(y as f64);
                b[2] = b[2].max(x as f64);
                b[3] = b[3].max(y as f64);
            }
            let edge = f64::from(width.abs());
            intersects_pixel(
                [b[0] - edge, b[1] - edge, b[2] + edge, b[3] + edge],
                self.request.local_point,
            )
        }
        fn event(&self, event: RasterEvent<'_>) {
            let mut state = self
                .state
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            state.count("callbacks");
            if let RasterEvent::Finish { error } = &event {
                state.finished = true;
                state.invalid |=
                    error.is_some() || !state.clips.is_empty() || !state.saved.is_empty()
                        || state.suspended_clips.is_some() || state.layers != 0;
            }
            if state.overflow {
                return;
            }
            let context = state.clip_cost();
            let estimate = match &event {
                RasterEvent::TextStart { text, .. } => 1024usize
                    .saturating_add(text_cost(text))
                    .saturating_add(context),
                RasterEvent::GlyphRun {
                    face,
                    glyphs,
                    normalized_coords,
                    ..
                } => 2048usize
                    .saturating_add(font_cost(*face))
                    .saturating_add(glyphs.len().saturating_mul(128))
                    .saturating_add(normalized_coords.len().saturating_mul(8)),
                RasterEvent::BoldPath { path, stroke, .. } => 2048usize
                    .saturating_add(path.len().saturating_mul(160))
                    .saturating_add(
                        stroke
                            .map(|s| s.dash_pattern.len().saturating_mul(24))
                            .unwrap_or(0),
                    )
                    .saturating_add(context),
                RasterEvent::Stroke { path, stroke, .. } => 2048usize
                    .saturating_add(path.len().saturating_mul(160))
                    .saturating_add(stroke.dash_pattern.len().saturating_mul(24))
                    .saturating_add(context),
                RasterEvent::LinePrimitive {
                    points,
                    mapped,
                    computed_dash,
                    ..
                } => 2048usize
                    .saturating_add(points.len().saturating_mul(32))
                    .saturating_add(mapped.len().saturating_mul(32))
                    .saturating_add(computed_dash.len().saturating_mul(16))
                    .saturating_add(context),
                RasterEvent::LayerStart { rects, .. } => 1024usize
                    .saturating_add(rects.map_or(0, |r| r.len()).saturating_mul(256)).saturating_add(context),
                RasterEvent::ClipRects { rects, .. } => 1024usize
                    .saturating_add(rects.len().saturating_mul(256)).saturating_add(context),
                RasterEvent::Start { level, .. } => 512usize.saturating_add(text_cost(level)),
                RasterEvent::Finish { error } => {
                    256usize.saturating_add(error.map(text_cost).unwrap_or(0))
                }
                _ => 1024usize.saturating_add(context),
            };
            // Bound retained input before allocating JSON arrays or copying borrowed paths.
            if !state.admit(estimate) {
                return;
            }
            let value = match event {
                RasterEvent::Start {
                    width,
                    height,
                    view,
                    level,
                } => {
                    json!({"kind":"start","width":width,"height":height,"view":f64s(&view),"level":level,"initialBackdrop":[255,255,255,255]})
                }
                RasterEvent::Save { depth } => {
                    if depth != state.clips.len() {
                        state.invalid = true;
                    }
                    state.saved.push(depth);
                    return;
                }
                RasterEvent::Restore { from, to, finish } => {
                    if from != state.clips.len() || to > from {
                        state.invalid = true;
                    }
                    if finish {
                        if to != 0 {
                            state.invalid = true;
                        }
                        state.saved.clear();
                    } else if state.saved.pop() != Some(to) {
                        state.invalid = true;
                    }
                    state.clips.truncate(to);
                    return;
                }
                RasterEvent::Clip {
                    rect,
                    transform,
                    depth,
                } => {
                    if depth != state.clips.len() + 1 {
                        state.invalid = true;
                    }
                    state.clips.push((vec![rect], transform));
                    return;
                }
                RasterEvent::ClipRects { rects, transform, depth } => {
                    if depth != state.clips.len() + 1 { state.invalid = true; }
                    state.clips.push((rects.to_vec(), transform));
                    return;
                }
                RasterEvent::SemanticClips { suspend } => {
                    if suspend {
                        if state.suspended_clips.is_some() || state.layers != 0 { state.invalid = true; }
                        state.suspended_clips = Some(std::mem::take(&mut state.clips));
                    } else {
                        if !state.clips.is_empty() || state.layers != 0 { state.invalid = true; }
                        match state.suspended_clips.take() {
                            Some(clips) => state.clips = clips,
                            None => state.invalid = true,
                        }
                    }
                    return;
                }
                RasterEvent::LayerStart { rects, transform, plus } => {
                    if !state.clips.is_empty() || state.layers >= 3 || plus && rects.is_some() {
                        state.invalid = true;
                    }
                    state.layers += 1;
                    json!({"kind":"layer-start","rects":rects.map(|rs| rs.iter().map(|r| f64s(r)).collect::<Vec<_>>()),
                        "transform":f64s(&transform),"plus":plus,"clips":state.clip_json()})
                }
                RasterEvent::LayerEnd => {
                    if state.layers == 0 || !state.clips.is_empty() { state.invalid = true; }
                    state.layers = state.layers.saturating_sub(1);
                    json!({"kind":"layer-end","clips":state.clip_json()})
                }
                RasterEvent::FillRect {
                    draw,
                    rect,
                    transform,
                    color,
                } => {
                    let b = transform_bounds(rect, transform);
                    if !intersects_pixel(b, self.request.local_point) {
                        state.omit("fill-rectangle", Some(b), self.request.local_point);
                        return;
                    }
                    json!({"kind":"fill-rectangle","draw":draw,"rect":f64s(&rect),"transform":f64s(&transform),"color":color,"clips":state.clip_json()})
                }
                RasterEvent::TextStart {
                    draw,
                    text,
                    origin,
                    input_size,
                    size,
                    scale,
                    base,
                    color,
                } => {
                    state.count("selectedTextDraws");
                    if !state.pending_text.insert(draw) {
                        state.invalid = true;
                    }
                    json!({"kind":"text","draw":draw,"text":text,"origin":f32s(&origin),"inputSize":f32_bits(input_size),
                        "size":f32_bits(size),"scale":f64_bits(scale),"base":f64s(&base),"color":color,"clips":state.clip_json()})
                }
                RasterEvent::GlyphRun {
                    draw,
                    run,
                    face,
                    glyphs,
                    size,
                    normalized_coords,
                    base,
                    skew,
                    color,
                    bold,
                    italic,
                } => {
                    state.count("glyphRuns");
                    state.pending_text.remove(&draw);
                    if !state.pending_runs.insert((draw, run)) {
                        state.invalid = true;
                    }
                    if bold {
                        state
                            .pending_bold
                            .extend((0..glyphs.len()).map(|glyph| (draw, run, glyph)));
                    }
                    if !state.fonts.iter().any(|font| font.id == face.id()) {
                        let font = json!({"id":face.id(),"index":face.index(),"family":face.family,"style":face.style,"legacyFamily":face.legacy_family,
                            "weight":f32_bits(face.weight),"italic":face.italic,"upem":f64_bits(face.upem),"ascent":f64_bits(face.ascent),"descent":f64_bits(face.descent),
                            "userAxes":face.coords.iter().map(|(tag,v)|json!({"tag":tag,"value":f32_bits(*v)})).collect::<Vec<_>>()});
                        let bytes = serde_json::to_vec(&font).map(|v| v.len()).unwrap_or(LIMIT);
                        state.used = state.used.saturating_add(bytes).saturating_add(128);
                        state.fonts.push(Font {
                            id: face.id(),
                            bytes: face.shared_data(),
                            metadata: font,
                        });
                    }
                    json!({"kind":"glyph-run","draw":draw,"run":run,"fontId":face.id(),"glyphs":glyphs.iter()
                        .map(|g|json!({"id":g.id,"x":f32_bits(g.x),"y":f32_bits(g.y)})).collect::<Vec<_>>(),
                        "size":f32_bits(size),"normalizedCoords":normalized_coords,"base":f64s(&base),"skew":f64s(&skew),"color":color,
                        "syntheticBold":bold,"syntheticItalic":italic,"hint":false,"atlasCache":false})
                }
                RasterEvent::GlyphResult { draw, run, success } => {
                    state.count("glyphResults");
                    if !state.pending_runs.remove(&(draw, run)) || !success {
                        state.invalid = true;
                    }
                    json!({"kind":"glyph-result","draw":draw,"run":run,"success":success})
                }
                RasterEvent::BoldPath {
                    draw,
                    run,
                    glyph,
                    path: elements,
                    transform,
                    stroke: style,
                    empty,
                } => {
                    state.count("boldPaths");
                    if state.pending_runs.contains(&(draw, run)) {
                        state.invalid = true;
                    }
                    if !state.pending_bold.remove(&(draw, run, glyph))
                        || empty != elements.is_empty()
                        || empty && (transform.is_some() || style.is_some())
                        || !empty && (transform.is_none() || style.is_none())
                    {
                        state.invalid = true;
                    }
                    json!({"kind":"bold-path","draw":draw,"run":run,"glyph":glyph,"path":path(elements),
                        "transform":transform.map(|t|f64s(&t)),"stroke":style.map(stroke),"empty":empty,"clips":state.clip_json()})
                }
                RasterEvent::LinePrimitive {
                    draw,
                    object,
                    primitive,
                    points: raw,
                    mapped,
                    xf,
                    color,
                    width,
                    dash,
                    computed_width,
                    computed_dash,
                    computed_color,
                } => {
                    state.count("selectedLines");
                    if !state.pending_lines.insert(draw) {
                        state.invalid = true;
                    }
                    json!({"kind":"line-primitive","draw":draw,"object":object,"primitive":primitive,"series":Value::Null,
                        "points":points(raw),"mapped":points(mapped),"xf":f32s(&xf),"color":color,"width":f32_bits(width),"dash":dash,
                        "computedWidth":f32_bits(computed_width),"computedDash":f32s(computed_dash),"computedColor":computed_color,"clips":state.clip_json()})
                }
                RasterEvent::Stroke {
                    draw,
                    path: elements,
                    transform,
                    stroke: style,
                    color,
                } => {
                    state.count("selectedStrokes");
                    if !state.pending_lines.remove(&draw) {
                        state.invalid = true;
                    }
                    json!({"kind":"stroke","draw":draw,"path":path(elements),"transform":f64s(&transform),"stroke":stroke(style),"color":color,"clips":state.clip_json()})
                }
                RasterEvent::Omitted { kind, bounds, .. } => {
                    state.omit(kind, bounds, self.request.local_point);
                    return;
                }
                RasterEvent::Finish { error } => json!({"kind":"finish","error":error}),
            };
            state.retain(value);
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;
        const IDENTITY: [f64; 6] = [1.0, 0.0, 0.0, 1.0, 0.0, 0.0];
        fn capture() -> Arc<Capture> {
            let request = Request::parse(
                &json!({"schemaVersion":1,"target":{"kind":"trend-series","x":1578,"y":782}}),
                7,
                1024.0,
                512.0,
                1.0,
            )
            .unwrap();
            let capture = Capture::new(request);
            capture.event(RasterEvent::Start {
                width: 1080,
                height: 720,
                view: IDENTITY,
                level: "test",
            });
            capture
        }
        fn line(capture: &Capture) {
            capture.event(RasterEvent::LinePrimitive {
                draw: 9,
                object: Some(1),
                primitive: 3,
                points: &[[1.0, 2.0], [3.0, 4.0]],
                mapped: &[[550.0, 260.0], [560.0, 280.0]],
                xf: [549.0, 258.0, 1.0],
                color: [79, 129, 189, 255],
                width: 1.5,
                dash: false,
                computed_width: 1.5,
                computed_dash: &[],
                computed_color: [79, 129, 189],
            });
        }
        fn submitted(capture: &Capture) {
            let path = [
                PathEl::MoveTo((550.0, 260.0).into()),
                PathEl::LineTo((560.0, 280.0).into()),
            ];
            capture.event(RasterEvent::Stroke {
                draw: 9,
                path: &path,
                transform: IDENTITY,
                stroke: &Stroke::new(1.5),
                color: [79, 129, 189],
            });
        }
        fn finish(capture: &Capture) -> Value {
            capture.event(RasterEvent::Finish { error: None });
            let mut metadata = json!({"width":1080,"rasterRegions":[]});
            capture.finish(&mut metadata);
            metadata
        }
        #[test]
        fn selected_line_without_submitted_stroke_is_incomplete() {
            let capture = capture();
            line(&capture);
            let metadata = finish(&capture);
            assert_eq!(metadata["diagnostic"]["status"], "ineligible-incomplete");
            assert_eq!(metadata["diagnostic"]["pending"]["lines"], 1);
            assert_eq!(metadata["width"], 1080);
        }
        #[test]
        fn submitted_line_preserves_bits_and_clip_context() {
            let capture = capture();
            capture.event(RasterEvent::Save { depth: 0 });
            capture.event(RasterEvent::Clip {
                rect: [0.0, 0.0, 1080.0, 720.0],
                transform: IDENTITY,
                depth: 1,
            });
            line(&capture);
            submitted(&capture);
            capture.event(RasterEvent::Restore {
                from: 1,
                to: 0,
                finish: false,
            });
            capture.event(RasterEvent::Restore {
                from: 0,
                to: 0,
                finish: true,
            });
            let metadata = finish(&capture);
            assert_eq!(metadata["diagnostic"]["status"], "captured");
            assert_eq!(metadata["diagnostic"]["fullSceneComplete"], false);
            let events = metadata["diagnostic"]["events"].as_array().unwrap();
            let actual = events.iter().find(|v| v["kind"] == "stroke").unwrap();
            assert_eq!(actual["clips"][0]["rect"][2], f64_bits(1080.0));
            assert_eq!(actual["path"][1][1], f64_bits(560.0));
            assert_eq!(actual["stroke"]["width"], f64_bits(1.5));
        }
        #[test]
        fn semantic_union_clip_capture_serializes_empty_single_and_disconnected_exactly() {
            let cases: Value = serde_json::from_str(include_str!("../tests/fixtures/semantic_union_clips.json")).unwrap();
            for case in cases.as_array().unwrap() {
                let rectangles: Vec<[f64; 4]> = case["rects"].as_array().unwrap().iter().map(|value| {
                    let values = value.as_array().unwrap();
                    assert_eq!(values.len(), 4);
                    std::array::from_fn(|i| f64::from_bits(u64::from_str_radix(values[i].as_str().unwrap(), 16).unwrap()))
                }).collect();
                let capture = capture();
                capture.event(RasterEvent::Save { depth: 0 });
                capture.event(RasterEvent::ClipRects { rects: &rectangles, transform: IDENTITY, depth: 1 });
                line(&capture); submitted(&capture);
                capture.event(RasterEvent::Restore { from: 1, to: 0, finish: false });
                capture.event(RasterEvent::Restore { from: 0, to: 0, finish: true });
                let bytes = serde_json::to_vec(&finish(&capture)).unwrap();
                let metadata: Value = serde_json::from_slice(&bytes).unwrap();
                let diagnostic = &metadata["diagnostic"];
                assert_eq!(diagnostic["status"], "captured", "{}", case["name"]);
                assert_eq!(diagnostic["complete"], true);
                assert_eq!(diagnostic["countsComplete"], true);
                assert_eq!(diagnostic["overflow"], false);
                for key in ["lines", "textDraws", "glyphRuns", "boldPaths"] { assert_eq!(diagnostic["pending"][key], 0); }
                let events = diagnostic["events"].as_array().unwrap();
                for kind in ["line-primitive", "stroke"] {
                    let event = events.iter().find(|event| event["kind"] == kind).unwrap();
                    let clips = event["clips"].as_array().unwrap();
                    assert_eq!(clips.len(), 1, "An empty union remains one clip, not absence of clipping");
                    let clip = &clips[0];
                    assert_eq!(clip["depth"], 1);
                    assert_eq!(clip["transform"], json!(f64s(&IDENTITY)));
                    if rectangles.len() == 1 {
                        assert_eq!(clip["rect"], case["rects"][0]);
                        assert!(clip.get("rects").is_none());
                    } else {
                        assert_eq!(clip["rects"], case["rects"]);
                        assert!(clip.get("rect").is_none());
                    }
                }
            }
        }
        #[test]
        fn oversized_borrowed_path_is_rejected_before_retention() {
            let capture = capture();
            line(&capture);
            let path = vec![PathEl::MoveTo((1.0, 1.0).into()); LIMIT / 160 + 1];
            capture.event(RasterEvent::Stroke {
                draw: 9,
                path: &path,
                transform: IDENTITY,
                stroke: &Stroke::new(1.0),
                color: [79, 129, 189],
            });
            let metadata = finish(&capture);
            assert_eq!(metadata["diagnostic"]["status"], "ineligible-overflow");
            assert!(metadata["diagnostic"].get("events").is_none());
            assert_eq!(metadata["diagnostic"]["countsComplete"], false);
            assert!(serde_json::to_vec(&metadata).unwrap().len() < LIMIT);
        }
        #[test]
        fn unrelated_draws_are_counted_without_retaining_their_geometry() {
            let capture = capture();
            for draw in 0..10_000 {
                capture.event(RasterEvent::FillRect {
                    draw,
                    rect: [0.0, 0.0, 10.0, 10.0],
                    transform: IDENTITY,
                    color: [255; 3],
                });
            }
            line(&capture);
            submitted(&capture);
            let metadata = finish(&capture);
            assert_eq!(metadata["diagnostic"]["status"], "captured");
            assert_eq!(metadata["diagnostic"]["counts"]["omitted"], 10_000);
            assert_eq!(
                metadata["diagnostic"]["events"].as_array().unwrap().len(),
                4
            );
        }
        #[test]
        fn missing_bold_outcome_cannot_be_complete() {
            let capture = capture();
            line(&capture);
            submitted(&capture);
            capture.state.lock().unwrap().pending_bold.insert((9, 0, 2));
            let metadata = finish(&capture);
            assert_eq!(metadata["diagnostic"]["status"], "ineligible-incomplete");
            assert_eq!(metadata["diagnostic"]["pending"]["boldPaths"], 1);
        }

        #[test]
        fn early_bold_outcome_stays_incomplete_after_later_successful_fill() {
            use gridcraft_engine::cmd::print::raster_diagnostic::Glyph;
            let request = Request::parse(
                &json!({"schemaVersion":1,"target":{"kind":"heading","x":579,"y":43}}),
                7,
                512.0,
                0.0,
                1.0,
            )
            .unwrap();
            let capture = Capture::new(request);
            let face = wordcraft_fonts::word::resolve("Arial", false, false).face;
            capture.event(RasterEvent::Start {
                width: 1080,
                height: 720,
                view: IDENTITY,
                level: "test",
            });
            capture.event(RasterEvent::TextStart {
                draw: 9,
                text: "Measurements \u{2014} dense sheet, charts, wrapping and merged cells",
                origin: [2.0, 43.0],
                input_size: 10.0,
                size: 10.0,
                scale: 1.0,
                base: IDENTITY,
                color: [0; 3],
            });
            capture.event(RasterEvent::GlyphRun {
                draw: 9,
                run: 0,
                face,
                glyphs: &[Glyph {
                    id: 0,
                    x: 0.0,
                    y: 0.0,
                }],
                size: 10.0,
                normalized_coords: &[],
                base: IDENTITY,
                skew: IDENTITY,
                color: [0; 3],
                bold: true,
                italic: false,
            });
            capture.event(RasterEvent::BoldPath {
                draw: 9,
                run: 0,
                glyph: 0,
                path: &[],
                transform: None,
                stroke: None,
                empty: true,
            });
            capture.event(RasterEvent::GlyphResult {
                draw: 9,
                run: 0,
                success: true,
            });
            let metadata = finish(&capture);
            assert_eq!(metadata["diagnostic"]["pending"]["glyphRuns"], 0);
            assert_eq!(metadata["diagnostic"]["pending"]["boldPaths"], 0);
            assert_eq!(metadata["diagnostic"]["status"], "ineligible-incomplete");
            assert_eq!(
                metadata["diagnostic"]["fonts"][0]["sha256"],
                Sha256::digest(face.data())
                    .iter()
                    .map(|byte| format!("{byte:02x}"))
                    .collect::<String>()
            );
            assert_eq!(
                metadata["diagnostic"]["fonts"][0]["bytes"],
                face.data().len()
            );
        }
        #[test]
        fn total_metadata_overflow_preserves_base_and_reports_ineligibility() {
            let capture = capture();
            line(&capture);
            submitted(&capture);
            capture.event(RasterEvent::Finish { error: None });
            let mut metadata = json!({"width":1080,"padding":"x".repeat(LIMIT-2048)});
            capture
                .state
                .lock()
                .unwrap()
                .events
                .push(json!({"kind":"test-context","data":"x".repeat(4096)}));
            capture.finish(&mut metadata);
            assert_eq!(metadata["width"], 1080);
            assert_eq!(metadata["padding"].as_str().unwrap().len(), LIMIT - 2048);
            assert_eq!(metadata["diagnostic"]["status"], "ineligible-overflow");
            assert!(serde_json::to_vec(&metadata).unwrap().len() <= LIMIT);
        }
        #[test]
        fn float32_wire_is_bit_exact() {
            for value in [
                -0.0f32,
                0.0,
                579.35491943359375,
                67.354888916015625,
                f32::from_bits(1),
            ] {
                let wire = f32_bits(value);
                assert_eq!(wire.len(), 8);
                assert_eq!(u32::from_str_radix(&wire, 16).unwrap(), value.to_bits());
            }
        }

        #[test]
        fn fractional_edge_intersects_target_pixel_without_containing_top_left() {
            assert!(intersects_pixel(
                [554.5, 270.5, 554.75, 270.75],
                [554.0, 270.0]
            ));
            let capture = capture();
            capture.event(RasterEvent::Omitted {
                draw: 1,
                kind: "fractional-edge",
                bounds: Some([554.5, 270.5, 554.75, 270.75]),
            });
            line(&capture);
            submitted(&capture);
            let metadata = finish(&capture);
            assert_eq!(
                metadata["diagnostic"]["counts"]["potentiallyInfluencingOmissions"],
                1
            );
            assert_eq!(metadata["diagnostic"]["fullSceneComplete"], false);
        }

        #[test]
        fn implicit_finish_cleanup_is_distinct_from_saved_restore() {
            let capture = capture();
            capture.event(RasterEvent::Save { depth: 0 });
            capture.event(RasterEvent::Clip {
                rect: [0.0, 0.0, 1080.0, 720.0],
                transform: IDENTITY,
                depth: 1,
            });
            line(&capture);
            submitted(&capture);
            capture.event(RasterEvent::Restore {
                from: 1,
                to: 0,
                finish: true,
            });
            let metadata = finish(&capture);
            assert_eq!(metadata["diagnostic"]["status"], "captured");
        }
        #[test]
        fn suspended_clip_retention_counts_toward_diagnostic_limit_and_clears_on_overflow() {
            let capture=capture();
            capture.event(RasterEvent::ClipRects { rects:&[[0.25,0.5,1080.0,720.0]],transform:IDENTITY,depth:1 });
            capture.event(RasterEvent::SemanticClips { suspend:true });
            capture.event(RasterEvent::LayerStart { rects:None,transform:IDENTITY,plus:false });
            let mut state=capture.state.lock().unwrap();
            assert!(state.clips.is_empty());assert!(state.suspended_clips.is_some());assert_eq!(state.layers,1);
            // Exactly the retained one-rectangle context remains available. One extra
            // byte must fail even though the temporarily active clip context is empty.
            state.used=LIMIT-512;
            assert!(!state.admit(1));assert!(state.overflow);assert!(state.suspended_clips.is_none());
            assert_eq!(state.layers,0);assert!(state.clips.is_empty());assert!(state.events.is_empty());
            assert!(state.fonts.is_empty());assert_eq!(state.used,0);
        }
        #[test]
        fn semantic_layer_capture_serializes_real_layers_and_restores_saved_clip() {
            let capture=capture();
            capture.event(RasterEvent::Save { depth:0 });
            capture.event(RasterEvent::Clip { rect:[500.25,200.5,600.75,300.5],transform:IDENTITY,depth:1 });
            capture.event(RasterEvent::SemanticClips { suspend:true });
            capture.event(RasterEvent::LayerStart { rects:None,transform:IDENTITY,plus:false });
            capture.event(RasterEvent::LayerStart { rects:None,transform:IDENTITY,plus:true });
            let rects=[[500.25,200.5,554.5,300.5]];
            capture.event(RasterEvent::LayerStart { rects:Some(&rects),transform:IDENTITY,plus:false });
            line(&capture);submitted(&capture);
            for _ in 0..3 { capture.event(RasterEvent::LayerEnd); }
            capture.event(RasterEvent::SemanticClips { suspend:false });
            capture.event(RasterEvent::Restore { from:1,to:0,finish:false });
            let metadata=finish(&capture);
            let bytes=serde_json::to_vec(&metadata).unwrap();
            let parsed:Value=serde_json::from_slice(&bytes).unwrap();
            assert_eq!(parsed["diagnostic"]["status"],"captured");
            let events=parsed["diagnostic"]["events"].as_array().unwrap();
            let starts:Vec<_>=events.iter().filter(|e|e["kind"]=="layer-start").collect();
            assert_eq!(starts.len(),3);assert_eq!(starts[1]["plus"],true);assert!(starts[1]["rects"].is_null());
            assert_eq!(starts[2]["rects"],json!([f64s(&rects[0])]));
            assert!(starts.iter().all(|e|e["clips"]==json!([])));
            assert_eq!(events.iter().filter(|e|e["kind"]=="layer-end").count(),3);
        }
    }
}
