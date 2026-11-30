#![cfg(feature = "raster-diagnostics")]

use gridcraft_pdf::raster_diagnostic::{
    Affine, BezPath, Cap, Glyph, Join, PathEl, RasterDiagnosticSink, RasterEvent, Rect, ReplayFont,
    ReplayOp, Stroke, replay,
};
use gridcraft_pdf::{Font, PdfDoc, Point, RasterImage};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, BTreeSet};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

type Checked<T> = Result<T, String>;
const JSON_LIMIT: usize = 512 * 1024;
// Public Android font admission: native/render/office-fonts/src/lib.rs MAX_FILE.
// This does not describe the separate WordCraft user-import limit.
const FONT_LIMIT: usize = 32 * 1024 * 1024;
const PNG_LIMIT: usize = 16 * 1024 * 1024;
const IDENTITY: [f64; 6] = [1.0, 0.0, 0.0, 1.0, 0.0, 0.0];
const TRANSFORMED_EXTENT: f64 = 1e12;

fn require(ok: bool, message: &str) -> Checked<()> {
    if ok { Ok(()) } else { Err(message.to_owned()) }
}
fn array(v: &Value) -> Checked<&Vec<Value>> {
    v.as_array().ok_or_else(|| "Expected array".into())
}
fn text(v: &Value) -> Checked<&str> {
    v.as_str().ok_or_else(|| "Expected string".into())
}
fn integer(v: &Value) -> Checked<u64> {
    v.as_u64().ok_or_else(|| "Expected unsigned integer".into())
}
fn count(v: &Value) -> Checked<usize> {
    usize::try_from(integer(v)?).map_err(|_| "Integer exceeds host range".into())
}
fn uint32(v: &Value) -> Checked<u32> {
    u32::try_from(integer(v)?).map_err(|_| "Integer exceeds u32".into())
}
fn flag(v: &Value) -> Checked<bool> {
    v.as_bool().ok_or_else(|| "Expected Boolean".into())
}
fn number(v: &Value) -> Checked<f64> {
    v.as_f64()
        .filter(|n| n.is_finite())
        .ok_or_else(|| "Expected finite number".into())
}
fn bits32(v: &Value) -> Checked<f32> {
    let s = text(v)?;
    require(
        s.len() == 8
            && s.bytes()
                .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c)),
        "Noncanonical f32 bits",
    )?;
    let result = f32::from_bits(u32::from_str_radix(s, 16).map_err(|_| "Invalid f32 bits")?);
    require(
        result.is_finite() && format!("{:08x}", result.to_bits()) == s,
        "Invalid f32 round trip",
    )?;
    Ok(result)
}
fn bits64(v: &Value) -> Checked<f64> {
    let s = text(v)?;
    require(
        s.len() == 16
            && s.bytes()
                .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c)),
        "Noncanonical f64 bits",
    )?;
    let result = f64::from_bits(u64::from_str_radix(s, 16).map_err(|_| "Invalid f64 bits")?);
    require(
        result.is_finite() && format!("{:016x}", result.to_bits()) == s,
        "Invalid f64 round trip",
    )?;
    Ok(result)
}
fn floats64<const N: usize>(v: &Value) -> Checked<[f64; N]> {
    let values = array(v)?;
    require(values.len() == N, "Wrong f64 vector length")?;
    let mut result = [0.0; N];
    for (out, value) in result.iter_mut().zip(values) {
        *out = bits64(value)?;
    }
    Ok(result)
}
fn floats32<const N: usize>(v: &Value) -> Checked<[f32; N]> {
    let values = array(v)?;
    require(values.len() == N, "Wrong f32 vector length")?;
    let mut result = [0.0; N];
    for (out, value) in result.iter_mut().zip(values) {
        *out = bits32(value)?;
    }
    Ok(result)
}
fn color<const N: usize>(v: &Value) -> Checked<[u8; N]> {
    let values = array(v)?;
    require(values.len() == N, "Wrong color length")?;
    let mut result = [0; N];
    for (out, value) in result.iter_mut().zip(values) {
        *out = u8::try_from(integer(value)?).map_err(|_| "Color outside u8")?;
    }
    Ok(result)
}
fn normalized(v: &Value) -> Checked<Vec<i16>> {
    array(v)?
        .iter()
        .map(|v| {
            i16::try_from(v.as_i64().ok_or("Expected signed normalized coordinate")?)
                .map_err(|_| "Normalized coordinate outside i16".into())
        })
        .collect()
}
fn sha(v: &Value) -> Checked<&str> {
    let s = text(v)?;
    require(
        s.len() == 64
            && s.bytes()
                .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c)),
        "Noncanonical SHA256",
    )?;
    Ok(s)
}
fn digest(bytes: &[u8]) -> String {
    Sha256::digest(bytes)
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect::<String>()
}
#[cfg(unix)]
fn same_file(a: &std::fs::Metadata, b: &std::fs::Metadata) -> bool {
    use std::os::unix::fs::MetadataExt;
    a.is_file()
        && b.is_file()
        && a.dev() == b.dev()
        && a.ino() == b.ino()
        && a.len() == b.len()
        && a.mtime() == b.mtime()
        && a.mtime_nsec() == b.mtime_nsec()
        && a.ctime() == b.ctime()
        && a.ctime_nsec() == b.ctime_nsec()
}
#[cfg(not(unix))]
fn same_file(_: &std::fs::Metadata, _: &std::fs::Metadata) -> bool {
    false
}
fn bound_bytes(path: &Path, expected: &str, limit: usize) -> Checked<Vec<u8>> {
    sha(&json!(expected))?;
    let metadata =
        std::fs::symlink_metadata(path).map_err(|e| format!("{}: {e}", path.display()))?;
    require(
        metadata.file_type().is_file() && !metadata.file_type().is_symlink(),
        "Bound input is not a regular file",
    )?;
    require(
        metadata.len() <= limit as u64,
        "Bound input exceeds existing admission limit",
    )?;
    let canonical = path.canonicalize().map_err(|e| e.to_string())?;
    let mut file = std::fs::File::open(path).map_err(|e| format!("{}: {e}", path.display()))?;
    let opened = file.metadata().map_err(|e| e.to_string())?;
    require(
        same_file(&metadata, &opened),
        "Opened descriptor differs from admitted path (Unix identity required)",
    )?;
    let mut bytes = Vec::new();
    (&mut file)
        .take(limit as u64 + 1)
        .read_to_end(&mut bytes)
        .map_err(|e| e.to_string())?;
    let after = file.metadata().map_err(|e| e.to_string())?;
    let named = std::fs::symlink_metadata(path).map_err(|e| e.to_string())?;
    require(
        !named.file_type().is_symlink()
            && same_file(&opened, &after)
            && same_file(&opened, &named)
            && path.canonicalize().map_err(|e| e.to_string())? == canonical,
        "Bound file identity changed during read",
    )?;
    require(
        bytes.len() <= limit && digest(&bytes) == expected,
        "Bound input SHA256/size mismatch",
    )?;
    Ok(bytes)
}
fn resolve(base: &Path, v: &Value) -> Checked<PathBuf> {
    let p = PathBuf::from(text(v)?);
    Ok(if p.is_absolute() { p } else { base.join(p) })
}
fn axes(v: &Value) -> Checked<()> {
    let mut tags = BTreeSet::new();
    for axis in array(v)? {
        require(tags.insert(color::<4>(&axis["tag"])?), "Repeated font axis")?;
        bits32(&axis["value"])?;
    }
    Ok(())
}

struct BoundMeta {
    slot: usize,
    normalized: Vec<i16>,
}
#[derive(Default)]
struct BoundFonts {
    fonts: Vec<ReplayFont>,
    by_id: BTreeMap<u32, BoundMeta>,
}

fn bind_fonts(diagnostic: &Value, manifest: &Value, base: &Path) -> Checked<BoundFonts> {
    let mut bindings = BTreeMap::new();
    for entry in array(&manifest["fonts"])? {
        require(
            bindings.insert(uint32(&entry["fontId"])?, entry).is_none(),
            "Repeated font binding",
        )?;
    }
    let mut result = BoundFonts::default();
    for font in array(&diagnostic["fonts"])? {
        let id = uint32(&font["id"])?;
        require(!result.by_id.contains_key(&id), "Repeated captured face ID")?;
        let entry = bindings.remove(&id).ok_or("Replay font is unbound")?;
        let index = uint32(&font["index"])?;
        let length = count(&font["bytes"])?;
        require(
            length > 0 && length <= FONT_LIMIT,
            "Captured font exceeds admitted font size",
        )?;
        axes(&font["userAxes"])?;
        let coords = normalized(&entry["normalizedCoords"])?;
        require(
            entry["index"] == font["index"]
                && entry["bytes"] == font["bytes"]
                && entry["sha256"] == font["sha256"]
                && entry["userAxes"] == font["userAxes"],
            "Font binding metadata mismatch",
        )?;
        for key in ["family", "style", "legacyFamily"] {
            text(&font[key])?;
        }
        bits32(&font["weight"])?;
        flag(&font["italic"])?;
        require(
            bits64(&font["upem"])? > 0.0,
            "Invalid captured units per em",
        )?;
        bits64(&font["ascent"])?;
        bits64(&font["descent"])?;
        let bytes = bound_bytes(
            &resolve(base, &entry["path"])?,
            sha(&font["sha256"])?,
            FONT_LIMIT,
        )?;
        require(bytes.len() == length, "Captured font byte count mismatch")?;
        let slot = result.fonts.len();
        result.fonts.push(ReplayFont {
            bytes: Arc::new(bytes),
            index,
        });
        result.by_id.insert(
            id,
            BoundMeta {
                slot,
                normalized: coords,
            },
        );
    }
    require(bindings.is_empty(), "Unused font bindings are not admitted")?;
    Ok(result)
}

fn affine(v: &Value) -> Checked<Affine> {
    Ok(Affine::new(floats64(v)?))
}
fn rectangle(v: &Value) -> Checked<Rect> {
    let r = floats64::<4>(v)?;
    require(r[2] >= r[0] && r[3] >= r[1], "Reversed rectangle")?;
    Ok(Rect::new(r[0], r[1], r[2], r[3]))
}
fn cap(v: &Value) -> Checked<Cap> {
    match text(v)? {
        "Butt" => Ok(Cap::Butt),
        "Square" => Ok(Cap::Square),
        "Round" => Ok(Cap::Round),
        _ => Err("Unknown stroke cap".into()),
    }
}
fn stroke(v: &Value) -> Checked<Stroke> {
    let width = bits64(&v["width"])?;
    let miter = bits64(&v["miterLimit"])?;
    require(width >= 0.0 && miter >= 0.0, "Negative stroke extent")?;
    let mut s = Stroke::new(width);
    s.miter_limit = miter;
    s.start_cap = cap(&v["startCap"])?;
    s.end_cap = cap(&v["endCap"])?;
    s.join = match text(&v["join"])? {
        "Miter" => Join::Miter,
        "Bevel" => Join::Bevel,
        "Round" => Join::Round,
        _ => return Err("Unknown stroke join".into()),
    };
    s.dash_offset = bits64(&v["dashOffset"])?;
    let dashes: Vec<f64> = array(&v["dashPattern"])?
        .iter()
        .map(bits64)
        .collect::<Checked<_>>()?;
    require(
        dashes.iter().all(|v| *v >= 0.0) && (dashes.is_empty() || dashes.iter().any(|v| *v > 0.0)),
        "Invalid stroke dashes",
    )?;
    s.dash_pattern = dashes.into_iter().collect();
    Ok(s)
}
fn path(v: &Value) -> Checked<BezPath> {
    let mut result = BezPath::new();
    let mut has_point = false;
    for command in array(v)? {
        let command = array(command)?;
        let name = text(command.first().ok_or("Empty path command")?)?;
        let expected = match name {
            "M" | "L" => 3,
            "Q" => 5,
            "C" => 7,
            "Z" => 1,
            _ => return Err("Unknown path command".into()),
        };
        require(command.len() == expected, "Wrong path command length")?;
        require(name == "M" || has_point, "Path does not begin with MoveTo")?;
        let point =
            |i| -> Checked<(f64, f64)> { Ok((bits64(&command[i])?, bits64(&command[i + 1])?)) };
        match name {
            "M" => {
                result.move_to(point(1)?);
                has_point = true;
            }
            "L" => result.line_to(point(1)?),
            "Q" => result.quad_to(point(1)?, point(3)?),
            "C" => result.curve_to(point(1)?, point(3)?, point(5)?),
            "Z" => result.close_path(),
            _ => return Err("Unknown path command".into()),
        }
    }
    Ok(result)
}
fn transformed_point(t: Affine, x: f64, y: f64, pad: f64) -> Checked<()> {
    let a = t.as_coeffs();
    let px = a[0] * x + a[2] * y + a[4];
    let py = a[1] * x + a[3] * y + a[5];
    let dx = pad * (a[0].abs() + a[2].abs());
    let dy = pad * (a[1].abs() + a[3].abs());
    require(
        [px, py, dx, dy].iter().all(|v| v.is_finite())
            && px.abs() + dx <= TRANSFORMED_EXTENT
            && py.abs() + dy <= TRANSFORMED_EXTENT,
        "Replay geometry exceeds the native transformed extent",
    )
}
fn path_extent(p: &BezPath, t: Affine, s: &Stroke) -> Checked<()> {
    let pad = s.width * s.miter_limit.max(1.0);
    for element in p.elements() {
        match element {
            PathEl::MoveTo(p) | PathEl::LineTo(p) => transformed_point(t, p.x, p.y, pad)?,
            PathEl::QuadTo(a, b) => {
                transformed_point(t, a.x, a.y, pad)?;
                transformed_point(t, b.x, b.y, pad)?;
            }
            PathEl::CurveTo(a, b, c) => {
                transformed_point(t, a.x, a.y, pad)?;
                transformed_point(t, b.x, b.y, pad)?;
                transformed_point(t, c.x, c.y, pad)?;
            }
            PathEl::ClosePath => {}
        }
    }
    Ok(())
}

#[derive(Clone, PartialEq)]
struct Clip {
    rects: Vec<[u64; 4]>,
    transform: [u64; 6],
}
fn clips(v: &Value) -> Checked<Vec<Clip>> {
    let mut result = Vec::new();
    for (i, c) in array(v)?.iter().enumerate() {
        require(count(&c["depth"])? == i + 1, "Clip depth sequence mismatch")?;
        let rectangles = if c["rects"].is_null() { vec![rectangle(&c["rect"])?] }
            else { array(&c["rects"] )?.iter().map(rectangle).collect::<Checked<Vec<_>>>()? };
        let transform = affine(&c["transform"])?;
        require(
            transform.as_coeffs().map(f64::to_bits) == IDENTITY.map(f64::to_bits),
            "Worksheet clip view is not identity",
        )?;
        for r in &rectangles { for [x, y] in [[r.x0, r.y0], [r.x1, r.y1]] {
            transformed_point(transform, x, y, 0.0)?;
        }}
        result.push(Clip {
            rects: rectangles.iter().map(|r| [r.x0, r.y0, r.x1, r.y1].map(f64::to_bits)).collect(),
            transform: transform.as_coeffs().map(f64::to_bits),
        });
    }
    require(result.len() <= 4096, "Clip depth exceeds native limit")?;
    Ok(result)
}
fn replace_clips(current: &mut Vec<Clip>, next: &[Clip], ops: &mut Vec<ReplayOp>) {
    let common = current.iter().zip(next).take_while(|(a, b)| a == b).count();
    ops.extend((common..current.len()).map(|_| ReplayOp::PopClip));
    for c in &next[common..] {
        let rects: Vec<_> = c.rects.iter().map(|r| {
            let r = r.map(f64::from_bits); Rect::new(r[0], r[1], r[2], r[3])
        }).collect();
        let transform = Affine::new(c.transform.map(f64::from_bits));
        if rects.len() == 1 { ops.push(ReplayOp::PushClip { rect: rects[0], transform }); }
        else { ops.push(ReplayOp::PushClipRects { rects, transform }); }
    }
    *current = next.to_vec();
}
struct RunState {
    run: usize,
    color: [u8; 3],
    glyphs: usize,
    bold: bool,
    result: bool,
    paths: usize,
}
struct TextState {
    draw: u64,
    clips: Vec<Clip>,
    next_run: usize,
    run: Option<RunState>,
    base: [u64; 6],
    size: u32,
    color: [u8; 3],
}
impl TextState {
    fn complete(&self) -> Checked<()> {
        let r = self.run.as_ref().ok_or("Selected text has no glyph run")?;
        require(
            r.result && (!r.bold || r.paths == r.glyphs),
            "Incomplete glyph result or bold paths",
        )
    }
}
struct Scene {
    width: u32,
    height: u32,
    operations: Vec<ReplayOp>,
    level: String,
    architecture: String,
    target: [f64; 2],
}

fn new_draw(
    last: &mut u64,
    draw: u64,
    active: &mut Option<TextState>,
    pending_line: &Option<Value>,
) -> Checked<()> {
    if let Some(text) = active.take() {
        text.complete()?;
    }
    require(
        pending_line.is_none(),
        "Line primitive has no submitted stroke",
    )?;
    require(draw > *last, "Selected draw IDs are not strictly ordered")?;
    *last = draw;
    Ok(())
}

fn decode_trace(root: &Value, fonts: &BoundFonts) -> Checked<Scene> {
    let d = &root["diagnostic"];
    require(
        integer(&d["schemaVersion"])? == 1 && text(&d["feature"])? == "raster-diagnostics",
        "Unsupported diagnostic schema",
    )?;
    require(
        flag(&d["enabled"])?
            && flag(&d["complete"])?
            && flag(&d["countsComplete"])?
            && !flag(&d["overflow"])?
            && !flag(&d["fullSceneComplete"])?
            && text(&d["status"])? == "captured"
            && text(&d["scope"])? == "selected-inputs",
        "Trace is not complete selected-input evidence",
    )?;
    require(
        integer(&d["requestId"])? > 0,
        "Invalid diagnostic request ID",
    )?;
    for key in ["lines", "textDraws", "glyphRuns", "boldPaths"] {
        require(
            integer(&d["pending"][key])? == 0,
            "Trace has pending operations",
        )?;
    }
    let width = uint32(&root["width"])?;
    let height = uint32(&root["height"])?;
    require(
        width > 0
            && height > 0
            && width <= 4096
            && height <= 4096
            && u64::from(width) * u64::from(height) <= 8_000_000,
        "Invalid worksheet dimensions",
    )?;
    uint32(&root["sheet"])?;
    array(&root["rasterRegions"])?;
    let x = number(&root["x"])?;
    let y = number(&root["y"])?;
    let scale = number(&root["scale"])?;
    require(
        x >= 0.0 && y >= 0.0 && (0.0625..=256.0).contains(&scale),
        "Invalid worksheet viewport",
    )?;
    let kind = text(&d["target"]["kind"])?;
    require(
        matches!(kind, "heading" | "trend-series"),
        "Unknown selected target",
    )?;
    let target = [
        bits64(&d["target"]["localXBits"])?,
        bits64(&d["target"]["localYBits"])?,
    ];
    let expected_target = [
        (number(&d["target"]["x"])? - x) * scale,
        (number(&d["target"]["y"])? - y) * scale,
    ];
    require(
        target.map(f64::to_bits) == expected_target.map(f64::to_bits),
        "Target and viewport disagree",
    )?;
    require(
        target[0] >= 0.0
            && target[1] >= 0.0
            && target[0] < f64::from(width)
            && target[1] < f64::from(height),
        "Selected target is outside the raster",
    )?;
    require(
        array(&d["fonts"])?.len() == fonts.fonts.len(),
        "Captured fonts are not exactly bound",
    )?;
    let architecture = text(&d["architecture"])?.to_owned();
    text(&d["operatingSystem"])?;
    let events = array(&d["events"])?;
    require(events.len() >= 3, "Incomplete event stream")?;
    let mut operations = Vec::new();
    let mut active_clips = Vec::new();
    let mut layers = 0usize;
    let mut active_text: Option<TextState> = None;
    let mut pending_line: Option<Value> = None;
    let mut last_draw = 0;
    let mut level = String::new();
    let mut counts: BTreeMap<&str, u64> = BTreeMap::new();
    let mut used_fonts = BTreeSet::new();
    for (ordinal, e) in events.iter().enumerate() {
        match text(&e["kind"])? {
            "start" => {
                require(ordinal == 0, "Repeated or late start event")?;
                require(
                    uint32(&e["width"])? == width && uint32(&e["height"])? == height,
                    "Start dimensions differ from frame",
                )?;
                require(
                    floats64::<6>(&e["view"])?.map(f64::to_bits) == IDENTITY.map(f64::to_bits),
                    "Worksheet raster view is not identity",
                )?;
                level = text(&e["level"])?.to_owned();
                require(!level.is_empty(), "Missing captured SIMD level")?;
            }
            "layer-start" | "layer-end" => {
                if let Some(t) = active_text.take() { t.complete()?; }
                require(pending_line.is_none(), "Layer boundary inside pending line")?;
                require(clips(&e["clips"])?.is_empty(), "Semantic layer has inherited clip")?;
                replace_clips(&mut active_clips, &[], &mut operations);
                if text(&e["kind"])? == "layer-start" {
                    require(layers < 3, "Semantic layer depth")?;
                    let transform = affine(&e["transform"])?;
                    let plus = flag(&e["plus"])?;
                    let rects = if e["rects"].is_null() { None } else {
                        Some(array(&e["rects"])?.iter().map(rectangle).collect::<Checked<Vec<_>>>()?)
                    };
                    require(!plus || rects.is_none(), "Clipped Plus is not semantic accumulation")?;
                    if let Some(rs) = &rects { for r in rs {
                        transformed_point(transform,r.x0,r.y0,0.0)?;
                        transformed_point(transform,r.x1,r.y1,0.0)?;
                    }}
                    operations.push(ReplayOp::PushLayer { rects, transform, plus }); layers += 1;
                } else {
                    require(layers > 0, "Unbalanced semantic layer")?;
                    operations.push(ReplayOp::PopLayer); layers -= 1;
                }
            }
            "fill-rectangle" => {
                let draw = integer(&e["draw"])?;
                new_draw(&mut last_draw, draw, &mut active_text, &pending_line)?;
                let rect = rectangle(&e["rect"])?;
                let transform = affine(&e["transform"])?;
                for [px, py] in [
                    [rect.x0, rect.y0],
                    [rect.x0, rect.y1],
                    [rect.x1, rect.y0],
                    [rect.x1, rect.y1],
                ] {
                    transformed_point(transform, px, py, 0.0)?;
                }
                replace_clips(&mut active_clips, &clips(&e["clips"])?, &mut operations);
                operations.push(ReplayOp::FillRect {
                    rect,
                    transform,
                    color: color(&e["color"])?,
                });
            }
            "text" => {
                require(kind == "heading", "Unexpected selected text")?;
                let draw = integer(&e["draw"])?;
                new_draw(&mut last_draw, draw, &mut active_text, &pending_line)?;
                require(!text(&e["text"])?.is_empty(), "Empty selected text")?;
                floats32::<2>(&e["origin"])?;
                let input_size = bits32(&e["inputSize"])?;
                let size = bits32(&e["size"])?;
                require(
                    input_size > 0.0
                        && size > 0.0
                        && size <= 10_000.0
                        && bits64(&e["scale"])? >= 1.0,
                    "Invalid normalized text size",
                )?;
                let context = clips(&e["clips"])?;
                replace_clips(&mut active_clips, &context, &mut operations);
                active_text = Some(TextState {
                    draw,
                    clips: context,
                    next_run: 0,
                    run: None,
                    base: floats64::<6>(&e["base"])?.map(f64::to_bits),
                    size: size.to_bits(),
                    color: color(&e["color"])?,
                });
                *counts.entry("selectedTextDraws").or_default() += 1;
            }
            "glyph-run" => {
                let t = active_text
                    .as_mut()
                    .ok_or("Glyph run without selected text")?;
                require(
                    integer(&e["draw"])? == t.draw && count(&e["run"])? == t.next_run,
                    "Glyph run identity/order mismatch",
                )?;
                if t.run.is_some() {
                    t.complete()?;
                }
                let id = uint32(&e["fontId"])?;
                let font = fonts.by_id.get(&id).ok_or("Replay font is unbound")?;
                let coords = normalized(&e["normalizedCoords"])?;
                require(
                    coords == font.normalized,
                    "Normalized font coordinates differ from binding",
                )?;
                let size = bits32(&e["size"])?;
                let base = affine(&e["base"])?;
                let skew = affine(&e["skew"])?;
                let paint = color(&e["color"])?;
                let bold = flag(&e["syntheticBold"])?;
                let italic = flag(&e["syntheticItalic"])?;
                let expected_skew = if italic {
                    [1.0_f64, 0.0, -0.21, 1.0, 0.0, 0.0]
                } else {
                    IDENTITY
                };
                require(
                    !flag(&e["hint"])?
                        && !flag(&e["atlasCache"])?
                        && skew.as_coeffs().map(f64::to_bits) == expected_skew.map(f64::to_bits),
                    "Changed glyph raster policy",
                )?;
                require(
                    size.to_bits() == t.size
                        && base.as_coeffs().map(f64::to_bits) == t.base
                        && paint == t.color,
                    "Glyph inputs disagree with text draw",
                )?;
                let glyphs = array(&e["glyphs"])?
                    .iter()
                    .map(|g| {
                        let glyph = Glyph {
                            id: uint32(&g["id"])?,
                            x: bits32(&g["x"])?,
                            y: bits32(&g["y"])?,
                        };
                        transformed_point(
                            base,
                            f64::from(glyph.x),
                            f64::from(glyph.y),
                            f64::from(size),
                        )?;
                        Ok(glyph)
                    })
                    .collect::<Checked<Vec<_>>>()?;
                t.run = Some(RunState {
                    run: t.next_run,
                    color: paint,
                    glyphs: glyphs.len(),
                    bold,
                    result: false,
                    paths: 0,
                });
                t.next_run += 1;
                operations.push(ReplayOp::GlyphRun {
                    font: font.slot,
                    glyphs,
                    size,
                    normalized_coords: coords,
                    base,
                    skew,
                    color: paint,
                });
                used_fonts.insert(id);
                *counts.entry("glyphRuns").or_default() += 1;
            }
            "glyph-result" => {
                let t = active_text.as_mut().ok_or("Glyph result without text")?;
                let r = t.run.as_mut().ok_or("Glyph result without run")?;
                require(
                    integer(&e["draw"])? == t.draw
                        && count(&e["run"])? == r.run
                        && !r.result
                        && flag(&e["success"])?,
                    "Glyph result identity/order/failure",
                )?;
                r.result = true;
                *counts.entry("glyphResults").or_default() += 1;
            }
            "bold-path" => {
                let t = active_text.as_mut().ok_or("Bold path without text")?;
                let r = t.run.as_mut().ok_or("Bold path without run")?;
                require(
                    integer(&e["draw"])? == t.draw
                        && count(&e["run"])? == r.run
                        && r.result
                        && r.bold
                        && count(&e["glyph"])? == r.paths
                        && r.paths < r.glyphs,
                    "Bold path identity/order mismatch",
                )?;
                require(
                    clips(&e["clips"])? == t.clips,
                    "Bold path clip context changed",
                )?;
                let p = path(&e["path"])?;
                let empty = flag(&e["empty"])?;
                require(
                    empty == p.elements().is_empty(),
                    "Bold path emptiness mismatch",
                )?;
                if empty {
                    require(
                        e["transform"].is_null() && e["stroke"].is_null(),
                        "Skipped outline has invented submitted state",
                    )?;
                } else {
                    let transform = affine(&e["transform"])?;
                    let style = stroke(&e["stroke"])?;
                    path_extent(&p, transform, &style)?;
                    operations.push(ReplayOp::Stroke {
                        path: p,
                        transform,
                        stroke: style,
                        color: r.color,
                    });
                }
                r.paths += 1;
                *counts.entry("boldPaths").or_default() += 1;
            }
            "line-primitive" => {
                require(kind == "trend-series", "Unexpected selected line")?;
                let draw = integer(&e["draw"])?;
                new_draw(&mut last_draw, draw, &mut active_text, &pending_line)?;
                if !e["object"].is_null() {
                    count(&e["object"])?;
                }
                count(&e["primitive"])?;
                require(e["series"].is_null(), "Invented series identity")?;
                let raw = array(&e["points"])?;
                let mapped = array(&e["mapped"])?;
                require(
                    raw.len() == mapped.len() && mapped.len() >= 2,
                    "Line point cardinality mismatch",
                )?;
                for p in raw.iter().chain(mapped) {
                    floats32::<2>(p)?;
                }
                floats32::<3>(&e["xf"])?;
                color::<4>(&e["color"])?;
                bits32(&e["width"])?;
                flag(&e["dash"])?;
                bits32(&e["computedWidth"])?;
                for v in array(&e["computedDash"])? {
                    bits32(v)?;
                }
                color::<3>(&e["computedColor"])?;
                clips(&e["clips"])?;
                pending_line = Some(e.clone());
                *counts.entry("selectedLines").or_default() += 1;
            }
            "stroke" => {
                let line = pending_line
                    .take()
                    .ok_or("Submitted stroke without line primitive")?;
                require(
                    integer(&e["draw"])? == integer(&line["draw"])?,
                    "Submitted stroke identity mismatch",
                )?;
                let context = clips(&e["clips"])?;
                require(
                    context == clips(&line["clips"])?,
                    "Line clip context changed",
                )?;
                let p = path(&e["path"])?;
                let style = stroke(&e["stroke"])?;
                let transform = affine(&e["transform"])?;
                let paint = color(&e["color"])?;
                require(
                    paint == color::<3>(&line["computedColor"])?,
                    "Submitted line color changed",
                )?;
                require(
                    transform.as_coeffs().map(f64::to_bits) == IDENTITY.map(f64::to_bits),
                    "Worksheet line view changed",
                )?;
                let mapped = array(&line["mapped"])?;
                require(
                    p.elements().len() == mapped.len(),
                    "Submitted line path length mismatch",
                )?;
                for (i, (element, raw)) in p.elements().iter().zip(mapped).enumerate() {
                    let q = floats32::<2>(raw)?.map(|v| f64::from(v.clamp(-1e7, 1e7)));
                    let actual = match element {
                        PathEl::MoveTo(p) if i == 0 => [p.x, p.y],
                        PathEl::LineTo(p) if i > 0 => [p.x, p.y],
                        _ => return Err("Submitted line path is not the recorded polyline".into()),
                    };
                    require(
                        actual.map(f64::to_bits) == q.map(f64::to_bits),
                        "Submitted line point mismatch",
                    )?;
                }
                let width = f64::from(bits32(&line["computedWidth"])?.clamp(-1e7, 1e7)).max(0.0);
                require(
                    style.width.to_bits() == width.to_bits(),
                    "Submitted line width changed",
                )?;
                let mut expected_dash = array(&line["computedDash"])?
                    .iter()
                    .take(8)
                    .map(|v| bits32(v).map(|v| f64::from(v.clamp(-1e7, 1e7)).max(0.0)))
                    .collect::<Checked<Vec<_>>>()?;
                if !expected_dash.iter().any(|v| *v > 0.0) {
                    expected_dash.clear();
                }
                require(
                    style
                        .dash_pattern
                        .iter()
                        .map(|v| v.to_bits())
                        .collect::<Vec<_>>()
                        == expected_dash
                            .iter()
                            .map(|v| v.to_bits())
                            .collect::<Vec<_>>()
                        && style.dash_offset.to_bits() == 0.0_f64.to_bits()
                        && style.miter_limit.to_bits() == 10.0_f64.to_bits()
                        && style.start_cap == Cap::Butt
                        && style.end_cap == Cap::Butt
                        && style.join == Join::Round,
                    "Submitted line stroke policy changed",
                )?;
                path_extent(&p, transform, &style)?;
                replace_clips(&mut active_clips, &context, &mut operations);
                operations.push(ReplayOp::Stroke {
                    path: p,
                    transform,
                    stroke: style,
                    color: paint,
                });
                *counts.entry("selectedStrokes").or_default() += 1;
            }
            "finish" => {
                require(layers == 0, "Unclosed semantic layers")?;
                require(
                    ordinal + 1 == events.len() && e["error"].is_null(),
                    "Missing terminal successful finish",
                )?;
                if let Some(t) = active_text.take() {
                    t.complete()?;
                }
                require(pending_line.is_none(), "Line has no submitted stroke")?;
                replace_clips(&mut active_clips, &[], &mut operations);
            }
            _ => return Err("Unknown raster event".into()),
        }
    }
    require(
        text(&events[0]["kind"])? == "start"
            && text(&events[events.len() - 1]["kind"])? == "finish",
        "Missing start/finish boundary",
    )?;
    require(!level.is_empty(), "Missing captured SIMD level")?;
    require(
        used_fonts.len() == fonts.by_id.len(),
        "Unreferenced bound fonts",
    )?;
    for key in [
        "selectedTextDraws",
        "selectedLines",
        "glyphRuns",
        "glyphResults",
        "boldPaths",
        "selectedStrokes",
    ] {
        let recorded = d["counts"].get(key).map(integer).transpose()?.unwrap_or(0);
        require(
            recorded == counts.get(key).copied().unwrap_or(0),
            "Trace event/count mismatch",
        )?;
    }
    require(
        counts
            .get(if kind == "heading" {
                "selectedTextDraws"
            } else {
                "selectedLines"
            })
            .copied()
            .unwrap_or(0)
            > 0,
        "No selected operation",
    )?;
    let omitted = d["omittedKinds"]
        .as_object()
        .ok_or("Missing omission counts")?
        .values()
        .try_fold(0_u64, |total, n| {
            total
                .checked_add(integer(n)?)
                .ok_or_else(|| "Omission count overflow".to_owned())
        })?;
    require(
        omitted
            == d["counts"]
                .get("omitted")
                .map(integer)
                .transpose()?
                .unwrap_or(0),
        "Omission counts disagree",
    )?;
    for key in [
        "potentiallyInfluencingOmissions",
        "unknownInfluenceOmissions",
    ] {
        require(
            d["counts"].get(key).map(integer).transpose()?.unwrap_or(0) <= omitted,
            "Invalid influence count",
        )?;
    }
    Ok(Scene {
        width,
        height,
        operations,
        level,
        architecture,
        target,
    })
}

fn env(name: &str) -> Checked<String> {
    std::env::var(name)
        .ok()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| format!("Explicit evidence input required: {name}"))
}

/// Binding manifest: {schemaVersion:1,traceSha256,
/// fonts:[{fontId,path,sha256,bytes,index,userAxes,normalizedCoords}],
/// reference:{path,sha256,roi:[x,y,width,height]}}. Paths are manifest-relative or absolute.
/// The reference is the same fresh producer's original PNG, never adaptive or historical.
#[test]
#[ignore = "requires explicitly SHA-bound fresh Android evidence and matching font files"]
fn replay_saved_android_trace_matches_bound_roi() -> Checked<()> {
    let trace_path = PathBuf::from(env("ALLDOC_RASTER_TRACE_JSON")?);
    let trace_sha = env("ALLDOC_RASTER_TRACE_SHA256")?;
    let manifest_path = PathBuf::from(env("ALLDOC_RASTER_FONT_BINDINGS_JSON")?);
    let manifest_sha = env("ALLDOC_RASTER_FONT_BINDINGS_SHA256")?;
    let trace_bytes = bound_bytes(&trace_path, &trace_sha, JSON_LIMIT)?;
    let manifest_bytes = bound_bytes(&manifest_path, &manifest_sha, JSON_LIMIT)?;
    let trace: Value = serde_json::from_slice(&trace_bytes).map_err(|e| e.to_string())?;
    let manifest: Value = serde_json::from_slice(&manifest_bytes).map_err(|e| e.to_string())?;
    require(
        integer(&manifest["schemaVersion"])? == 1 && sha(&manifest["traceSha256"])? == trace_sha,
        "Manifest does not bind this trace",
    )?;
    let base = manifest_path
        .parent()
        .ok_or("Binding manifest has no parent")?;
    let fonts = bind_fonts(&trace["diagnostic"], &manifest, base)?;
    let scene = decode_trace(&trace, &fonts)?;
    let reference_sha = sha(&manifest["reference"]["sha256"])?;
    let reference_bytes = bound_bytes(
        &resolve(base, &manifest["reference"]["path"])?,
        reference_sha,
        PNG_LIMIT,
    )?;
    let dimensions = image::ImageReader::with_format(
        std::io::Cursor::new(&reference_bytes),
        image::ImageFormat::Png,
    )
    .into_dimensions()
    .map_err(|e| e.to_string())?;
    require(
        dimensions == (scene.width, scene.height),
        "Reference dimensions differ from captured raster",
    )?;
    let reference = image::load_from_memory_with_format(&reference_bytes, image::ImageFormat::Png)
        .map_err(|e| e.to_string())?
        .to_rgba8();
    let roi = array(&manifest["reference"]["roi"])?;
    require(roi.len() == 4, "ROI must be x,y,width,height")?;
    let values = roi.iter().map(uint32).collect::<Checked<Vec<_>>>()?;
    let [x, y, w, h] = [values[0], values[1], values[2], values[3]];
    let right = x.checked_add(w).ok_or("ROI x overflow")?;
    let bottom = y.checked_add(h).ok_or("ROI y overflow")?;
    require(
        w > 0 && h > 0 && right <= scene.width && bottom <= scene.height,
        "ROI outside captured raster",
    )?;
    require(
        scene.target[0] >= f64::from(x)
            && scene.target[0] < f64::from(right)
            && scene.target[1] >= f64::from(y)
            && scene.target[1] < f64::from(bottom),
        "ROI excludes selected target pixel",
    )?;
    let replayed = replay(scene.width, scene.height, &scene.operations, &fonts.fonts)?;
    let mut differences = 0_u64;
    let mut first = None;
    for py in y..bottom {
        for px in x..right {
            let at = ((py * scene.width + px) * 4) as usize;
            let a = &replayed.image.pixels[at..at + 4];
            let b = &reference.as_raw()[at..at + 4];
            if a != b {
                differences += 1;
                if first.is_none() {
                    first = Some((px, py, a.to_vec(), b.to_vec()));
                }
            }
        }
    }
    require(
        differences == 0,
        &format!("Selected-input replay ROI differs at {differences} pixels; first={first:?}"),
    )?;
    println!(
        "{}",
        json!({"scope":"selected-inputs-bound-roi","traceSha256":trace_sha,"fontBindingsSha256":manifest_sha,
        "referencePngSha256":reference_sha,"roi":[x,y,w,h],"differingPixels":differences,
        "capturedArchitecture":scene.architecture,"replayArchitecture":std::env::consts::ARCH,
        "capturedSimdLevel":scene.level,"replaySimdLevel":replayed.level,
        "replayRgbaSha256":digest(&replayed.image.pixels),"referenceRgbaSha256":digest(reference.as_raw()),
        "fullSceneQualified":false,"strictWorkbookParityStillRequired":true})
    );
    Ok(())
}

fn h32(v: f32) -> Value {
    json!(format!("{:08x}", v.to_bits()))
}
fn h64(v: f64) -> Value {
    json!(format!("{:016x}", v.to_bits()))
}
fn h64s(v: &[f64]) -> Value {
    Value::Array(v.iter().copied().map(h64).collect())
}
fn line_trace() -> Value {
    let clip = json!([{ "depth":1,"rect":h64s(&[0.0,0.0,32.0,24.0]),"transform":h64s(&IDENTITY) }]);
    let points = json!([[h32(4.25), h32(7.5)], [h32(25.5), h32(15.25)]]);
    let style = json!({"width":h64(1.5),"miterLimit":h64(10.0),"join":"Round","startCap":"Butt","endCap":"Butt","dashOffset":h64(0.0),"dashPattern":[]});
    let target = json!({"kind":"trend-series","x":10.0,"y":10.0,"localXBits":h64(10.0),"localYBits":h64(10.0)});
    let background = json!({"kind":"fill-rectangle","draw":1,"rect":h64s(&[0.0,0.0,32.0,24.0]),"transform":h64s(&IDENTITY),"color":[240,245,250],"clips":clip});
    let primitive = json!({"kind":"line-primitive","draw":2,"object":0,"primitive":3,"series":null,"points":points,"mapped":points,
        "xf":[h32(0.0),h32(0.0),h32(1.0)],"color":[79,129,189,255],"width":h32(1.5),"dash":false,
        "computedWidth":h32(1.5),"computedDash":[],"computedColor":[79,129,189],"clips":clip});
    let stroke = json!({"kind":"stroke","draw":2,"path":[["M",h64(4.25),h64(7.5)],["L",h64(25.5),h64(15.25)]],
        "transform":h64s(&IDENTITY),"stroke":style,"color":[79,129,189],"clips":clip});
    let events = json!([
        {"kind":"start","width":32,"height":24,"view":h64s(&IDENTITY),"level":"synthetic-test"},
        background, primitive, stroke, {"kind":"finish","error":null}
    ]);
    let diagnostic = json!({"schemaVersion":1,"feature":"raster-diagnostics","enabled":true,"complete":true,
        "countsComplete":true,"overflow":false,"fullSceneComplete":false,"status":"captured","scope":"selected-inputs",
        "requestId":7,"target":target,
        "pending":{"lines":0,"textDraws":0,"glyphRuns":0,"boldPaths":0},"fonts":[],"omittedKinds":{},
        "architecture":std::env::consts::ARCH,"operatingSystem":std::env::consts::OS,
        "counts":{"selectedLines":1,"selectedStrokes":1,"callbacks":8},"events":events});
    json!({"sheet":0,"x":0.0,"y":0.0,"scale":1.0,"width":32,"height":24,"rasterRegions":[],
        "diagnostic":diagnostic})
}

#[test]
fn decoded_line_replays_submitted_geometry_and_clip_context() {
    let scene = decode_trace(&line_trace(), &BoundFonts::default()).unwrap();
    let image = replay(scene.width, scene.height, &scene.operations, &[])
        .unwrap()
        .image;
    let mut doc = PdfDoc::new_raster_region(32, 24, 1.0, 1.0, 0.0, 0.0).unwrap();
    let page = doc.add_page(32.0, 24.0);
    page.save();
    page.clip_rect(0.0, 0.0, 32.0, 24.0);
    page.fill_rect(0.0, 0.0, 32.0, 24.0, [240, 245, 250]);
    page.polyline(&[[4.25, 7.5], [25.5, 15.25]], 1.5, [79, 129, 189], &[]);
    page.restore();
    assert_eq!(image.pixels, doc.finish_raster().unwrap().pixels);
    assert!(
        image
            .pixels
            .chunks_exact(4)
            .any(|p| p != [240, 245, 250, 255])
    );
}

#[test]
fn malformed_trace_bits_order_and_completeness_are_rejected() {
    let mut cases = Vec::new();
    let mut v = line_trace();
    v["diagnostic"]["complete"] = json!(false);
    cases.push(v);
    let mut v = line_trace();
    v["diagnostic"]["events"][2]["width"] = json!("3FC00000");
    cases.push(v);
    let mut v = line_trace();
    v["diagnostic"]["events"][2]["width"] = json!("000000000");
    cases.push(v);
    let mut v = line_trace();
    v["diagnostic"]["events"][3]["path"][0][0] = json!("L");
    cases.push(v);
    let mut v = line_trace();
    v["diagnostic"]["events"].as_array_mut().unwrap().swap(2, 3);
    cases.push(v);
    let mut v = line_trace();
    v["diagnostic"]["events"][3]["clips"][0]["depth"] = json!(2);
    cases.push(v);
    let mut v = line_trace();
    v["diagnostic"]["events"].as_array_mut().unwrap().remove(3);
    cases.push(v);
    let mut v = line_trace();
    v["diagnostic"]["events"][3]["stroke"]["miterLimit"] = h64(-1.0);
    cases.push(v);
    let mut v = line_trace();
    v["diagnostic"]["events"][3]["stroke"]["dashPattern"] = json!([h64(0.0)]);
    cases.push(v);
    let mut v = line_trace();
    v["diagnostic"]["events"][1]["transform"] = h64s(&[f64::MAX, 0.0, 0.0, 1.0, 0.0, 0.0]);
    cases.push(v);
    for (i, v) in cases.into_iter().enumerate() {
        assert!(
            decode_trace(&v, &BoundFonts::default()).is_err(),
            "Malformed case {i} accepted"
        );
    }
    for value in [0.0f32, -0.0, f32::from_bits(1), 579.35491943359375] {
        assert_eq!(bits32(&h32(value)).unwrap().to_bits(), value.to_bits());
    }
    for value in [0.0f64, -0.0, f64::from_bits(1), 579.3549003601074] {
        assert_eq!(bits64(&h64(value)).unwrap().to_bits(), value.to_bits());
    }
    assert!(normalized(&json!([32768])).is_err());
}

#[test]
fn replay_rejects_unbound_fonts_and_invalid_graphics_state() {
    let glyph = ReplayOp::GlyphRun {
        font: 0,
        glyphs: vec![Glyph {
            id: 1,
            x: 0.0,
            y: 0.0,
        }],
        size: 12.0,
        normalized_coords: vec![],
        base: Affine::IDENTITY,
        skew: Affine::IDENTITY,
        color: [0; 3],
    };
    assert!(replay(8, 8, &[glyph], &[]).is_err());
    assert!(replay(8, 8, &[ReplayOp::PopClip], &[]).is_err());
    assert!(
        replay(
            8,
            8,
            &[ReplayOp::PushClip {
                rect: Rect::new(0.0, 0.0, 8.0, 8.0),
                transform: Affine::IDENTITY
            }],
            &[]
        )
        .is_err()
    );
    assert!(
        replay(
            8,
            8,
            &[ReplayOp::FillRect {
                rect: Rect::new(3.0, 0.0, 1.0, 8.0),
                transform: Affine::IDENTITY,
                color: [0; 3]
            }],
            &[]
        )
        .is_err()
    );
    let mut p = BezPath::new();
    p.move_to((0.0, 0.0));
    p.line_to((5.0, 5.0));
    let mut negative = Stroke::new(1.0);
    negative.miter_limit = -1.0;
    let mut zeros = Stroke::new(1.0);
    zeros.dash_pattern = [0.0, 0.0].into_iter().collect();
    for style in [negative, zeros] {
        assert!(
            replay(
                8,
                8,
                &[ReplayOp::Stroke {
                    path: p.clone(),
                    transform: Affine::IDENTITY,
                    stroke: style,
                    color: [0; 3]
                }],
                &[]
            )
            .is_err()
        );
    }
}

#[derive(Default)]
struct ReplayCapture {
    state: Mutex<Captured>,
}
#[derive(Default)]
struct Captured {
    operations: Vec<ReplayOp>,
    fonts: Vec<ReplayFont>,
    depth: usize,
    clip_ops: Vec<ReplayOp>,
    suspended_clip_ops: Option<Vec<ReplayOp>>,
    layers: usize,
    starts: usize,
    finishes: usize,
    texts: usize,
    glyph_results: usize,
    empty_bold: usize,
    nonempty_bold: usize,
    runs: BTreeMap<(u64, usize), RunState>,
    lines: BTreeSet<u64>,
    omitted: Vec<&'static str>,
}
impl RasterDiagnosticSink for ReplayCapture {
    fn select_text(&self, _: &str) -> bool {
        true
    }
    fn select_line(&self, _: &[[f32; 2]], _: f32, _: [u8; 3]) -> bool {
        true
    }
    fn event(&self, event: RasterEvent<'_>) {
        let mut s = self.state.lock().unwrap();
        match event {
            RasterEvent::Start { .. } => s.starts += 1,
            RasterEvent::Save { depth } => assert_eq!(depth, s.depth),
            RasterEvent::Restore { from, to, .. } => {
                assert_eq!(from, s.depth);
                assert!(to <= from);
                s.operations.extend((to..from).map(|_| ReplayOp::PopClip));
                s.depth = to; s.clip_ops.truncate(to);
            }
            RasterEvent::Clip { rect, transform, depth } => {
                assert_eq!(depth, s.depth + 1); s.depth = depth;
                let op = ReplayOp::PushClip { rect: Rect::new(rect[0],rect[1],rect[2],rect[3]), transform: Affine::new(transform) };
                s.clip_ops.push(op.clone()); s.operations.push(op);
            }
            RasterEvent::ClipRects { rects, transform, depth } => {
                assert_eq!(depth, s.depth + 1); s.depth = depth;
                let op = ReplayOp::PushClipRects { rects: rects.iter().map(|r| Rect::new(r[0],r[1],r[2],r[3])).collect(), transform: Affine::new(transform) };
                s.clip_ops.push(op.clone()); s.operations.push(op);
            }
            RasterEvent::SemanticClips { suspend } => {
                assert_eq!(s.layers, 0);
                if suspend {
                    assert!(s.suspended_clip_ops.is_none());
                    let depth = s.depth;
                    s.operations.extend((0..depth).map(|_| ReplayOp::PopClip));
                    s.suspended_clip_ops = Some(std::mem::take(&mut s.clip_ops)); s.depth = 0;
                } else {
                    assert_eq!(s.depth, 0);
                    s.clip_ops = s.suspended_clip_ops.take().unwrap();
                    let ops = s.clip_ops.clone(); s.depth = ops.len(); s.operations.extend(ops);
                }
            }
            RasterEvent::LayerStart { rects, transform, plus } => {
                assert_eq!(s.depth,0); s.layers += 1;
                s.operations.push(ReplayOp::PushLayer { rects: rects.map(|rs| rs.iter().map(|r| Rect::new(r[0],r[1],r[2],r[3])).collect()), transform: Affine::new(transform), plus });
            }
            RasterEvent::LayerEnd => {
                assert!(s.layers > 0); s.layers -= 1; s.operations.push(ReplayOp::PopLayer);
            }
            RasterEvent::FillRect {
                rect,
                transform,
                color,
                ..
            } => s.operations.push(ReplayOp::FillRect {
                rect: Rect::new(rect[0], rect[1], rect[2], rect[3]),
                transform: Affine::new(transform),
                color,
            }),
            RasterEvent::TextStart { .. } => s.texts += 1,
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
                ..
            } => {
                assert!(
                    s.runs
                        .values()
                        .all(|r| r.result && (!r.bold || r.paths == r.glyphs))
                );
                let font = s.fonts.len();
                let bytes = face.shared_data();
                assert_eq!(bytes.as_ref().as_ref(), face.data());
                s.fonts.push(ReplayFont {
                    bytes,
                    index: face.index(),
                });
                s.operations.push(ReplayOp::GlyphRun {
                    font,
                    glyphs: glyphs.to_vec(),
                    size,
                    normalized_coords: normalized_coords.to_vec(),
                    base: Affine::new(base),
                    skew: Affine::new(skew),
                    color,
                });
                assert!(
                    s.runs
                        .insert(
                            (draw, run),
                            RunState {
                                run,
                                color,
                                glyphs: glyphs.len(),
                                bold,
                                result: false,
                                paths: 0
                            }
                        )
                        .is_none()
                );
            }
            RasterEvent::GlyphResult { draw, run, success } => {
                let r = s.runs.get_mut(&(draw, run)).unwrap();
                assert!(!r.result && success);
                r.result = true;
                s.glyph_results += 1;
            }
            RasterEvent::BoldPath {
                draw,
                run,
                glyph,
                path,
                transform,
                stroke,
                empty,
            } => {
                let r = s.runs.get_mut(&(draw, run)).unwrap();
                assert!(r.result && r.bold);
                assert_eq!(glyph, r.paths);
                assert!(glyph < r.glyphs);
                r.paths += 1;
                let color = r.color;
                assert_eq!(empty, path.is_empty());
                if empty {
                    assert!(transform.is_none() && stroke.is_none());
                    s.empty_bold += 1;
                } else {
                    s.operations.push(ReplayOp::Stroke {
                        path: BezPath::from_vec(path.to_vec()),
                        transform: Affine::new(transform.unwrap()),
                        stroke: stroke.unwrap().clone(),
                        color,
                    });
                    s.nonempty_bold += 1;
                }
            }
            RasterEvent::LinePrimitive { draw, .. } => {
                assert!(s.lines.insert(draw));
            }
            RasterEvent::Stroke {
                draw,
                path,
                transform,
                stroke,
                color,
            } => {
                assert!(s.lines.remove(&draw));
                s.operations.push(ReplayOp::Stroke {
                    path: BezPath::from_vec(path.to_vec()),
                    transform: Affine::new(transform),
                    stroke: stroke.clone(),
                    color,
                });
            }
            RasterEvent::Omitted { kind, .. } => s.omitted.push(kind),
            RasterEvent::Finish { error } => {
                assert!(error.is_none());
                assert_eq!(s.depth, 0); assert_eq!(s.layers,0); assert!(s.suspended_clip_ops.is_none());
                s.finishes += 1;
            }
        }
    }
}

#[test]
fn captured_glyphs_and_actual_bold_paths_replay_without_reshaping() {
    let capture = Arc::new(ReplayCapture::default());
    let mut doc = PdfDoc::new_raster_region(128, 64, 1.25, 0.75, -1.5, 2.25).unwrap();
    doc.set_raster_diagnostic(capture.clone()).unwrap();
    let page = doc.add_page(128.0, 64.0);
    page.save();
    page.clip_rect(1.0, 1.0, 110.0, 55.0);
    page.fill_rect(0.0, 0.0, 128.0, 64.0, [245, 240, 235]);
    page.text_rotated(
        Point::new(3.0, 24.0),
        18.0,
        Font::HelveticaBoldOblique,
        [35, 74, 115],
        "A fi 8 ",
        0.17,
    );
    page.save();
    page.clip_rect(4.0, 4.0, 0.0, 12.0);
    page.fill_rect(0.0, 0.0, 128.0, 64.0, [255, 0, 0]);
    page.restore();
    page.save();
    page.clip_rect(10.0, 42.0, 70.0, 15.0);
    let points = [[7.25, 40.25], [95.5, 48.75]];
    page.set_raster_diagnostic_object(Some(0));
    page.raster_diagnostic_line(
        3,
        &points,
        &points,
        [0.0, 0.0, 1.0],
        [79, 129, 189, 255],
        1.5,
        false,
        1.5,
        &[],
        [79, 129, 189],
    );
    page.polyline(&points, 1.5, [79, 129, 189], &[]);
    page.restore();
    page.restore();
    page.save();
    page.clip_rect(0.0, 0.0, 3.0, 3.0);
    page.fill_rect(0.0, 0.0, 10.0, 10.0, [0, 80, 160]);
    let image: RasterImage = doc.finish_raster().unwrap();
    let s = capture.state.lock().unwrap();
    assert_eq!((s.starts, s.finishes, s.texts), (1, 1, 1));
    assert!(!s.runs.is_empty());
    assert_eq!(s.glyph_results, s.runs.len());
    assert!(
        s.runs
            .values()
            .all(|r| r.result && (!r.bold || r.paths == r.glyphs))
    );
    let expected_paths: usize = s.runs.values().filter(|r| r.bold).map(|r| r.glyphs).sum();
    assert_eq!(s.empty_bold + s.nonempty_bold, expected_paths);
    assert!(s.lines.is_empty() && s.omitted.is_empty());
    let reproduced = replay(128, 64, &s.operations, &s.fonts).unwrap();
    assert_eq!(reproduced.image.pixels, image.pixels);
    assert!(image.pixels.chunks_exact(4).any(|p| p != [255; 4]));
    // The host may have a real bold face. Zero synthetic paths is an explicit coverage
    // observation, not fabricated proof that the Android synthetic branch was exercised.
    println!(
        "{}",
        json!({"glyphRuns":s.runs.len(),"syntheticBoldPaths":expected_paths,"emptyBoldPaths":s.empty_bold,
        "fontSha256":s.fonts.iter().map(|f|digest(f.bytes.as_ref().as_ref())).collect::<Vec<_>>() })
    );
}

// Shared admission and postflight for the historical control and corrected-producer test.
mod saved_line_pair {
    use super::*;

    pub(super) struct Input {
        path: PathBuf,
        sha: String,
        limit: usize,
        identity: std::fs::Metadata,
        canonical: PathBuf,
    }
    pub(super) struct Case {
        pub(super) trace: Value,
        pub(super) scene: Scene,
        pub(super) fonts: BoundFonts,
        pub(super) reference: Vec<u8>,
        pub(super) roi: [u32; 4],
        pub(super) info: Value,
    }
    fn read(path: PathBuf, sha: String, limit: usize, inputs: &mut Vec<Input>) -> Checked<Vec<u8>> {
        let identity = std::fs::symlink_metadata(&path).map_err(|e| e.to_string())?;
        let canonical = path.canonicalize().map_err(|e| e.to_string())?;
        let bytes = bound_bytes(&path, &sha, limit)?;
        let after = std::fs::symlink_metadata(&path).map_err(|e| e.to_string())?;
        require(same_file(&identity, &after), "Input changed during admission")?;
        require(path.canonicalize().map_err(|e| e.to_string())? == canonical, "Input path changed")?;
        inputs.push(Input { path, sha, limit, identity, canonical });
        Ok(bytes)
    }
    pub(super) fn crop(pixels: &[u8], width: u32, height: u32, roi: [u32; 4]) -> Checked<Vec<u8>> {
        let [x, y, w, h] = roi;
        require(pixels.len() == (u64::from(width) * u64::from(height) * 4) as usize, "Invalid stride")?;
        require(x + w <= width && y + h <= height, "ROI outside actual image")?;
        let mut out = Vec::new();
        for row in y..y + h {
            let at = ((u64::from(row) * u64::from(width) + u64::from(x)) * 4) as usize;
            out.extend_from_slice(&pixels[at..at + w as usize * 4]);
        }
        Ok(out)
    }
    pub(super) fn load(suffix: &str, target: [f64; 2], roi: [u32; 4], inputs: &mut Vec<Input>) -> Checked<Case> {
        let trace_path = PathBuf::from(env(&format!("ALLDOC_RASTER_TRACE_JSON{suffix}"))?);
        let trace_sha = env(&format!("ALLDOC_RASTER_TRACE_SHA256{suffix}"))?;
        let binding_path = PathBuf::from(env(&format!("ALLDOC_RASTER_FONT_BINDINGS_JSON{suffix}"))?);
        let binding_sha = env(&format!("ALLDOC_RASTER_FONT_BINDINGS_SHA256{suffix}"))?;
        let bytes = read(trace_path, trace_sha.clone(), JSON_LIMIT, inputs)?;
        let trace: Value = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
        let bytes = read(binding_path.clone(), binding_sha, JSON_LIMIT, inputs)?;
        let manifest: Value = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
        require(integer(&manifest["schemaVersion"])? == 1, "Unknown bindings schema")?;
        require(sha(&manifest["traceSha256"])? == trace_sha, "Bindings do not authenticate trace")?;
        require(array(&trace["diagnostic"]["fonts"])?.is_empty(), "Line capture must have no fonts")?;
        require(array(&manifest["fonts"])?.is_empty(), "Line bindings must have no fonts")?;
        let base = binding_path.parent().ok_or("Bindings have no parent")?;
        let fonts = bind_fonts(&trace["diagnostic"], &manifest, base)?;
        let scene = decode_trace(&trace, &fonts)?;
        require((scene.width, scene.height) == (1080, 720), "Unexpected captured extent")?;
        require(scene.target.map(f64::to_bits) == target.map(f64::to_bits), "Unexpected target")?;
        require(text(&trace["diagnostic"]["target"]["kind"])? == "trend-series", "Not a line capture")?;
        require(number(&trace["scale"])? == 1.0, "Unexpected viewport scale")?;
        let start = &trace["diagnostic"]["events"][0];
        require(color::<4>(&start["initialBackdrop"])? == [255; 4], "Initial backdrop is not white")?;
        require(manifest["reference"]["roi"] == json!(roi), "Unexpected authenticated ROI")?;
        let png_sha = sha(&manifest["reference"]["sha256"])?.to_owned();
        let png = read(resolve(base, &manifest["reference"]["path"])?, png_sha.clone(), PNG_LIMIT, inputs)?;
        let reader = image::ImageReader::with_format(std::io::Cursor::new(&png), image::ImageFormat::Png);
        require(reader.into_dimensions().map_err(|e| e.to_string())? == (1080, 720), "Unexpected native PNG extent")?;
        let decoded = image::load_from_memory_with_format(&png, image::ImageFormat::Png).map_err(|e| e.to_string())?.to_rgba8();
        let reference = crop(decoded.as_raw(), decoded.width(), decoded.height(), roi)?;
        let info = json!({"traceSha256":trace_sha,"nativePngSha256":png_sha,"roi":roi,
            "capturedSimd":scene.level,"capturedArchitecture":scene.architecture,"omissions":trace["diagnostic"]["counts"]});
        Ok(Case { trace, scene, fonts, reference, roi, info })
    }
    // Heading admission is separate: the existing font-free line contract is unchanged.
    pub(super) fn load_heading(suffix: &str, target: [f64; 2], roi: [u32; 4], inputs: &mut Vec<Input>) -> Checked<Case> {
        let trace_path = PathBuf::from(env(&format!("ALLDOC_RASTER_TRACE_JSON{suffix}"))?);
        let trace_sha = env(&format!("ALLDOC_RASTER_TRACE_SHA256{suffix}"))?;
        let binding_path = PathBuf::from(env(&format!("ALLDOC_RASTER_FONT_BINDINGS_JSON{suffix}"))?);
        let binding_sha = env(&format!("ALLDOC_RASTER_FONT_BINDINGS_SHA256{suffix}"))?;
        let bytes = read(trace_path, trace_sha.clone(), JSON_LIMIT, inputs)?;
        let trace: Value = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
        let bytes = read(binding_path.clone(), binding_sha.clone(), JSON_LIMIT, inputs)?;
        let manifest: Value = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
        require(integer(&manifest["schemaVersion"])? == 1, "Unknown bindings schema")?;
        require(sha(&manifest["traceSha256"])? == trace_sha, "Bindings do not authenticate trace")?;
        let bindings = array(&manifest["fonts"])?;
        require(bindings.len() == 1, "Expected one bound heading face")?;
        let entry = &bindings[0];
        require(
            uint32(&entry["fontId"])? == 8 && uint32(&entry["index"])? == 0
                && count(&entry["bytes"])? == 2_411_308
                && normalized(&entry["normalizedCoords"])? == [11102, 0, 0],
            "Unexpected heading face or normalized coordinates",
        )?;
        let font_sha = sha(&entry["sha256"])?.to_owned();
        require(font_sha == "9e157d5ff70ae52cc8c527b36e89d9b3c69c6c814da79fa6237a0bf0895abc7c", "Unexpected heading font bytes")?;
        let base = binding_path.parent().ok_or("Bindings have no parent")?;
        let font_path = resolve(base, &entry["path"])?;
        // Both manifests name the same retained font. Admit its identity once, then
        // retain the ordinary bind_fonts byte/metadata checks for each parent's replay.
        if let Some(previous) = inputs.iter().find(|input| input.path == font_path) {
            require(previous.sha == font_sha && previous.limit == FONT_LIMIT, "Shared font binding differs")?;
        } else {
            let bytes = read(font_path, font_sha, FONT_LIMIT, inputs)?;
            require(bytes.len() == 2_411_308, "Unexpected heading font length")?;
        }
        let fonts = bind_fonts(&trace["diagnostic"], &manifest, base)?;
        let scene = decode_trace(&trace, &fonts)?;
        require((scene.width, scene.height) == (1080, 720), "Unexpected captured extent")?;
        require(scene.target.map(f64::to_bits) == target.map(f64::to_bits), "Unexpected heading target")?;
        require(text(&trace["diagnostic"]["target"]["kind"])? == "heading", "Not a heading capture")?;
        require(number(&trace["scale"])? == 1.0, "Unexpected viewport scale")?;
        let start = &trace["diagnostic"]["events"][0];
        require(color::<4>(&start["initialBackdrop"])? == [255; 4], "Initial backdrop is not white")?;
        require(manifest["reference"]["roi"] == json!(roi), "Unexpected authenticated ROI")?;
        let png_sha = sha(&manifest["reference"]["sha256"])?.to_owned();
        let png = read(resolve(base, &manifest["reference"]["path"])?, png_sha.clone(), PNG_LIMIT, inputs)?;
        let reader = image::ImageReader::with_format(std::io::Cursor::new(&png), image::ImageFormat::Png);
        require(reader.into_dimensions().map_err(|e| e.to_string())? == (1080, 720), "Unexpected native PNG extent")?;
        let decoded = image::load_from_memory_with_format(&png, image::ImageFormat::Png).map_err(|e| e.to_string())?.to_rgba8();
        let reference = crop(decoded.as_raw(), decoded.width(), decoded.height(), roi)?;
        let info = json!({"traceSha256":trace_sha,"fontBindingsSha256":binding_sha,
            "nativePngSha256":png_sha,"roi":roi,"font":entry,
            "capturedSimd":scene.level,"capturedArchitecture":scene.architecture,
            "omissions":trace["diagnostic"]["counts"],"omittedKinds":trace["diagnostic"]["omittedKinds"]});
        Ok(Case { trace, scene, fonts, reference, roi, info })
    }
    pub(super) fn differences(actual: &[u8], reference: &[u8]) -> Vec<Value> {
        actual
            .chunks_exact(4)
            .zip(reference.chunks_exact(4))
            .enumerate()
            .filter(|(_, (a, b))| a != b)
            .map(|(i, (a, b))| json!({"roiOffset":[i % 9,i / 9],"actual":a,"reference":b}))
            .collect()
    }
    pub(super) fn report(value: Value) -> Checked<()> {
        println!("{value}");
        std::io::Write::flush(&mut std::io::stdout()).map_err(|e| e.to_string())
    }
    pub(super) fn check_pair(a: &Case, b: &Case, inputs: &[Input]) -> Checked<()> {
        require(inputs.len() == 6, "Expected six authenticated inputs")?;
        require(number(&b.trace["x"])? - number(&a.trace["x"])? == 512.0, "Parent shift is not 512")?;
        for key in ["sheet", "y", "scale"] {
            require(a.trace[key] == b.trace[key], "Parent viewport fields disagree")?;
        }
        for key in ["x", "y"] {
            require(a.trace["diagnostic"]["target"][key] == b.trace["diagnostic"]["target"][key], "Targets differ")?;
        }
        Ok(())
    }
    pub(super) fn postflight(inputs: &[Input]) -> Checked<()> {
        for input in inputs {
            bound_bytes(&input.path, &input.sha, input.limit)?;
            let after = std::fs::symlink_metadata(&input.path).map_err(|e| e.to_string())?;
            require(same_file(&input.identity, &after), "Postflight input identity changed")?;
            require(input.path.canonicalize().map_err(|e| e.to_string())? == input.canonical, "Postflight path changed")?;
        }
        let hashes = inputs.iter().map(|input| input.sha.as_str()).collect::<Vec<_>>();
        report(json!({"phase":"postflight","checkedInputs":inputs.len(),"inputSha256":hashes,"identitiesUnchanged":true}))
    }
}

/// A-only canvas/outer-clip experiment; authenticated paint operations stay immutable.
#[test]
#[ignore = "requires both SHA-bound original line captures and binding manifests"]
fn saved_line_viewport_extent_counterfactuals() -> Checked<()> {
    use saved_line_pair::{check_pair, crop, differences, load, postflight, report};

    let mut inputs = Vec::new();
    let outcome = (|| -> Checked<()> {
        let a = load("", [1066.0, 270.0], [1062, 266, 9, 9], &mut inputs)?;
        let b = load("_B", [554.0, 270.0], [550, 266, 9, 9], &mut inputs)?;
        check_pair(&a, &b, &inputs)?;
        let (mut depth, mut outer, mut inner_rights) = (0usize, None, Vec::new());
        for (index, op) in a.scene.operations.iter().enumerate() {
            match op {
                ReplayOp::PushClip { rect, transform } => {
                    if depth == 0 {
                        require(outer.is_none(), "More than one depth-zero clip")?;
                        let actual = [rect.x0, rect.y0, rect.x1, rect.y1].map(f64::to_bits);
                        require(actual == [0.0_f64, 0.0, 1080.0, 720.0].map(f64::to_bits), "Unexpected outer clip")?;
                        require(transform.as_coeffs().map(f64::to_bits) == IDENTITY.map(f64::to_bits), "Transformed outer clip")?;
                        outer = Some(index);
                    } else {
                        inner_rights.push(rect.x1.to_bits());
                    }
                    depth += 1;
                }
                ReplayOp::PopClip => {
                    require(depth > 0, "Unbalanced clip pop")?;
                    depth -= 1;
                }
                _ => {}
            }
        }
        require(depth == 0, "Unbalanced captured clip stack")?;
        let outer = outer.ok_or("No depth-zero clip")?;
        require(inner_rights.contains(&1117.0_f64.to_bits()), "Expected inner right 1117 is absent")?;
        report(json!({"phase":"authenticated-inputs","a":a.info,"b":b.info,"fullScene":false}))?;
        let replay_b = replay(b.scene.width, b.scene.height, &b.scene.operations, &b.fonts.fonts)?;
        let roi_b = crop(&replay_b.image.pixels, replay_b.image.width, replay_b.image.height, b.roi)?;
        let differences_b = differences(&roi_b, &b.reference);
        report(json!({"phase":"baseline-b","differences":differences_b,"roiSha256":digest(&roi_b),
            "targetRgba":&roi_b[160..164],"replaySimd":replay_b.level,"fullScene":false}))?;
        require(roi_b == b.reference, "B baseline differs from authenticated native ROI")?;
        for (width, right) in [(1080_u32, 1080_u32), (1080, 1592), (1592, 1080), (1592, 1592)] {
            let mut operations = a.scene.operations.clone();
            if let ReplayOp::PushClip { rect, .. } = &mut operations[outer] {
                rect.x1 = f64::from(right);
            }
            let result = replay(width, a.scene.height, &operations, &a.fonts.fonts)?;
            let roi_a = crop(&result.image.pixels, result.image.width, result.image.height, a.roi)?;
            let da = differences(&roi_a, &a.reference);
            let db = differences(&roi_a, &b.reference);
            let versus_a = json!({"differingPixels":da.len(),"pixels":da});
            let versus_b = json!({"differingPixels":db.len(),"pixels":db});
            let extent = json!({"canvasWidth":width,"outerClipRight":right});
            let evidence = json!({"roiSha256":digest(&roi_a),"targetRgba":&roi_a[160..164],"vsA":versus_a,"vsB":versus_b});
            let simd = json!({"capture":a.scene.level,"replay":result.level,"referenceReplay":replay_b.level});
            report(json!({"phase":"a-extent-case","extent":extent,"evidence":evidence,"simd":simd,"fullScene":false}))?;
            if (width, right) == (1080, 1080) {
                require(roi_a == a.reference, "A baseline differs from authenticated native ROI")?;
                require(differences(&roi_a, &roi_b).len() == 1, "Baseline pair must differ at exactly one pixel")?;
                require(
                    roi_a[160..164] == [215, 226, 240, 255] && roi_b[160..164] == [214, 225, 239, 255],
                    "Unexpected baseline target colors",
                )?;
            }
        }
        Ok(())
    })();
    let postflight = postflight(&inputs);
    match (outcome, postflight) {
        (Ok(()), Ok(())) => Ok(()),
        (Err(error), Ok(())) | (Ok(()), Err(error)) => Err(error),
        (Err(error), Err(postflight)) => Err(format!("{error}; postflight: {postflight}")),
    }
}

/// Corrected-producer oracle for the authenticated pair; historical PNGs remain evidence.
#[test]
#[ignore = "requires both SHA-bound original line captures and binding manifests"]
fn saved_line_precision_pair_has_exact_overlap() -> Checked<()> {
    use saved_line_pair::{check_pair, crop, differences, load, postflight, report};

    let mut inputs = Vec::new();
    let outcome = (|| -> Checked<()> {
        let a = load("", [1066.0, 270.0], [1062, 266, 9, 9], &mut inputs)?;
        let b = load("_B", [554.0, 270.0], [550, 266, 9, 9], &mut inputs)?;
        check_pair(&a, &b, &inputs)?;
        report(json!({"phase":"authenticated-precision-inputs","a":a.info,"b":b.info,"fullScene":false}))?;

        // Borrow the submitted operations unchanged; each parent is replayed exactly once.
        let replay_a = replay(a.scene.width, a.scene.height, &a.scene.operations, &a.fonts.fonts)?;
        let roi_a = crop(&replay_a.image.pixels, replay_a.image.width, replay_a.image.height, a.roi)?;
        let replay_b = replay(b.scene.width, b.scene.height, &b.scene.operations, &b.fonts.fonts)?;
        let roi_b = crop(&replay_b.image.pixels, replay_b.image.width, replay_b.image.height, b.roi)?;
        require(roi_a.len() == 9 * 9 * 4 && roi_b.len() == 9 * 9 * 4, "Expected complete 9x9 RGBA regions")?;
        let changed_a = differences(&roi_a, &a.reference);
        let changed_b = differences(&roi_b, &b.reference);
        let pair = differences(&roi_a, &roi_b);
        report(json!({"phase":"precision-pair","fullScene":false,
            "a":{"roiSha256":digest(&roi_a),"targetRgba":&roi_a[160..164],
                "versusHistorical":{"differingPixels":changed_a.len(),"pixels":changed_a}},
            "b":{"roiSha256":digest(&roi_b),"targetRgba":&roi_b[160..164],
                "versusHistorical":{"differingPixels":changed_b.len(),"pixels":changed_b}},
            "pair":{"differingPixels":pair.len(),"pixels":pair},
            "replaySimd":{"a":replay_a.level,"b":replay_b.level},
            "omissions":{"a":a.trace["diagnostic"]["counts"],"b":b.trace["diagnostic"]["counts"]},
            "independentExactMask":59,"expectedTargetRgba":[214,225,239,255]}))?;
        require(roi_a == roi_b, "Corrected parents differ within the corresponding 9x9 RGBA regions")?;
        // Exact clipping of the captured f64 skipped-join quad independently yields mask 59.
        require(
            roi_a[160..164] == [214, 225, 239, 255] && roi_b[160..164] == [214, 225, 239, 255],
            "Corrected target differs from the independent mask-59 color",
        )?;
        Ok(())
    })();
    let postflight = postflight(&inputs);
    match (outcome, postflight) {
        (Ok(()), Ok(())) => Ok(()),
        (Err(error), Ok(())) | (Ok(()), Err(error)) => Err(error),
        (Err(error), Err(postflight)) => Err(format!("{error}; postflight: {postflight}")),
    }
}

/// Selected captured heading overlap only; neither full-scene nor workbook qualification.
#[test]
#[ignore = "requires both SHA-bound heading captures, binding manifests and the exact retained font"]
fn saved_heading_precision_pair_has_exact_overlap() -> Checked<()> {
    use saved_line_pair::{crop, differences, load_heading, postflight, report};

    let mut inputs = Vec::new();
    let outcome = (|| -> Checked<()> {
        let a = load_heading("", [579.0, 43.0], [575, 39, 9, 9], &mut inputs)?;
        let b = load_heading("_B", [67.0, 43.0], [63, 39, 9, 9], &mut inputs)?;
        require(inputs.len() == 7, "Expected seven authenticated heading inputs")?;
        require(number(&a.trace["x"])? == 0.0 && number(&b.trace["x"])? == 512.0, "Unexpected parent origins")?;
        for key in ["sheet", "y", "scale"] {
            require(a.trace[key] == b.trace[key], "Parent viewport fields disagree")?;
        }
        for key in ["x", "y"] {
            require(a.trace["diagnostic"]["target"][key] == b.trace["diagnostic"]["target"][key], "Targets differ")?;
        }
        require(a.trace["diagnostic"]["fonts"] == b.trace["diagnostic"]["fonts"], "Captured heading faces differ")?;
        report(json!({"phase":"authenticated-heading-inputs","a":a.info,"b":b.info,
            "fullScene":false,"strictWorkbookParityStillRequired":true}))?;

        // Borrow captured glyphs, normalized coordinates, paint and clip operations
        // unchanged. Each original parent is replayed once, without reshaping.
        let replay_a = replay(a.scene.width, a.scene.height, &a.scene.operations, &a.fonts.fonts)?;
        let roi_a = crop(&replay_a.image.pixels, replay_a.image.width, replay_a.image.height, a.roi)?;
        let replay_b = replay(b.scene.width, b.scene.height, &b.scene.operations, &b.fonts.fonts)?;
        let roi_b = crop(&replay_b.image.pixels, replay_b.image.width, replay_b.image.height, b.roi)?;
        require(roi_a.len() == 9 * 9 * 4 && roi_b.len() == 9 * 9 * 4, "Expected complete 9x9 RGBA regions")?;
        let changed_a = differences(&roi_a, &a.reference);
        let changed_b = differences(&roi_b, &b.reference);
        let pair = differences(&roi_a, &roi_b);
        let historical_pair = differences(&a.reference, &b.reference);
        let evidence_a = json!({"roiSha256":digest(&roi_a),"targetRgba":&roi_a[160..164],
            "versusHistorical":{"differingPixels":changed_a.len(),"pixels":changed_a}});
        let evidence_b = json!({"roiSha256":digest(&roi_b),"targetRgba":&roi_b[160..164],
            "versusHistorical":{"differingPixels":changed_b.len(),"pixels":changed_b}});
        let pair_evidence = json!({"differingPixels":pair.len(),"pixels":pair});
        let historical_evidence = json!({"differingPixels":historical_pair.len(),"pixels":historical_pair});
        let omissions = json!({"a":a.trace["diagnostic"]["counts"],"b":b.trace["diagnostic"]["counts"],
            "kindsA":a.trace["diagnostic"]["omittedKinds"],"kindsB":b.trace["diagnostic"]["omittedKinds"]});
        report(json!({"phase":"heading-precision-pair","fullScene":false,
            "strictWorkbookParityStillRequired":true,"a":evidence_a,"b":evidence_b,
            "pair":pair_evidence,"historicalPair":historical_evidence,"omissions":omissions,
            "replayArchitecture":std::env::consts::ARCH,"replaySimd":{"a":replay_a.level,"b":replay_b.level}}))?;
        require(roi_a == roi_b, "Corrected heading parents differ within corresponding 9x9 RGBA regions")?;
        Ok(())
    })();
    // Preserve postflight evidence on a failed pair or admission; never turn a
    // reference change or partial input failure into a successful comparison.
    let postflight = postflight(&inputs);
    match (outcome, postflight) {
        (Ok(()), Ok(())) => Ok(()),
        (Err(error), Ok(())) | (Ok(()), Err(error)) => Err(error),
        (Err(error), Err(postflight)) => Err(format!("{error}; postflight: {postflight}")),
    }
}

#[test]
fn disconnected_semantic_union_clip_replays_exactly_without_intersection() {
    let draw = |capture: Option<Arc<ReplayCapture>>| {
        let mut doc = PdfDoc::new_raster_region(96, 40, 1.25, 0.75, -1.5, 2.25).unwrap();
        if let Some(capture) = capture { doc.set_raster_diagnostic(capture).unwrap(); }
        let page = doc.add_page(96.0, 40.0);
        page.save(); page.clip_rect(0.0, 0.0, 80.0, 40.0);
        page.save(); page.clip_rects(&[[4.25, 3.5, 16.5, 20.0], [40.25, 3.5, 16.5, 20.0]]);
        page.fill_rect(0.0, 0.0, 80.0, 40.0, [210, 40, 50]);
        page.restore(); page.restore();
        doc.finish_raster().unwrap()
    };
    let capture = Arc::new(ReplayCapture::default());
    let plain = draw(None); let observed = draw(Some(capture.clone()));
    assert_eq!(plain.pixels, observed.pixels);
    let state = capture.state.lock().unwrap();
    assert_eq!(state.depth, 0);
    assert_eq!(state.operations.iter().filter(|op| matches!(op, ReplayOp::PushClipRects { .. })).count(), 1);
    let replayed = replay(96, 40, &state.operations, &state.fonts).unwrap().image;
    assert_eq!(observed.pixels, replayed.pixels);
    let pixel = |x: usize| &observed.pixels[(10*96+x)*4..(10*96+x+1)*4];
    assert_eq!(pixel(10), &[210,40,50,255]);
    assert_eq!(pixel(55), &[210,40,50,255]);
    assert_eq!(pixel(35), &[255,255,255,255]);
}

#[test]
fn serialized_semantic_union_clips_decode_and_replay_empty_single_and_disconnected() {
    let cases: Value = serde_json::from_str(include_str!("fixtures/semantic_union_clips.json")).unwrap();
    for case in cases.as_array().unwrap() {
        let rectangles: Vec<Rect> = array(&case["rects"]).unwrap().iter().map(|value| rectangle(value).unwrap()).collect();
        let mut trace = line_trace();
        let mut clip = json!({"depth":1,"transform":h64s(&IDENTITY)});
        if rectangles.len() == 1 { clip["rect"] = case["rects"][0].clone(); }
        else { clip["rects"] = case["rects"].clone(); }
        for event in trace["diagnostic"]["events"].as_array_mut().unwrap() {
            if event.get("clips").is_some() { event["clips"] = json!([clip.clone()]); }
        }
        // Exercise actual serialized bytes before the existing strict trace decoder.
        let serialized = serde_json::to_vec(&trace).unwrap();
        let parsed: Value = serde_json::from_slice(&serialized).unwrap();
        let scene = decode_trace(&parsed, &BoundFonts::default()).unwrap();
        let union_count = scene.operations.iter().filter(|op| matches!(op, ReplayOp::PushClipRects { .. })).count();
        assert_eq!(union_count, usize::from(rectangles.len() != 1));
        let image = replay(scene.width, scene.height, &scene.operations, &[]).unwrap().image;
        let mut doc = PdfDoc::new_raster_region(32, 24, 1.0, 1.0, 0.0, 0.0).unwrap();
        let page = doc.add_page(32.0, 24.0);
        page.save();
        let direct: Vec<[f32; 4]> = rectangles.iter().map(|r| [r.x0 as f32, r.y0 as f32,
            (r.x1-r.x0) as f32, (r.y1-r.y0) as f32]).collect();
        // Even the normalized single-rectangle case draws via the union API here.
        page.clip_rects(&direct);
        page.fill_rect(0.0, 0.0, 32.0, 24.0, [240,245,250]);
        page.polyline(&[[4.25,7.5],[25.5,15.25]], 1.5, [79,129,189], &[]);
        page.restore();
        let original = doc.finish_raster().unwrap();
        assert_eq!(image.pixels, original.pixels, "{}", case["name"]);
        let pixel = |x: usize, y: usize| &image.pixels[(y*32+x)*4..(y*32+x+1)*4];
        if rectangles.is_empty() {
            assert!(image.pixels.chunks_exact(4).all(|p| p == [255,255,255,255]), "Empty union paints nothing");
        } else {
            assert_eq!(pixel(8,4), &[240,245,250,255]);
            assert!(image.pixels.chunks_exact(4).any(|p| p == [79,129,189,255]), "Selected stroke is actually visible");
            if rectangles.len() == 2 { assert_eq!(pixel(22,4), &[240,245,250,255]); }
            else { assert_eq!(pixel(22,4), &[255,255,255,255]); }
        }
        assert_eq!(pixel(16,10), &[255,255,255,255], "Disconnected gap stays untouched");
    }
}

#[test]
fn semantic_layers_capture_and_replay_inherited_fractional_clip_and_overlapping_paints() {
    let draw=|capture:Option<Arc<ReplayCapture>>,semantic:bool| {
        let mut doc=PdfDoc::new_raster_region(32,24,1.0,1.0,0.0,0.0).unwrap();
        if let Some(c)=capture { doc.set_raster_diagnostic(c).unwrap(); }
        let p=doc.add_page(32.0,24.0);
        p.fill_rect(0.0,0.0,32.0,24.0,[0;3]);p.fill_rect(0.0,0.0,16.5,24.0,[255;3]);
        p.save();p.clip_rects(&[[1.25,1.5,29.5,20.75]]);
        if semantic { p.paint_semantic_groups(&[
            ([255;3],vec![[16.5,0.0,15.5,24.0]]),([0;3],vec![[0.0,0.0,16.5,24.0]])],|p,c| {
                p.save();p.clip_rect(2.25,2.5,27.5,18.5);
                p.fill_rect(0.0,0.0,32.0,24.0,c);p.fill_rect(0.0,0.0,32.0,24.0,c);
                p.restore();
            }); }
        // Overwrite to compare the exact inherited clip restoration against no semantic scope.
        p.fill_rect(0.0,0.0,32.0,24.0,[210,40,50]);p.restore();
        // Caller state after restore must also be ordinary and visible outside prior clip.
        p.fill_rect(0.0,23.0,32.0,1.0,[27,140,201]);doc.finish_raster().unwrap()
    };
    let capture=Arc::new(ReplayCapture::default());
    let observed=draw(Some(capture.clone()),true);assert_eq!(observed.pixels,draw(None,true).pixels);
    let state=capture.state.lock().unwrap();
    assert_eq!(state.layers,0);assert!(state.suspended_clip_ops.is_none());
    assert_eq!(state.operations.iter().filter(|o|matches!(o,ReplayOp::PushLayer{..})).count(),5);
    assert_eq!(replay(32,24,&state.operations,&state.fonts).unwrap().image.pixels,observed.pixels);
    // Interior is overwritten identically. At fractional boundary the earlier semantic paint
    // legitimately contributes, so exact restoration is qualified separately by the no-op scope test in the raster target.
    let plain=draw(None,false);assert_eq!(&observed.pixels[(10*32+10)*4..(10*32+11)*4],&plain.pixels[(10*32+10)*4..(10*32+11)*4]);
    assert_eq!(&observed.pixels[23*32*4..],&plain.pixels[23*32*4..]);
}

#[test]
fn serialized_semantic_layers_decode_and_replay_without_clipped_plus() {
    let mut trace=line_trace();let original=trace["diagnostic"]["events"].as_array().unwrap().clone();
    let start=|plus:bool,rects:Value|json!({"kind":"layer-start","rects":rects,"transform":h64s(&IDENTITY),"plus":plus,"clips":[]});
    let end=json!({"kind":"layer-end","clips":[]});
    let mut events=vec![original[0].clone(),original[1].clone(),start(false,Value::Null)];
    for (i,(lo,hi,ink)) in [(1.25,16.5,[0,0,0]),(16.5,30.75,[255,255,255])].into_iter().enumerate() {
        events.push(start(true,Value::Null));events.push(start(false,json!([h64s(&[lo,1.5,hi,22.25])])));
        let mut primitive=original[2].clone();primitive["draw"]=json!(i+2);primitive["clips"]=json!([]);
        primitive["color"]=json!([ink[0],ink[1],ink[2],255]);primitive["computedColor"]=json!(ink);
        let mut stroke=original[3].clone();stroke["draw"]=json!(i+2);stroke["clips"]=json!([]);stroke["color"]=json!(ink);
        events.extend([primitive,stroke,end.clone(),end.clone()]);
    }
    events.extend([end,original[4].clone()]);trace["diagnostic"]["events"]=json!(events);
    trace["diagnostic"]["counts"]["selectedLines"]=json!(2);trace["diagnostic"]["counts"]["selectedStrokes"]=json!(2);
    let bytes=serde_json::to_vec(&trace).unwrap();let parsed:Value=serde_json::from_slice(&bytes).unwrap();
    let scene=decode_trace(&parsed,&BoundFonts::default()).unwrap();
    let got=replay(32,24,&scene.operations,&[]).unwrap().image;
    let mut doc=PdfDoc::new_raster_region(32,24,1.0,1.0,0.0,0.0).unwrap();let p=doc.add_page(32.0,24.0);
    p.fill_rect(0.0,0.0,32.0,24.0,[240,245,250]);p.save();p.clip_rects(&[[1.25,1.5,29.5,20.75]]);
    p.paint_semantic_groups(&[([0;3],vec![[0.0,0.0,16.5,24.0]]),([255;3],vec![[16.5,0.0,15.5,24.0]])],|p,c|
        p.polyline(&[[4.25,7.5],[25.5,15.25]],1.5,c,&[]));p.restore();
    assert_eq!(got.pixels,doc.finish_raster().unwrap().pixels);
    assert!(got.pixels.chunks_exact(4).any(|px|px==[0,0,0,255]));
    let mut rejected=parsed.clone();rejected["diagnostic"]["events"][3]["rects"]=json!([h64s(&[0.0,0.0,32.0,24.0])]);
    assert!(decode_trace(&rejected,&BoundFonts::default()).is_err(),"Plus must remain unmasked");
}
