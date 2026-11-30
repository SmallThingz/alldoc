//! Immutable, app-owned font snapshots for one isolated Office worker.
//! Call configure once before any layout. No recursive discovery or document paths.
use sha2::{Digest, Sha256};
use skrifa::{MetadataProvider, raw::{FileRef, TableProvider}, string::StringId};
use std::{collections::{BTreeMap, BTreeSet}, fs::File, io::Read, path::Path, sync::{Arc, Mutex, OnceLock}};
use serde_json::{Value, json};

pub const MAX_FONT_BYTES: usize = 32 << 20;
const MAX_FACES: u32 = 16;
const MAX_SNAPSHOT_BYTES: u64 = 128 << 20;
const MAX_MANIFEST_BYTES: usize = 128 << 10;
const MAX_REPORT_BYTES: usize = 256 << 10;
const MAX_OBSERVATIONS: usize = 128;
// Covers the fixed JSON envelope, the 64-byte generation and array delimiters.
const REPORT_ENVELOPE_BYTES: usize = 256;

#[derive(Clone, Debug)]
pub struct ManagedFont { pub sha256: String, pub bytes: Arc<Vec<u8>> }
#[derive(Clone, Debug, Default)]
pub struct Snapshot { pub generation: String, pub fonts: Vec<ManagedFont> }
static SNAPSHOT: OnceLock<Snapshot> = OnceLock::new();

fn read_bounded(path: &Path, limit: usize) -> Result<Vec<u8>, String> {
    let metadata = std::fs::symlink_metadata(path).map_err(|_| "Font file unavailable")?;
    if !metadata.file_type().is_file() || metadata.len() == 0 || metadata.len() > limit as u64 {
        return Err("Font file exceeds supported size or type".into());
    }
    let file = File::open(path).map_err(|_| "Font file unavailable")?;
    let opened = file.metadata().map_err(|_| "Font file unavailable")?;
    if !opened.is_file() || opened.len() != metadata.len() { return Err("Font file changed".into()); }
    let mut bytes = Vec::with_capacity(opened.len() as usize);
    file.take(limit as u64 + 1).read_to_end(&mut bytes).map_err(|_| "Font read failed")?;
    if bytes.len() != opened.len() as usize || bytes.len() > limit { return Err("Font file changed".into()); }
    Ok(bytes)
}
fn hex(bytes: &[u8]) -> String { bytes.iter().map(|b| format!("{b:02x}")).collect() }
fn digest(bytes: &[u8]) -> String { hex(&Sha256::digest(bytes)) }
fn is_sha(value: &str) -> bool { value.len() == 64 && value.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) }
fn label(font: &skrifa::FontRef<'_>, preferred: StringId, fallback: StringId) -> Option<String> {
    [preferred, fallback].into_iter().find_map(|id| font.localized_strings(id).english_or_first().map(|s| s.to_string()))
        .filter(|s| !s.trim().is_empty() && s.encode_utf16().count() <= 4096 && !s.chars().any(char::is_control))
}

/// Same OpenType parser/outline implementation as Word and Deck, with no font substitution.
pub fn inspect(bytes: &[u8]) -> Result<Value, String> {
    if bytes.is_empty() || bytes.len() > MAX_FONT_BYTES { return Err("Font exceeds supported size".into()); }
    let format = match bytes.get(..4) {
        Some(b"OTTO") => "OTF", Some(b"ttcf") => "TTC",
        Some([0, 1, 0, 0]) | Some(b"true") => "TTF",
        _ => return Err("Use an OpenType, TrueType or TrueType collection font".into()),
    };
    let file = FileRef::new(bytes).map_err(|_| "Invalid font directory")?;
    let count = match &file { FileRef::Font(_) => 1, FileRef::Collection(c) => c.len() };
    if count == 0 || count > MAX_FACES { return Err("Font collection exceeds 16 faces".into()); }
    let mut faces = Vec::new();
    for index in 0..count {
        let font = match &file {
            FileRef::Font(f) => f.clone(),
            FileRef::Collection(c) => c.get(index).map_err(|_| "Invalid font face")?,
        };
        let family = label(&font, StringId::TYPOGRAPHIC_FAMILY_NAME, StringId::FAMILY_NAME).ok_or("Font family unavailable")?;
        let subfamily = label(&font, StringId::TYPOGRAPHIC_SUBFAMILY_NAME, StringId::SUBFAMILY_NAME).unwrap_or_else(|| "Regular".into());
        if font.charmap().mappings().next().is_none() || font.outline_glyphs().format().is_none() {
            return Err("Font has no supported character outlines".into());
        }
        let os2 = font.os2().map_err(|_| "Font weight/style unavailable")?;
        let weight = os2.us_weight_class();
        if !(1..=1000).contains(&weight) { return Err("Invalid font weight".into()); }
        let italic = os2.fs_selection().bits() & 1 != 0;
        let mut axes = Vec::new();
        for axis in font.axes().iter() {
            if axes.len() == 64 { return Err("Font has too many variation axes".into()); }
            let tag = String::from_utf8(axis.tag().to_be_bytes().to_vec()).map_err(|_| "Invalid variation tag")?;
            let (min, default, max) = (axis.min_value(), axis.default_value(), axis.max_value());
            if !tag.bytes().all(|b| (32..=126).contains(&b)) || ![min, default, max].iter().all(|v| v.is_finite()) || min > default || default > max {
                return Err("Invalid font variation axis".into());
            }
            axes.push(json!({"tag":tag,"minimum":min,"default":default,"maximum":max}));
        }
        faces.push(json!({"family":family,"subfamily":subfamily,"weight":weight,"italic":italic,"collectionIndex":index,"axes":axes}));
    }
    Ok(json!({"version":1,"format":format,"faces":faces}))
}

pub fn inspect_file(path: &Path) -> Result<Value, String> { inspect(&read_bounded(path, MAX_FONT_BYTES)?) }

/// Validate the strict store manifest and every body before publishing any face.
pub fn load_snapshot(manifest: &Path, expected: &str) -> Result<Snapshot, String> {
    if !is_sha(expected) { return Err("Invalid font generation".into()); }
    let wire = read_bounded(manifest, MAX_MANIFEST_BYTES)?;
    let text = std::str::from_utf8(&wire).map_err(|_| "Invalid font manifest")?;
    if !text.is_ascii() || !text.ends_with('\n') { return Err("Invalid font manifest encoding".into()); }
    let mut lines = text.lines();
    if lines.next() != Some("ALLDOC-FONTS\t1") || lines.next() != Some(expected) { return Err("Font manifest generation mismatch".into()); }
    let parent = manifest.parent().ok_or("Font snapshot directory unavailable")?;
    let mut fonts = Vec::new();
    let mut previous = String::new();
    let mut total = 0u64;
    let mut generation = Sha256::new();
    for line in lines {
        let fields: Vec<_> = line.split('\t').collect();
        if fields.len() != 3 || !is_sha(fields[0]) || fields[0] <= previous.as_str() { return Err("Invalid font manifest entry".into()); }
        let size: u64 = fields[1].parse().map_err(|_| "Invalid font byte count")?;
        if size == 0 || size > MAX_FONT_BYTES as u64 { return Err("Font file exceeds supported size".into()); }
        total = total.checked_add(size).ok_or("Font snapshot size overflow")?;
        if total > MAX_SNAPSHOT_BYTES { return Err("Font snapshot exceeds 128 MiB".into()); }
        let extension = fields[2].strip_prefix(fields[0]).ok_or("Font filename does not match content")?;
        if !matches!(extension, ".ttf" | ".otf" | ".ttc") { return Err("Invalid font filename".into()); }
        let bytes = read_bounded(&parent.join(fields[2]), MAX_FONT_BYTES)?;
        if bytes.len() as u64 != size || digest(&bytes) != fields[0] { return Err("Font body identity mismatch".into()); }
        let inspected = inspect(&bytes)?;
        let actual_extension = match inspected["format"].as_str() { Some("TTF") => ".ttf", Some("OTF") => ".otf", _ => ".ttc" };
        if extension != actual_extension { return Err("Font extension differs from format".into()); }
        generation.update(fields[0].as_bytes()); generation.update(b"\n");
        previous = fields[0].to_string();
        fonts.push(ManagedFont { sha256: fields[0].to_string(), bytes: Arc::new(bytes) });
    }
    if hex(&generation.finalize()) != expected { return Err("Font set identity mismatch".into()); }
    Ok(Snapshot { generation: expected.to_string(), fonts })
}

/// The caller starts a new process for each immutable generation; no global mutation/reload.
pub fn configure(manifest: Option<&Path>, generation: Option<&str>) -> Result<(), String> {
    let snapshot = match (manifest, generation) {
        (Some(path), Some(generation)) => load_snapshot(path, generation)?,
        (None, None) => Snapshot { generation: digest(&[]), fonts: Vec::new() },
        _ => return Err("Incomplete font snapshot arguments".into()),
    };
    SNAPSHOT.set(snapshot).map_err(|_| "Font worker already configured".into())
}
pub fn snapshot() -> Option<&'static Snapshot> { SNAPSHOT.get() }

#[derive(Clone, Default)]
struct Observed {
    entries: BTreeMap<String, Value>, hashes: BTreeMap<(usize, usize), String>,
    face_fvar: BTreeMap<(String, u32), Option<bool>>,
    entry_bytes: usize, truncated: bool,
}
fn face_has_fvar(bytes: &[u8], index: u32) -> Option<bool> {
    let face = skrifa::FontRef::from_index(bytes, index).ok()?;
    let tag = skrifa::Tag::new(b"fvar");
    let declared = face.table_directory().table_records().iter().any(|record| record.tag.get() == tag);
    if declared { face.fvar().ok().map(|_| true) } else { Some(false) }
}
impl Observed {
    fn matched_fvar(&mut self, hash: &str, bytes: &[u8], index: u32) -> Option<bool> {
        let key = (hash.to_owned(), index);
        if let Some(value) = self.face_fvar.get(&key) { return *value; }
        if self.face_fvar.len() >= MAX_OBSERVATIONS { return None; }
        let value = face_has_fvar(bytes, index);
        self.face_fvar.insert(key, value);
        value
    }

    fn insert(&mut self, key: String, entry: Value) {
        if self.entries.contains_key(&key) { return; }
        if self.entries.len() == MAX_OBSERVATIONS { self.truncated = true; return; }
        let Ok(encoded) = serde_json::to_vec(&entry) else { self.truncated = true; return; };
        let next_bytes = self.entry_bytes + encoded.len() + usize::from(!self.entries.is_empty());
        if next_bytes > MAX_REPORT_BYTES - REPORT_ENVELOPE_BYTES { self.truncated = true; return; }
        self.entry_bytes = next_bytes;
        self.entries.insert(key, entry);
    }
}
static OBSERVED: OnceLock<Mutex<Observed>> = OnceLock::new();
static EMBEDDED: OnceLock<Mutex<BTreeSet<String>>> = OnceLock::new();

fn observed_origin(embedded: bool, managed: bool, bundled: bool) -> &'static str {
    // Hash equality establishes matching bytes, not which of two registrations won.
    match (embedded, managed, bundled) {
        (true, false, false) => "EMBEDDED",
        (false, true, false) => "MANAGED",
        (false, false, true) => "BUNDLED",
        _ => "UNKNOWN",
    }
}

/// Called for the actual embedded bodies admitted before layout, not font-table names alone.
pub fn note_embedded(bytes: &[u8]) {
    EMBEDDED.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner()).insert(digest(bytes));
}

/// Records the actual primary face selected by an engine, not glyph fallback inventory.
pub fn record(requested: &str, weight: u16, italic: bool, actual: &str, style: &str,
    actual_weight: f32, actual_italic: bool, bytes: &[u8], index: u32, synth_bold: Option<bool>, synth_italic: Option<bool>,
    bundled: bool, family_match: &str) {
    let Some(snapshot) = snapshot() else { return };
    let mut observed = OBSERVED.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner());
    record_into(&mut observed, snapshot, requested, weight, italic, actual, style, actual_weight, actual_italic, bytes, index, synth_bold, synth_italic, bundled, family_match);
}

fn record_into(observed: &mut Observed, snapshot: &Snapshot, requested: &str, weight: u16, italic: bool, actual: &str, style: &str,
    actual_weight: f32, actual_italic: bool, bytes: &[u8], index: u32, synth_bold: Option<bool>, synth_italic: Option<bool>,
    bundled: bool, family_match: &str) {
    if [requested, actual, style].iter().any(|s| s.encode_utf16().count() > 4096 || s.chars().any(char::is_control)) {
        observed.truncated = true; return;
    }
    let identity = (bytes.as_ptr() as usize, bytes.len());
    if observed.hashes.len() == MAX_OBSERVATIONS && !observed.hashes.contains_key(&identity) {
        observed.truncated = true; return;
    }
    let hash = observed.hashes.entry(identity).or_insert_with(|| digest(bytes)).clone();
    let embedded = EMBEDDED.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner()).contains(&hash);
    let origin = observed_origin(embedded, snapshot.fonts.iter().any(|f| f.sha256 == hash), bundled);
    let attributes = (actual_weight - weight as f32).abs() <= 0.5 && actual_italic == italic;
    let face_match = if !attributes || synth_bold == Some(true) || synth_italic == Some(true) { "SYNTHESIZED_OR_DIFFERENT" }
        else if synth_bold == Some(false) && synth_italic == Some(false) { "EXACT_ATTRIBUTES" } else { "UNKNOWN" };
    let key = format!("{requested}\0{weight}\0{italic}\0{hash}\0{index}\0{actual}\0{style}\0{origin}\0{family_match}\0{face_match}");
    if observed.entries.contains_key(&key) { return; }
    let has_fvar = observed.matched_fvar(&hash, bytes, index);
    observed.insert(key, json!({"hasFvar":has_fvar,"requestedFamily":requested,"requestedWeight":weight,"requestedItalic":italic,
        "resolvedFamily":actual,"resolvedStyle":style,"resolvedWeight":actual_weight,"resolvedItalic":actual_italic,
        "sha256":hash,"collectionIndex":index,"synthesizedBold":synth_bold,"synthesizedItalic":synth_italic,
        "origin":origin,"familyMatch":family_match,"faceMatch":face_match}));
}

#[derive(Clone)]
pub enum DeckFontBytes {
    Static(&'static [u8]),
    Owned(Arc<Vec<u8>>),
}

impl DeckFontBytes {
    fn bytes(&self) -> &[u8] {
        match self {
            Self::Static(bytes) => bytes,
            Self::Owned(bytes) => bytes.as_slice(),
        }
    }
}

#[derive(Clone, Default)]
struct ReaderObserved {
    observed: Observed,
    pins: BTreeMap<(usize, usize), DeckFontBytes>,
}

impl ReaderObserved {
    fn record(&mut self, source: &DeckFontBytes, observe: &impl Fn(&mut Observed)) {
        observe(&mut self.observed);
        let bytes = source.bytes();
        let key = (bytes.as_ptr() as usize, bytes.len());
        if self.observed.hashes.contains_key(&key) {
            self.pins.entry(key).or_insert_with(|| source.clone());
        }
    }
}

#[derive(Default)]
struct ReaderPass {
    primary: ReaderObserved,
    low: Option<ReaderObserved>,
}

impl ReaderPass {
    fn record(&mut self, source: &DeckFontBytes, observe: impl Fn(&mut Observed)) {
        self.primary.record(source, &observe);
        if let Some(low) = &mut self.low {
            low.record(source, &observe);
        }
    }
}

static READER_PASS: Mutex<Option<ReaderPass>> = Mutex::new(None);

fn reader_pass() -> std::sync::MutexGuard<'static, Option<ReaderPass>> {
    READER_PASS.lock().unwrap_or_else(|error| error.into_inner())
}

struct ReaderScope { active: bool }

impl ReaderScope {
    fn enter(pass: ReaderPass) -> Result<Self, String> {
        let mut slot = reader_pass();
        if slot.is_some() { return Err("Reader font capture already active".into()); }
        *slot = Some(pass);
        Ok(Self { active: true })
    }

    fn finish(mut self) -> ReaderPass {
        let mut slot = reader_pass();
        let pass = slot.take().expect("active reader font capture");
        // Disarm while holding the lock so cleanup cannot clear a subsequent pass.
        self.active = false;
        pass
    }
}

impl Drop for ReaderScope {
    fn drop(&mut self) { if self.active { *reader_pass() = None; } }
}

pub struct ReaderFontSeeds {
    generation: String,
    high: ReaderObserved,
    low: ReaderObserved,
}

pub fn capture_reader_fonts<S, P>(
    selection: impl FnOnce() -> Result<S, String>,
    proof: impl FnOnce() -> Result<P, String>,
) -> Result<(S, P, ReaderFontSeeds), String> {
    let snapshot = snapshot().ok_or("Font worker not configured")?;
    let scope = ReaderScope::enter(ReaderPass::default())?;
    let selection = selection()?;
    reader_pass().as_mut().expect("active selection").low = Some(ReaderObserved::default());
    let proof = proof()?;
    let pass = scope.finish();
    Ok((selection, proof, ReaderFontSeeds {
        generation: snapshot.generation.clone(),
        high: pass.primary,
        low: pass.low.expect("active proof"),
    }))
}

pub fn draw_with_reader_fonts<T>(
    seeds: &ReaderFontSeeds,
    includes_selection: bool,
    draw: impl FnOnce() -> Result<T, String>,
) -> Result<(T, Vec<u8>), String> {
    let snapshot = snapshot().ok_or("Font worker not configured")?;
    if snapshot.generation != seeds.generation { return Err("Reader font generation changed".into()); }
    let seed = if includes_selection { &seeds.high } else { &seeds.low };
    let scope = ReaderScope::enter(ReaderPass { primary: seed.clone(), low: None })?;
    let result = draw()?;
    let pass = scope.finish();
    Ok((result, encode_report(&snapshot.generation, &pass.primary.observed)?))
}

pub fn record_deck(requested: &str, weight: u16, italic: bool, actual: &str, style: &str,
    actual_weight: f32, actual_italic: bool, source: DeckFontBytes, index: u32, synth_bold: Option<bool>, synth_italic: Option<bool>,
    bundled: bool, family_match: &str) {
    let Some(snapshot) = snapshot() else { return };
    let bytes = source.bytes();
    let observe = |observed: &mut Observed| record_into(observed, snapshot,
        requested, weight, italic, actual, style, actual_weight, actual_italic, bytes, index, synth_bold, synth_italic, bundled, family_match);
    if let Some(pass) = reader_pass().as_mut() {
        pass.record(&source, observe);
    } else {
        observe(&mut OBSERVED.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner()));
    }
}

pub fn report() -> Result<Vec<u8>, String> {
    let snapshot = snapshot().ok_or("Font worker not configured")?;
    let observed = OBSERVED.get_or_init(Default::default).lock().unwrap_or_else(|e| e.into_inner());
    encode_report(&snapshot.generation, &observed)
}

fn encode_report(generation: &str, observed: &Observed) -> Result<Vec<u8>, String> {
    let report = json!({"version":1,"generation":generation,"scope":"CURRENT_LAYOUT_PRIMARY_FACES",
        "truncated":observed.truncated,"observations":observed.entries.values().collect::<Vec<_>>()});
    let bytes = serde_json::to_vec(&report).map_err(|_| "Font report encoding failed")?;
    if bytes.len() > MAX_REPORT_BYTES { return Err("Font report exceeds limit".into()); }
    Ok(bytes)
}

#[cfg(test)]
#[path = "managed_tests.rs"]
mod tests;
