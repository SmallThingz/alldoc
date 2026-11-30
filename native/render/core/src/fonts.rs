//! Font admission is performed before layout in a fresh, generation-bound worker.
use std::{collections::HashSet, sync::Arc};

fn add_managed_word_faces(database: &wordcraft_fonts::FontDb, snapshot: &zfm_office_fonts::managed::Snapshot) {
    database.add_reader_fonts(snapshot.fonts.iter().map(|font| (font.bytes.clone(), None)).collect());
}

/// Worksheet print and viewport text use WordCraft's font database. Each worker owns one generation.
pub fn admit_sheet() {
    let Some(snapshot) = zfm_office_fonts::managed::snapshot() else { return };
    if snapshot.fonts.is_empty() { return; }
    static ADMITTED: std::sync::Once = std::sync::Once::new();
    ADMITTED.call_once(|| add_managed_word_faces(wordcraft_fonts::FontDb::global(), snapshot));
}

pub fn admit_word(document: &wordcraft_doc::Document) {
    let Some(snapshot) = zfm_office_fonts::managed::snapshot() else { return };
    let database = wordcraft_fonts::FontDb::global();
    add_managed_word_faces(database, snapshot);
    let embedded = wordcraft_docx::embedded_fonts(document).into_iter()
        .map(|f| { zfm_office_fonts::managed::note_embedded(&f.data); (Arc::new(f.data), Some(f.name)) }).collect();
    database.add_reader_fonts(embedded);
}

pub fn admit_deck(document: &deckcraft_model::Presentation) {
    let Some(snapshot) = zfm_office_fonts::managed::snapshot() else { return };
    let database = deckcraft_fonts::FontDb::global();
    database.add_reader_fonts(snapshot.fonts.iter().map(|f| f.bytes.clone()).collect());
    let mut seen = HashSet::new();
    let mut embedded = Vec::new();
    for font in document.embedded_fonts.iter().take(64) {
        for id in font.faces().into_iter().flatten() {
            if !seen.insert(id) { continue; }
            let Some(item) = document.media(id) else { continue };
            let Some(bytes) = deckcraft_fonts::embedded_sfnt(&item.data) else { continue };
            zfm_office_fonts::managed::note_embedded(bytes);
            embedded.push(Arc::new(bytes.to_vec()));
        }
    }
    database.add_reader_fonts(embedded);
}

/// Evidence is meaningful only within one isolated worker. The canonical pass
/// is identical in all Adaptive workers and has no dependency on crop or palette.
pub(crate) struct SlideFontHistory {
    cold: (u64, u64),
    ready: (u64, u64),
}

impl SlideFontHistory {
    pub(crate) fn verify(&self, applied: bool) -> Result<(), String> {
        let final_state = deckcraft_fonts::FontDb::global().reader_history();
        if final_state != self.ready {
            return Err("PPTX paint or selection required further font discovery".into());
        }
        if !applied && self.cold != self.ready {
            return Err("PPTX fallback could differ from cold authored geometry".into());
        }
        Ok(())
    }
}

pub(crate) fn discover_slide_faces(
    pres: &deckcraft_model::Presentation, index: usize,
    check: &mut impl FnMut() -> Result<(), String>,
) -> Result<SlideFontHistory, String> {
    let slide = pres.slides.get(index).ok_or("Requested slide is outside this presentation")?;
    let db = deckcraft_fonts::FontDb::global();
    let cold = db.reader_history();
    db.discover_reader_faces(|| {
        check()?;
        let placed = deckcraft_render::place_slide_text(pres, index, check)?;
        // Chart labels are deferred by place_slide_text. Visit them independent
        // of whether a particular receipt has room for their selection boxes.
        if let Some(ctx) = deckcraft_model::resolve::Ctx::for_slide(pres, slide) {
            for (_, chart) in placed.charts {
                check()?;
                chart.visit_coverage(&ctx, check, |_, check| { check()?; Ok(true) })?;
            }
        }
        check()
    })?;
    Ok(SlideFontHistory { cold, ready: db.reader_history() })
}

/// Private worker arguments supplied by the app, never taken from a document.
pub fn configure_worker() -> Result<(), String> {
    let manifest = std::env::var_os("ALLDOC_FONT_MANIFEST");
    let raw_generation = std::env::var_os("ALLDOC_FONT_GENERATION");
    let report = std::env::var_os("ALLDOC_FONT_REPORT");
    if manifest.is_none() && raw_generation.is_none() && report.is_none() {
        return Ok(());
    }
    if report.is_some() && (manifest.is_none() || raw_generation.is_none()) {
        return Err("Incomplete font snapshot arguments".into());
    }
    let generation = raw_generation.as_deref().map(|s| s.to_str().ok_or("Invalid font generation encoding")).transpose()?;
    zfm_office_fonts::managed::configure(manifest.as_deref().map(std::path::Path::new), generation)
}

pub fn write_report() -> Result<(), String> {
    if let Some(path) = std::env::var_os("ALLDOC_FONT_REPORT") {
        std::fs::write(path, zfm_office_fonts::managed::report()?).map_err(|_| "Font report write failed")?;
    }
    Ok(())
}

pub fn inspect_file(path: &std::path::Path) -> Result<serde_json::Value, String> {
    zfm_office_fonts::managed::inspect_file(path)
}
