//! Exact-face shaping for a native diagram text-layout callback.
//! Face resolution and the matching Android Typeface binding belong to the request plan.
use std::{ffi::{CString, c_char}, panic::{AssertUnwindSafe, catch_unwind}, sync::{Arc, OnceLock}};
use wordcraft_fonts::FontFace;
use zfm_office_fonts::managed::Snapshot;
use sha2::{Digest, Sha256};

/// Reuse the already-linked baseline face; never bundle another font collection.
/// The app owns this scratch directory and adopts validated bytes into a leased union
/// snapshot before any layout/cache lookup. Existing files are never overwritten.
pub fn export_baseline(directory: &std::path::Path) -> Result<(), String> {
    use std::io::Write;
    let bytes = wordcraft_fonts::bundled().first().ok_or("Bundled diagram baseline unavailable")?;
    let metadata = zfm_office_fonts::managed::inspect(bytes)?;
    let sha = content_sha256(bytes);
    let name = format!("{sha}.ttf");
    let value = serde_json::json!({"version":1,"origin":"BUNDLED","file":name,
        "sha256":sha,"bytes":bytes.len(),"metadata":metadata});
    let wire = serde_json::to_vec(&value).map_err(|_| "Baseline metadata encoding failed")?;
    let mut body = std::fs::OpenOptions::new().write(true).create_new(true).open(directory.join(&name))
        .map_err(|_| "Baseline destination unavailable")?;
    body.write_all(bytes).map_err(|_| "Baseline body write failed")?;
    body.sync_all().map_err(|_| "Baseline body commit failed")?;
    let mut result = std::fs::OpenOptions::new().write(true).create_new(true).open(directory.join("baseline.json"))
        .map_err(|_| "Baseline metadata destination unavailable")?;
    result.write_all(&wire).map_err(|_| "Baseline metadata write failed")?;
    result.sync_all().map_err(|_| "Baseline metadata commit failed")?;
    Ok(())
}

pub(crate) fn content_sha256(bytes: &[u8]) -> String {
    Sha256::digest(bytes).iter().map(|byte| format!("{byte:02x}")).collect()
}

pub(crate) const MAX_LABEL_BYTES: usize = 64 * 1024;

/// One immutable identity shared with the SVG instance resolver. Every variation axis,
/// including its default, must be explicit and sorted. Neither side synthesizes a style.
#[derive(Clone, Debug, PartialEq)]
pub struct ExactFaceBinding {
    pub generation: String,
    pub alias: String,
    pub sha256: String,
    pub collection_index: u32,
    pub axes: Vec<([u8; 4], f32)>,
    pub weight: u16,
    pub italic: bool,
}

pub struct ExactDiagramFace {
    binding: ExactFaceBinding,
    alias: CString,
    face: FontFace,
    outline_x_height: OnceLock<Option<f64>>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(i32)]
pub enum MeasureError {
    InvalidArgument = 1,
    IdentityMismatch = 2,
    UnsupportedFace = 3,
    InvalidText = 4,
    MissingGlyph = 5,
    ShapingFailed = 6,
    InvalidMetrics = 7,
    Panic = 8,
    NoMatchingFace = 9,
    UnsupportedMixedDirection = 10,
    UnsupportedMixedScript = 11,
}

/// Horizontal advance and font extents in typographic points, not visible ink bounds.
/// `line_height` is ascent + descent, without an invented leading or baseline offset.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
#[repr(C)]
pub struct TextMetrics {
    pub advance_width: f64,
    pub ascent: f64,
    pub descent: f64,
    pub line_height: f64,
}

impl ExactDiagramFace {
    /// `snapshot` must come from the existing strict manifest/body admission. Retaining
    /// the admitted Arc also keeps these bytes immutable after the request plan is dropped.
    pub fn from_snapshot(snapshot: &Snapshot, binding: ExactFaceBinding) -> Result<Self, MeasureError> {
        Self::from_snapshot_with_system_style(snapshot, binding, false)
    }

    /// The plan parser admits this exception only for a matching captured public
    /// system-font/configuration tuple. Coordinates still select the exact face;
    /// configured style is selection metadata and never changes those coordinates.
    pub(crate) fn from_snapshot_with_system_style(snapshot: &Snapshot, binding: ExactFaceBinding, system_style: bool) -> Result<Self, MeasureError> {
        if binding.generation != snapshot.generation || !is_sha(&binding.generation) || !is_sha(&binding.sha256) {
            return Err(MeasureError::IdentityMismatch);
        }
        if !binding.alias.starts_with("alldoc-font-") || binding.alias.len() > 128
            || !binding.alias.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
            || !(1..=1000).contains(&binding.weight)
            || binding.axes.windows(2).any(|pair| pair[0].0 >= pair[1].0) {
            return Err(MeasureError::InvalidArgument);
        }
        let mut matching = snapshot.fonts.iter().filter(|font| font.sha256 == binding.sha256);
        let admitted = matching.next().ok_or(MeasureError::IdentityMismatch)?;
        if matching.next().is_some() { return Err(MeasureError::IdentityMismatch); }
        let face = FontFace::from_exact_bytes(Arc::clone(&admitted.bytes), binding.collection_index, &binding.axes)
            .map_err(|_| MeasureError::UnsupportedFace)?;
        if face.coords != binding.axes || (!system_style && (face.weight != f32::from(binding.weight) || face.italic != binding.italic)) {
            return Err(MeasureError::UnsupportedFace);
        }
        let alias = CString::new(binding.alias.as_bytes()).map_err(|_| MeasureError::InvalidArgument)?;
        Ok(Self { binding, alias, face, outline_x_height: OnceLock::new() })
    }

    pub fn binding(&self) -> &ExactFaceBinding { &self.binding }
    pub fn family(&self) -> &str { &self.face.family }
    pub fn intrinsic_style(&self) -> (f32, bool) { (self.face.weight, self.face.italic) }
    /// Font-instance units, not guessed line-box or baseline defaults.
    pub(crate) fn declared_typography(&self) -> Result<(f64,f64,f64,Option<f64>,Option<f64>),MeasureError> {
        let metrics = self.face.declared_typography().ok_or(MeasureError::InvalidMetrics)?;
        if ![metrics.0,metrics.1,metrics.2].into_iter().all(f64::is_finite) || metrics.0 <= 0.0
            || metrics.1 < 0.0 || metrics.2 < 0.0
            || metrics.3.is_some_and(|value| !value.is_finite()) || metrics.4.is_some_and(|value| !value.is_finite()) {
            return Err(MeasureError::InvalidMetrics);
        }
        Ok(metrics)
    }

    /// SVG x-height in unscaled primary-face units. Cache absent outlines too.
    pub(crate) fn svg_x_height(&self, declared: Option<f64>) -> Option<f64> {
        if let Some(height) = declared {
            return (height > 0.0).then_some(height);
        }
        *self.outline_x_height.get_or_init(|| {
            use wordcraft_fonts::Shape;
            // Zero is .notdef, including a failed lookup in the exact face's cmap.
            let gid = self.face.glyph_for('x');
            if gid == 0 { return None; }
            // Transient metric outline, never emitted or charged as a painted glyph.
            let path = self.checked_glyph_path(gid, 4096).ok()?;
            let bounds = path.bounding_box();
            // FlipPen uses y-down coordinates with the alphabetic baseline at zero.
            let height = -bounds.y0;
            (bounds.width() > 0.0 && bounds.height() > 0.0 && height.is_finite() && height > 0.0)
                .then_some(height)
        })
    }

    /// Shapes a single full Graphviz span. No fallback lookup, fake bold/italic, hinting,
    /// or character-by-character width estimate occurs here. The owning isolated worker
    /// remains cancellable while the shaper runs; the callback checks cancellation at
    /// both sides of this call. Android Paint equivalence is a separate rendered oracle.
    pub fn measure(&self, text: &str, point_size: f64) -> Result<TextMetrics, MeasureError> {
        self.shape_measured_text(text, point_size).map(|(_, metrics)| metrics)
    }

    pub(crate) fn shape_measured_text(&self, text: &str, point_size: f64)
        -> Result<(Vec<wordcraft_fonts::ShapedGlyph>, TextMetrics), MeasureError> {
        validate_measure_input(text, point_size)?;
        let glyphs = wordcraft_fonts::shape(&self.face, text, &[], |c| c).map_err(|_| MeasureError::ShapingFailed)?;
        let metrics = self.metrics_for(&glyphs, text.is_empty(), point_size)?;
        Ok((glyphs, metrics))
    }

    pub(crate) fn measure_ltr_run(&self, text: &str, before: &str, after: &str, point_size: f64) -> Result<TextMetrics, MeasureError> {
        self.shape_directional_run(text, before, after, false, point_size).map(|(_, metrics)| metrics)
    }

    pub(crate) fn shape_directional_run(&self, text: &str, before: &str, after: &str, rtl: bool, point_size: f64)
        -> Result<(Vec<wordcraft_fonts::ShapedGlyph>, TextMetrics), MeasureError> {
        validate_measure_input(text, point_size)?;
        if before.len().saturating_add(text.len()).saturating_add(after.len()) > MAX_LABEL_BYTES { return Err(MeasureError::InvalidText); }
        let glyphs = wordcraft_fonts::shape_run_in(&self.face, text, &[], |c| c, rtl,
            wordcraft_fonts::ShapeContext { before, after }).map_err(|_| MeasureError::ShapingFailed)?;
        let metrics = self.metrics_for(&glyphs, text.is_empty(), point_size)?;
        Ok((glyphs, metrics))
    }

    pub(crate) fn checked_glyph_path(&self, gid: u32, remaining: usize)
        -> Result<wordcraft_fonts::BezPath, wordcraft_fonts::GlyphOutlineError> {
        self.face.glyph_outline_checked(gid, remaining)
    }

    pub(crate) fn glyph_scale(&self, point_size: f64) -> f64 {
        point_size / self.face.units_per_em()
    }

    fn metrics_for(&self, glyphs: &[wordcraft_fonts::ShapedGlyph], empty: bool, point_size: f64) -> Result<TextMetrics, MeasureError> {
        if glyphs.iter().any(|glyph| glyph.gid == 0) { return Err(MeasureError::MissingGlyph); }
        if !empty && glyphs.is_empty() { return Err(MeasureError::ShapingFailed); }
        let advance = glyphs.iter().try_fold(0i64, |sum, glyph| sum.checked_add(i64::from(glyph.x_advance)))
            .ok_or(MeasureError::InvalidMetrics)?;
        let upem = self.face.units_per_em();
        let (ascent, descent) = self.face.vertical_metrics();
        if !upem.is_finite() || upem <= 0.0 { return Err(MeasureError::InvalidMetrics); }
        let scale = point_size / upem;
        let metrics = TextMetrics {
            advance_width: advance as f64 * scale,
            ascent: ascent * scale,
            descent: descent * scale,
            line_height: (ascent + descent) * scale,
        };
        if ![metrics.advance_width, metrics.ascent, metrics.descent, metrics.line_height]
            .iter().all(|value| value.is_finite() && *value >= 0.0) || metrics.line_height <= 0.0 {
            return Err(MeasureError::InvalidMetrics);
        }
        Ok(metrics)
    }
}

pub(crate) fn validate_measure_input(text: &str, point_size: f64) -> Result<(), MeasureError> {
    if !point_size.is_finite() || point_size <= 0.0 { return Err(MeasureError::InvalidArgument); }
    if text.len() > MAX_LABEL_BYTES || text.chars().any(|c| c.is_control() || matches!(c, '\u{2028}' | '\u{2029}')) {
        return Err(MeasureError::InvalidText);
    }
    Ok(())
}

fn is_sha(value: &str) -> bool {
    value.len() == 64 && value.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// Stable borrowed alias for the SVG text emitter. Null means no admitted face.
/// # Safety
/// A non-null `face` must point to a live ExactDiagramFace. The returned string is
/// borrowed from that face and must not be freed or used after the owner is dropped.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_face_alias(face: *const ExactDiagramFace) -> *const c_char {
    if face.is_null() { return std::ptr::null(); }
    unsafe { (*face).alias.as_ptr() }
}

/// Actual selected style; no lookup, fallback or synthesized attributes.
/// # Safety
/// `face` is live, and both output pointers are aligned/writable and separate from
/// each other and the face. Outputs remain untouched for a null argument.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_face_style(
    face: *const ExactDiagramFace, out_weight: *mut u32, out_italic: *mut u8,
) -> i32 {
    if face.is_null() || out_weight.is_null() || out_italic.is_null() { return MeasureError::InvalidArgument as i32; }
    let binding = unsafe { &*face }.binding();
    unsafe { out_weight.write(u32::from(binding.weight)); out_italic.write(u8::from(binding.italic)); }
    0
}

/// Returns zero on success; a typed nonzero result must abort diagram publication.
/// The output remains untouched on failure, and a Rust panic never crosses the C ABI.
/// # Safety
/// `face` is a live borrowed ExactDiagramFace, `text` points to `length` readable bytes
/// (or is null only for zero length), and `out` is writable/aligned and does not alias
/// any input. The caller keeps the face alive and checks cancellation before/after.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_measure_face(
    face: *const ExactDiagramFace, text: *const u8, length: usize, point_size: f64, out: *mut TextMetrics,
) -> i32 {
    if face.is_null() || out.is_null() || (text.is_null() && length != 0) || length > MAX_LABEL_BYTES {
        return MeasureError::InvalidArgument as i32;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = if length == 0 { &[] } else { unsafe { std::slice::from_raw_parts(text, length) } };
        let text = std::str::from_utf8(bytes).map_err(|_| MeasureError::InvalidText)?;
        unsafe { &*face }.measure(text, point_size)
    }));
    match result {
        Ok(Ok(metrics)) => { unsafe { out.write(metrics); } 0 }
        Ok(Err(error)) => error as i32,
        Err(_) => MeasureError::Panic as i32,
    }
}

#[cfg(test)]
#[path = "diagram_font_tests.rs"]
mod tests;
