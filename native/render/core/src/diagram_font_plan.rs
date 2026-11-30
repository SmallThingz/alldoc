//! Request-local family resolution over an immutable admitted face plan.
//! The SVG renderer resolves only emitted aliases, never families a second time.
use crate::diagram_fonts::{ExactDiagramFace, ExactFaceBinding, MeasureError, TextMetrics, content_sha256};
use serde_json::{Value, json};
use std::{collections::{BTreeMap, BTreeSet}, panic::{AssertUnwindSafe, catch_unwind}, sync::{Arc, Mutex}};
use zfm_office_fonts::managed::Snapshot;

const MAX_WIRE: usize = 128 * 1024;
const MAX_FACES: usize = 256;
const MAX_OBSERVATIONS: usize = 128;
pub const MAX_USAGE_BYTES: usize = 128 * 1024;
// Alias = 12-byte prefix + 64 hex; reserve quotes/comma for every admitted face.
// The fixed envelope includes two 64-byte hashes, scope, flags and field names.
const OBSERVATION_BYTES: usize = MAX_USAGE_BYTES - MAX_FACES * 79 - 512;

struct PlannedFace { face: Arc<ExactDiagramFace>, origins: Vec<String>, style_source: String }

pub struct DiagramFontPlan {
    generation: String,
    fingerprint: String,
    faces: Vec<PlannedFace>,
    families: BTreeMap<String, Vec<usize>>,
    family_aliases: BTreeMap<String, Vec<String>>,
    fallback: Vec<String>,
    bundled_sans: Option<usize>,
    observed: Mutex<Observations>,
}
#[derive(Default)]
struct Observations { rows: BTreeMap<(String, u16, bool, String), Value>, used_aliases: BTreeSet<String>, encoded_bytes: usize, truncated: bool }

pub struct ResolvedSpan { pub face: Arc<ExactDiagramFace>, pub metrics: TextMetrics, index: usize, family_match: &'static str, requested_name: Option<String> }

impl DiagramFontPlan {
    pub fn fingerprint(&self) -> &str { &self.fingerprint }
    /// App-owned arguments only, captured before Graphviz is entered. No document
    /// path, directory scan or mutable family registry is consulted by callbacks.
    pub fn from_worker_environment() -> Result<Self, String> {
        use std::io::Read;
        let path = std::env::var_os("ALLDOC_DIAGRAM_FONT_PLAN").ok_or("Diagram font plan is unavailable")?;
        let snapshot = zfm_office_fonts::managed::snapshot().ok_or("Diagram font snapshot was not admitted")?;
        let file = std::fs::File::open(path).map_err(|_| "Diagram font plan cannot be opened")?;
        let mut bytes = Vec::new();
        file.take(MAX_WIRE as u64 + 1).read_to_end(&mut bytes).map_err(|_| "Diagram font plan read failed")?;
        Self::from_envelope(snapshot, &bytes)
    }

    pub fn from_envelope(snapshot: &Snapshot, wire: &[u8]) -> Result<Self, String> {
        if wire.len() > MAX_WIRE { return Err("Diagram font plan exceeds supported size".into()); }
        let envelope: Value = serde_json::from_slice(wire).map_err(|_| "Invalid diagram font envelope")?;
        keys(&envelope, &["version", "fingerprint", "payload"])?;
        version(&envelope)?;
        let payload = string(&envelope, "payload")?;
        let fingerprint = string(&envelope, "fingerprint")?;
        if payload.len() > MAX_WIRE || fingerprint != content_sha256(payload.as_bytes()) {
            return Err("Diagram font plan identity mismatch".into());
        }
        let value: Value = serde_json::from_str(payload).map_err(|_| "Invalid diagram font payload")?;
        keys(&value, &["version", "generation", "selectionPolicy", "fallbackFamilies", "familyAliases", "faces"])?;
        version(&value)?;
        if string(&value, "generation")? != snapshot.generation {
            return Err("Diagram font generation mismatch".into());
        }
        let prefer_bundled_sans = match string(&value, "selectionPolicy")? {
            "css-real-face-v1" => false,
            "css-real-face-v2" => true,
            _ => return Err("Diagram font selection policy mismatch".into()),
        };
        let face_values = array(&value, "faces")?;
        if face_values.is_empty() || face_values.len() > MAX_FACES { return Err("Diagram font face count unsupported".into()); }
        let mut faces = Vec::with_capacity(face_values.len());
        let mut families: BTreeMap<String, Vec<usize>> = BTreeMap::new();
        let mut aliases = BTreeSet::new();
        for entry in face_values {
            if entry.get("systemInstance").is_some() {
                keys(entry, &["alias", "sha256", "collectionIndex", "family", "weight", "italic", "axes", "origins", "systemInstance"])?;
            } else {
                keys(entry, &["alias", "sha256", "collectionIndex", "family", "weight", "italic", "axes", "origins"])?;
            }
            let alias = string(entry, "alias")?;
            let suffix = alias.strip_prefix("alldoc-font-").ok_or("Invalid diagram font alias")?;
            if suffix.len() != 64 || !suffix.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
                || !aliases.insert(alias.to_string()) { return Err("Invalid or duplicate diagram font alias".into()); }
            let weight = integer(entry, "weight")?;
            if !(1..=1000).contains(&weight) { return Err("Invalid diagram font weight".into()); }
            let index = u32::try_from(integer(entry, "collectionIndex")?).map_err(|_| "Invalid diagram face index")?;
            let italic = entry.get("italic").and_then(Value::as_bool).ok_or("Invalid diagram font style")?;
            let mut axes = Vec::new();
            for axis in array(entry, "axes")? {
                if axes.len() == 64 { return Err("Too many diagram font axes".into()); }
                keys(axis, &["tag", "value"])?;
                let tag: [u8; 4] = string(axis, "tag")?.as_bytes().try_into().map_err(|_| "Invalid diagram axis tag")?;
                if !tag.iter().all(|b| (32..=126).contains(b)) { return Err("Invalid diagram axis tag".into()); }
                let raw = axis.get("value").and_then(Value::as_f64).ok_or("Invalid diagram axis value")?;
                let number = raw as f32;
                if !raw.is_finite() || !number.is_finite() { return Err("Invalid diagram axis value".into()); }
                axes.push((tag, number));
            }
            let origins: Vec<String> = array(entry, "origins")?.iter().map(|v| {
                let origin = v.as_str().ok_or("Invalid diagram font origin")?;
                if !matches!(origin, "BUNDLED" | "MANAGED" | "SYSTEM") { return Err("Invalid diagram font origin"); }
                Ok(origin.to_string())
            }).collect::<Result<_, &str>>()?;
            if origins.is_empty() || origins.windows(2).any(|p| p[0] >= p[1]) { return Err("Invalid diagram font origins".into()); }
            let style_source = if let Some(instance) = entry.get("systemInstance") {
                keys(instance, &["source", "collectionIndex", "weight", "italic", "axes"])?;
                let source = string(instance, "source")?;
                if !origins.iter().any(|s| s == "SYSTEM") || !matches!(source, "ANDROID_SYSTEM_FONTS" | "ANDROID_FONT_CONFIG")
                    || ["collectionIndex", "weight", "italic", "axes"].iter().any(|key| instance.get(*key) != entry.get(*key)) {
                    return Err("Configured system font tuple does not match its admitted face".into());
                }
                source
            } else { "FONT_METADATA" };
            let binding = ExactFaceBinding { generation: snapshot.generation.clone(), alias: alias.into(),
                sha256: string(entry, "sha256")?.into(), collection_index: index, axes, weight: weight as u16, italic };
            let face = ExactDiagramFace::from_snapshot_with_system_style(snapshot, binding, style_source != "FONT_METADATA")
                .map_err(|e| format!("Diagram face admission failed: {e:?}"))?;
            if string(entry, "family")? != face.family() { return Err("Diagram font family metadata mismatch".into()); }
            let family = normalize_family(face.family()).ok_or("Invalid diagram font family")?;
            families.entry(family).or_default().push(faces.len());
            faces.push(PlannedFace { face: Arc::new(face), origins, style_source: style_source.into() });
        }
        let mut family_aliases = BTreeMap::new();
        for alias in array(&value, "familyAliases")? {
            keys(alias, &["name", "targets"])?;
            let name = normalize_family(string(alias, "name")?).ok_or("Invalid diagram family alias")?;
            let targets = family_list(array(alias, "targets")?, &families)?;
            if targets.is_empty() || family_aliases.insert(name, targets).is_some() { return Err("Duplicate or empty family alias".into()); }
        }
        let fallback = family_list(array(&value, "fallbackFamilies")?, &families)?;
        if fallback.is_empty() { return Err("Diagram fallback families are unavailable".into()); }
        let bundled_sans = if prefer_bundled_sans {
            Some(faces.iter().position(|entry| {
                let binding = entry.face.binding();
                entry.face.family() == wordcraft_fonts::FALLBACK_FAMILY && binding.weight == 400 && !binding.italic
                    && entry.origins.iter().any(|origin| origin == "BUNDLED")
            }).ok_or("The bundled sans-serif baseline is unavailable")?)
        } else {
            None
        };
        Ok(Self { generation: snapshot.generation.clone(), fingerprint: fingerprint.into(), faces, families,
            family_aliases, fallback, bundled_sans, observed: Mutex::new(Observations::default()) })
    }

    /// Choose one actual face for a whole span. If that face lacks glyphs, only the
    /// explicit ordered fallback families are considered; mixed-face shaping is not
    /// invented. This strict entry point keeps the requested slant and reports real weight differences.
    pub fn resolve_span(&self, requested: &str, weight: u16, italic: bool, text: &str, size: f64) -> Result<ResolvedSpan, MeasureError> {
        let span = self.choose_span(requested, weight, italic, text, size)?;
        self.record_spans(requested, weight, italic, std::iter::once(&span))?;
        Ok(span)
    }

    /// Candidate probing must not publish usage before the complete layout succeeds.
    pub(crate) fn choose_span(&self, requested: &str, weight: u16, italic: bool, text: &str, size: f64) -> Result<ResolvedSpan, MeasureError> {
        self.choose_span_with(requested, weight, italic, |face| face.measure(text, size))
    }

    pub(crate) fn choose_span_with(&self, requested: &str, weight: u16, italic: bool,
        measure: impl FnMut(&ExactDiagramFace) -> Result<TextMetrics, MeasureError>) -> Result<ResolvedSpan, MeasureError> {
        self.choose_font_stack_with(&[(requested, false)], weight, italic, false, measure)
    }

    /// Explicit CSS families are tried in order before the captured fallback list.
    /// A generic keyword can prefer the bundled sans without displacing an authored family.
    /// Captured Mermaid may retry with upright only after the whole requested-slant pass.
    pub(crate) fn choose_font_stack_with(&self, requested: &[(&str, bool)], weight: u16, italic: bool,
        allow_upright_fallback: bool,
        mut measure: impl FnMut(&ExactDiagramFace) -> Result<TextMetrics, MeasureError>) -> Result<ResolvedSpan, MeasureError> {
        if requested.is_empty() || !(1..=1000).contains(&weight) { return Err(MeasureError::InvalidArgument); }
        let mut ordered = Vec::new();
        let mut first_generic_is_sans = None;
        for &(raw, generic) in requested {
            let name = normalize_family(raw).ok_or(MeasureError::InvalidArgument)?;
            if generic && first_generic_is_sans.is_none() {
                first_generic_is_sans = Some(name == "sans-serif");
            }
            if self.families.contains_key(&name) { ordered.push((name.clone(), "EXACT_NAME", Some(raw.to_owned()))); }
            if let Some(targets) = self.family_aliases.get(&name) {
                ordered.extend(targets.iter().cloned().map(|name| (name, "ALIAS", Some(raw.to_owned()))));
            }
        }
        let rank = |index: usize| {
            let binding = self.faces[index].face.binding();
            (weight_rank(weight, binding.weight), &binding.sha256, binding.collection_index, &binding.alias)
        };
        let mut visited = BTreeSet::new();
        let mut missing = false;
        let mut measure_candidate = |index: usize, family_match: &'static str, requested_name: Option<&str>| {
            if !visited.insert(index) { return Ok(None); }
            let chosen = &self.faces[index];
            let metrics = match measure(&chosen.face) {
                Ok(metrics) => metrics,
                Err(MeasureError::MissingGlyph) => { missing = true; return Ok(None); }
                Err(error) => return Err(error),
            };
            Ok(Some(ResolvedSpan { face: Arc::clone(&chosen.face), metrics, index, family_match,
                requested_name: requested_name.map(str::to_owned) }))
        };
        for candidate_italic in std::iter::once(italic).chain((italic && allow_upright_fallback).then_some(false)) {
            let substitute_slant = candidate_italic != italic;
            let real_upright = |index: usize| !self.faces[index].face.intrinsic_style().1;
            let family_face = |name: &str| self.families[name].iter().copied()
                .filter(|&index| self.faces[index].face.binding().italic == candidate_italic
                    && (!substitute_slant || real_upright(index)))
                .min_by_key(|&index| rank(index));
            let explicit = ordered.iter().filter_map(|(family, family_match, requested_name)| {
                family_face(family).map(|index| (index, *family_match, requested_name.as_deref()))
            });
            let bundled = self.bundled_sans.filter(|&index| first_generic_is_sans == Some(true) && weight == 400
                && !candidate_italic && (!substitute_slant || real_upright(index)))
                .map(|index| (index, "SUBSTITUTE", None));
            let fallback = self.fallback.iter().filter_map(|family| {
                family_face(family).map(|index| (index, "SUBSTITUTE", None))
            });
            for (index, family_match, requested_name) in explicit.chain(bundled).chain(fallback) {
                if let Some(span) = measure_candidate(index, family_match, requested_name)? { return Ok(span); }
            }
            if candidate_italic && allow_upright_fallback {
                // Preserve all previous CSS-ranked successes. Only after those fail, a
                // different-weight intrinsic italic can supply glyphs before real upright.
                let explicit = ordered.iter().map(|(family, family_match, requested_name)| {
                    (family.as_str(), *family_match, requested_name.as_deref())
                });
                let fallback = self.fallback.iter().map(|family| (family.as_str(), "SUBSTITUTE", None));
                for (family, family_match, requested_name) in explicit.chain(fallback) {
                    let mut alternatives: Vec<_> = self.families[family].iter().copied().filter(|&index| {
                        let face = &self.faces[index].face;
                        face.binding().italic && face.intrinsic_style().1
                    }).collect();
                    alternatives.sort_unstable_by_key(|&index| rank(index));
                    for index in alternatives {
                        if let Some(span) = measure_candidate(index, family_match, requested_name)? { return Ok(span); }
                    }
                }
            }
        }
        Err(if missing { MeasureError::MissingGlyph } else { MeasureError::NoMatchingFace })
    }

    pub(crate) fn record_spans<'a>(&self, requested: &str, weight: u16, italic: bool,
        spans: impl IntoIterator<Item = &'a ResolvedSpan>) -> Result<(), MeasureError> {
        let mut pending = BTreeMap::new();
        for span in spans {
            // A named CSS-stack alternative is a real requested family, not the
            // comma-delimited stack mislabeled as an exact family name.
            let requested=span.requested_name.as_deref().unwrap_or(requested);
            let chosen = &self.faces[span.index];
            let binding = chosen.face.binding();
            let key = (requested.to_string(), weight, italic, binding.alias.clone());
            if !pending.contains_key(&key) {
                let (intrinsic_weight, intrinsic_italic) = chosen.face.intrinsic_style();
                let row = json!({"requestedFamily":requested,"requestedWeight":weight,"requestedItalic":italic,
                    "alias":binding.alias,"resolvedFamily":chosen.face.family(),"resolvedWeight":binding.weight,
                    "resolvedItalic":binding.italic,"familyMatch":span.family_match,
                    "faceMatch":match (binding.weight == weight, binding.italic == italic) {
                        (true, true) => "EXACT_ATTRIBUTES",
                        (false, true) => "DIFFERENT_REAL_WEIGHT",
                        (true, false) => "DIFFERENT_REAL_SLANT",
                        (false, false) => "DIFFERENT_REAL_WEIGHT_AND_SLANT",
                    },
                    "syntheticBold":false,"syntheticItalic":false,"origins":chosen.origins,
                    "styleSource":chosen.style_source,"intrinsicWeight":intrinsic_weight,"intrinsicItalic":intrinsic_italic});
                let encoded = serde_json::to_vec(&row).map_err(|_| MeasureError::InvalidMetrics)?;
                pending.insert(key, (row, encoded.len() + 1));
            }
        }
        let mut observed = self.observed.lock().unwrap_or_else(|e| e.into_inner());
        for (key, (row, size)) in pending {
            // Alias completeness is independent of the bounded diagnostic rows.
            observed.used_aliases.insert(key.3.clone());
            if !observed.rows.contains_key(&key) {
                if observed.rows.len() < MAX_OBSERVATIONS && size <= OBSERVATION_BYTES.saturating_sub(observed.encoded_bytes) {
                    observed.encoded_bytes += size;
                    observed.rows.insert(key, row);
                } else { observed.truncated = true; }
            }
        }
        Ok(())
    }

    /// Observed successful spans only; never a full-document or glyph-fallback inventory.
    pub fn usage(&self) -> Value {
        let observed = self.observed.lock().unwrap_or_else(|e| e.into_inner());
        json!({"version":1,"generation":self.generation,"planFingerprint":self.fingerprint,
            "scope":"OBSERVED_DIAGRAM_SPANS","truncated":observed.truncated,
            "usedAliases":observed.used_aliases,
            "observations":observed.rows.values().collect::<Vec<_>>()})
    }

    /// Final common-result admission, after successful Graphviz cleanup. Alias
    /// completeness is mandatory; an unexpected envelope growth fails publication.
    pub fn checked_usage(&self) -> Result<Value, String> {
        let value = self.usage();
        let wire = serde_json::to_vec(&value).map_err(|_| "Diagram font usage encoding failed")?;
        if wire.len() > MAX_USAGE_BYTES { return Err("Diagram font usage exceeds supported size".into()); }
        Ok(value)
    }
}

fn weight_rank(requested: u16, actual: u16) -> (u8, u16) {
    if requested < 400 {
        if actual <= requested { (0, requested - actual) } else { (1, actual - requested) }
    } else if requested <= 500 {
        if actual >= requested && actual <= 500 { (0, actual - requested) }
        else if actual < requested { (1, requested - actual) } else { (2, actual - 500) }
    } else if actual >= requested { (0, actual - requested) } else { (1, requested - actual) }
}
fn normalize_family(value: &str) -> Option<String> {
    if value.is_empty() || value.len() > 512 || value.chars().any(char::is_control) { return None; }
    let normalized = value.trim().to_lowercase();
    (!normalized.is_empty()).then_some(normalized)
}
fn family_list(values: &[Value], families: &BTreeMap<String, Vec<usize>>) -> Result<Vec<String>, String> {
    let mut result = Vec::new();
    for value in values {
        let family = normalize_family(value.as_str().ok_or("Invalid diagram family")?).ok_or("Invalid diagram family")?;
        if !families.contains_key(&family) || result.contains(&family) { return Err("Unavailable or duplicate diagram family".into()); }
        result.push(family);
    }
    Ok(result)
}
fn keys(value: &Value, expected: &[&str]) -> Result<(), String> {
    let map = value.as_object().ok_or("Diagram font object required")?;
    if map.len() != expected.len() || expected.iter().any(|key| !map.contains_key(*key)) { return Err("Unknown or missing diagram font field".into()); }
    Ok(())
}
fn version(value: &Value) -> Result<(), String> {
    if integer(value, "version")? != 1 { return Err("Unsupported diagram font plan version".into()); } Ok(())
}
fn string<'a>(value: &'a Value, key: &str) -> Result<&'a str, String> {
    value.get(key).and_then(Value::as_str).ok_or_else(|| format!("Diagram font field {key} must be text"))
}
fn integer(value: &Value, key: &str) -> Result<u64, String> {
    value.get(key).and_then(Value::as_u64).ok_or_else(|| format!("Diagram font field {key} must be an unsigned integer"))
}
fn array<'a>(value: &'a Value, key: &str) -> Result<&'a Vec<Value>, String> {
    value.get(key).and_then(Value::as_array).ok_or_else(|| format!("Diagram font field {key} must be an array"))
}

/// # Safety
/// Plan and input pointers are valid for this call; outputs are writable, aligned,
/// separate from inputs and each other. Null text is valid only for length zero.
/// The returned face owns one Arc reference; release it exactly once after all
/// Graphviz span/emitter/cleanup uses. Check worker cancellation around this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_resolve_span(
    plan: *const DiagramFontPlan, family: *const u8, family_length: usize, weight: u32, italic: u8,
    text: *const u8, text_length: usize, point_size: f64,
    out_face: *mut *const ExactDiagramFace, out_metrics: *mut TextMetrics,
) -> i32 {
    if plan.is_null() || family.is_null() || family_length > 512 || italic > 1 || !(1..=1000).contains(&weight)
        || (text.is_null() && text_length != 0) || text_length > 64 * 1024 || out_face.is_null() || out_metrics.is_null() {
        return MeasureError::InvalidArgument as i32;
    }
    let result = catch_unwind(AssertUnwindSafe(|| {
        let family = std::str::from_utf8(unsafe { std::slice::from_raw_parts(family, family_length) }).map_err(|_| MeasureError::InvalidText)?;
        let bytes = if text_length == 0 { &[] } else { unsafe { std::slice::from_raw_parts(text, text_length) } };
        let text = std::str::from_utf8(bytes).map_err(|_| MeasureError::InvalidText)?;
        unsafe { &*plan }.resolve_span(family, weight as u16, italic == 1, text, point_size)
    }));
    match result {
        Ok(Ok(resolved)) => {
            unsafe { out_metrics.write(resolved.metrics); out_face.write(Arc::into_raw(resolved.face)); } 0
        }
        Ok(Err(error)) => error as i32,
        Err(_) => MeasureError::Panic as i32,
    }
}

/// # Safety
/// `face` is an owned Arc reference returned by resolve_span (or retained here),
/// still live. Never call this for an independently boxed/borrowed ExactDiagramFace.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_retain_face(face: *const ExactDiagramFace) {
    if !face.is_null() { unsafe { Arc::increment_strong_count(face); } }
}
/// # Safety
/// Release exactly one owned reference, after its final use; see retain_face.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn alldoc_diagram_release_face(face: *const ExactDiagramFace) {
    if !face.is_null() { drop(unsafe { Arc::from_raw(face) }); }
}

#[cfg(test)]
#[path = "diagram_font_plan_tests.rs"]
mod tests;
