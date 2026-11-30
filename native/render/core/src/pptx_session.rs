//! Single-owner applied PPTX session. Only the explicit session CLI enters here.
use super::{RasterView, Region, WordReaderPalette, fonts, selection};
use deckcraft_render::PreparedReaderSlide;
use serde_json::{Map, Value, json};
use std::ffi::OsString;
use std::io::{BufRead, Read, Write};
use std::path::PathBuf;
use std::sync::mpsc;
use std::time::{Duration, Instant};
use wordcraft_doc::Rgb;
use zfm_office_fonts::managed;

const REQUEST_TIME: Duration = Duration::from_secs(15);
const IDLE_TIME: Duration = Duration::from_secs(30);
const LINE_LIMIT: usize = 1024;
const REPORT_LIMIT: usize = 256 * 1024;
const RASTER_LIMIT: usize = 16 + super::OUTPUT_LIMIT + 8192 + 60 + 64 * 16 + selection::WIRE_LIMIT;
const MAX_FRAMES: u32 = 64;

struct Launch {
    source: PathBuf,
    slide: u32,
    palette: WordReaderPalette,
    nonce: String,
}

fn hex(text: &str, digits: usize) -> bool {
    text.len() == digits && text.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn color(text: &str) -> Result<Rgb, String> {
    if !hex(text, 8) || !text.starts_with("ff") { return Err("Invalid opaque session color".into()); }
    let n = u32::from_str_radix(text, 16).map_err(super::fail)?;
    Ok(Rgb((n >> 16) as u8, (n >> 8) as u8, n as u8))
}

impl Launch {
    fn parse(args: &[OsString]) -> Result<Self, String> {
        if args.len() != 7 || args[1] != "--pptx-session-v1" || args[2].is_empty() {
            return Err("Invalid session invocation".into());
        }
        let string = |i: usize| args[i].to_str().ok_or("Invalid session argument encoding");
        let page = string(3)?;
        if page.is_empty() || !page.bytes().all(|b| b.is_ascii_digit()) { return Err("Invalid slide".into()); }
        let slide = page.parse::<u32>().map_err(super::fail)?;
        if u64::from(slide) >= super::MAX_PAGES as u64 { return Err("Slide exceeds page limit".into()); }
        let nonce = string(6)?;
        if !hex(nonce, 32) { return Err("Invalid session nonce".into()); }
        Ok(Self { source: PathBuf::from(&args[2]), slide,
            palette: WordReaderPalette { paper: color(string(4)?)?, body: color(string(5)?)? }, nonce: nonce.into() })
    }
}

enum Request { Full(u32), Detail(Region), Close }

fn integer(object: &Map<String, Value>, key: &str) -> Result<u32, String> {
    object.get(key).and_then(Value::as_u64).and_then(|n| n.try_into().ok())
        .ok_or_else(|| format!("Invalid session integer {key}"))
}

// All allowed values are scalars. serde_json validates the JSON grammar but its
// map overwrites duplicate keys. Count actual member separators outside strings
// before trusting map cardinality (including keys written with JSON escapes).
fn member_count(bytes: &[u8]) -> usize {
    let (mut quoted, mut escape, mut count) = (false, false, 0);
    for &b in bytes {
        if escape { escape = false; }
        else if quoted && b == b'\\' { escape = true; }
        else if b == b'"' { quoted = !quoted; }
        else if !quoted && b == b':' { count += 1; }
    }
    count
}

fn parse(line: &[u8], nonce: &str, expected: u32, base: Option<u32>, reply_id: &mut u32) -> Result<Request, String> {
    let value: Value = serde_json::from_slice(line).map_err(|_| "Invalid session JSON")?;
    let obj = value.as_object().ok_or("Session request must be an object")?;
    if member_count(line) != obj.len() || obj.get("nonce").and_then(Value::as_str) != Some(nonce)
        || integer(obj, "id")? != expected { return Err("Unbound or duplicate session request".into()); }
    *reply_id = expected;
    match obj.get("op").and_then(Value::as_str) {
        Some("close") if obj.len() == 3 && base.is_some() => Ok(Request::Close),
        Some("full") if obj.len() == 4 && expected <= MAX_FRAMES => {
            let side = integer(obj, "side")?;
            if !(128..=super::MAX_SIDE).contains(&side) { return Err("Invalid full raster side".into()); }
            Ok(Request::Full(side))
        }
        Some("detail") if obj.len() == 10 && expected <= MAX_FRAMES && Some(integer(obj, "base")?) == base => {
            let coordinate = |key: &str| obj.get(key).and_then(Value::as_f64).ok_or("Invalid region coordinate");
            Ok(Request::Detail(Region { left: coordinate("left")?, top: coordinate("top")?,
                right: coordinate("right")?, bottom: coordinate("bottom")?,
                width: integer(obj, "width")?, height: integer(obj, "height")? }.checked()?))
        }
        _ => Err("Invalid session operation, fields, base or exchange limit".into()),
    }
}

fn admit_selection(text: selection::PageText) -> Result<selection::PageText, String> {
    if selection::successful_wire_len(&text) > selection::WIRE_LIMIT {
        return Err("Selection exceeds receipt limit".into());
    }
    Ok(text)
}

struct Session {
    deck: PreparedReaderSlide,
    roster: fonts::SlideFontHistory,
    seeds: Option<managed::ReaderFontSeeds>,
    selection: Option<Result<selection::PageText, String>>,
    package_note: String,
}

impl Session {
    fn open(args: &Launch, check: &mut impl FnMut() -> Result<(), String>) -> Result<Option<Self>, String> {
        check()?;
        fonts::configure_worker()?;
        let mut bytes = Vec::new();
        std::fs::File::open(&args.source).map_err(|_| "Visual input unavailable")?
            .take(super::INPUT_LIMIT as u64 + 1).read_to_end(&mut bytes).map_err(|_| "Visual input read failed")?;
        if bytes.is_empty() || bytes.len() > super::INPUT_LIMIT { return Err("Visual reader input limit is 16 MiB".into()); }
        let package_note = super::package(&bytes, 2, check)?;
        check()?;
        let pres = deckcraft_pptx::import(&bytes).map_err(super::fail)?;
        drop(bytes);
        check()?;
        if pres.slides.is_empty() || pres.slides.len() > super::MAX_PAGES || args.slide as usize >= pres.slides.len() {
            return Err("Invalid presentation page count or slide index".into());
        }
        super::fit(pres.slide_size.width, pres.slide_size.height, 128)?;
        fonts::admit_deck(&pres);
        let index = args.slide as usize;
        let roster = fonts::discover_slide_faces(&pres, index, check)?;
        let mut opts = deckcraft_render::RenderOpts { threads: 2, preserve_background_alpha: true, ..Default::default() };
        super::clear_opaque_slide_paper(&pres, index, &mut opts);
        let leased = managed::snapshot().is_some();
        let rgb = |Rgb(r,g,b)| [r,g,b];
        let prepare = |pres, check: &mut dyn FnMut() -> Result<(), String>| {
            PreparedReaderSlide::prepare(pres, index, opts, rgb(args.palette.paper),
                rgb(args.palette.body), super::OUTPUT_LIMIT, &mut || check())
        };
        let (deck, selection, seeds) = if leased {
            // capture_reader_fonts calls these closures sequentially on this thread.
            let state = std::cell::RefCell::new((Some(pres), &mut *check));
            let (selection, deck, seeds) = managed::capture_reader_fonts(|| {
                let mut state = state.borrow_mut();
                let (pres, check) = &mut *state;
                let outcome = selection::slide(pres.as_ref().ok_or("Missing cold slide")?, index, *check)
                    .and_then(admit_selection);
                // The session check uses one monotonic deadline. Only a live,
                // history-neutral selection failure belongs to the high frame.
                check()?;
                roster.verify(true)?;
                Ok(outcome)
            }, || {
                let mut state = state.borrow_mut();
                let (pres, check) = &mut *state;
                prepare(pres.take().ok_or("Missing cold slide")?, *check)
            })?;
            (deck, Some(selection), Some(seeds))
        } else {
            (prepare(pres, check)?, None, None)
        };
        roster.verify(deck.applied())?;
        check()?;
        if !deck.applied() { return Ok(None); }
        Ok(Some(Self { deck, roster, selection, seeds, package_note }))
    }

    fn page(&mut self, launch: &Launch, request: Request, check: &mut impl FnMut() -> Result<(), String>)
        -> Result<(Raster, Vec<u8>), String> {
        check()?;
        let pres = self.deck.presentation();
        let (sw, sh) = (pres.slide_size.width, pres.slide_size.height);
        let (view, region, text) = match request {
            Request::Full(side) => {
                let (_, w, h) = super::fit(sw, sh, side)?;
                (RasterView::full_page(sw, sh, w, h)?, None, side >= 1400)
            }
            Request::Detail(region) => (region.view(sw, sh)?, Some(region), false),
            Request::Close => return Err("Close cannot request a raster".into()),
        };
        let index = launch.slide as usize;
        if text && self.selection.is_none() {
            self.selection = Some(selection::slide(pres, index, check).and_then(admit_selection));
        }
        let page_text = if text { self.selection.clone().transpose()? } else { None };
        let draw = || -> Result<super::Page, String> {
        let (w,h) = (view.width, view.height);
        let (image, shadow_coverage, approx, applied) = self.deck.render_view(view.affine(), (w,h), check)?;
        check()?;
        if !applied || image.width != w || image.height != h || image.pixels.len() != w as usize * h as usize * 4 {
            return Err("Prepared reader raster incomplete".into());
        }
        let pres = self.deck.presentation();
        let raster_regions = super::image_regions::slide_view(pres, index, view.affine(), w, h, check)?;
        self.roster.verify(true)?;
        let mut note = super::slide_note(pres, index, approx, check)?;
        super::append_preflight_note(&mut note, &self.package_note);
        if note.len() > 8192 || raster_regions.as_ref().is_some_and(|r| r.len() > 64) {
            return Err("Reader metadata exceeds budget".into());
        }
        let mut page = super::Page { format: 1, width:w, height:h, page:launch.slide, pages:pres.slides.len() as u32,
            data: super::encode_png(w,h,image.pixels), page_text, shadow_coverage, raster_regions, note };
        super::admit_encoded_page(&page)?;
        super::finish_pptx_reader_page(&mut page, region)?;
        Ok(page)
        };
        let (page, report) = if let Some(seeds) = &self.seeds {
            let (page, report) = managed::draw_with_reader_fonts(seeds, text, draw)?;
            if report.is_empty() || report.len() > REPORT_LIMIT { return Err("Invalid managed font report length".into()); }
            (page, report)
        } else { (draw()?, Vec::new()) };
        check()?;
        let parts = super::wire_parts(Ok(page), region);
        if parts[0].get(4..8) != Some(1u32.to_le_bytes().as_slice()) || parts[2].len() > selection::WIRE_LIMIT {
            return Err("Reader receipt failed admission".into());
        }
        Ok((Raster { prefix: super::reader_wire::display_prefix(b"PDR1", true, launch.palette), parts }, report))
    }
}

struct Raster { prefix: [u8; 16], parts: [Vec<u8>; 4] }

// Blocked pipe I/O and third-party calls cannot always poll a callback. This
// child-local watchdog also covers a partial command, a blocked flush and idle
// retirement. A hard timeout terminates the child; no partial frame is valid.
struct Watchdog(mpsc::Sender<Instant>);
impl Watchdog {
    fn start(initial: Instant) -> Result<Self, String> {
        let (tx, rx) = mpsc::channel::<Instant>();
        std::thread::Builder::new().name("pptx-deadline".into()).spawn(move || {
            let mut until = initial;
            loop {
                match rx.recv_timeout(until.saturating_duration_since(Instant::now())) {
                    Ok(next) => until = next,
                    Err(mpsc::RecvTimeoutError::Disconnected) => return,
                    Err(mpsc::RecvTimeoutError::Timeout) => std::process::exit(1),
                }
            }
        }).map_err(|_| "Unable to arm session deadline")?;
        Ok(Self(tx))
    }

    fn arm(&self, until: Instant) -> Result<(), String> {
        self.0.send(until).map_err(|_| "Session watchdog unavailable".into())
    }
}

fn before(until: Instant) -> Result<(), String> {
    if Instant::now() >= until { return Err("Visual reader time limit".into()); }
    Ok(())
}

struct Frames<W> { out: W, partial: bool }

impl<W: Write> Frames<W> {
    fn send(&mut self, kind: u32, id: u32, metadata: Value, raster: Option<&Raster>, report: &[u8]) -> Result<(), String> {
        let meta = serde_json::to_vec(&metadata).map_err(super::fail)?;
        let size = match raster {
            Some(r) => r.parts.iter().try_fold(r.prefix.len(), |n, part| n.checked_add(part.len()))
                .ok_or("Session raster length overflow")?,
            None => 0,
        };
        if !(2..=LINE_LIMIT).contains(&meta.len()) || size > RASTER_LIMIT || report.len() > REPORT_LIMIT {
            return Err("Session frame exceeds limit".into());
        }
        self.partial = true;
        self.out.write_all(b"PPS1").map_err(super::fail)?;
        for value in [kind, id, meta.len() as u32, size as u32, report.len() as u32] {
            self.out.write_all(&value.to_le_bytes()).map_err(super::fail)?;
        }
        self.out.write_all(&meta).map_err(super::fail)?;
        if let Some(r) = raster {
            self.out.write_all(&r.prefix).map_err(super::fail)?;
            for part in &r.parts { self.out.write_all(part).map_err(super::fail)?; }
        }
        self.out.write_all(report).and_then(|()| self.out.flush()).map_err(super::fail)?;
        self.partial = false;
        Ok(())
    }

    fn error(&mut self, nonce: &str, id: u32, message: &str) {
        if !self.partial {
            // Bound the UTF-8 and JSON-escaped payload even for decoder errors
            // containing document-controlled text. Avoid leaking paths to peers.
            let message: String = message.chars().filter(|c| !c.is_control()).take(192).collect();
            let _ = self.send(0, id, json!({"nonce":nonce, "message":message}), None, &[]);
        }
    }
}

fn serve(args: &Launch, input: &mut impl BufRead, frames: &mut Frames<impl Write>,
    watchdog: &Watchdog, initial: Instant, reply_id: &mut u32) -> Result<(), String> {
    let Some(mut session) = Session::open(args, &mut || before(initial))? else {
        before(initial)?;
        return frames.send(5, 0, json!({"nonce":args.nonce}), None, &[]);
    };
    let pres = session.deck.presentation();
    let ready = json!({"nonce":args.nonce, "pages":pres.slides.len(), "slide":args.slide,
        "width_pt":pres.slide_size.width, "height_pt":pres.slide_size.height,
        "generation":managed::snapshot().map(|s| s.generation.as_str())});
    before(initial)?;
    frames.send(1, 0, ready, None, &[])?;
    let mut base = None;
    let mut id = 1;
    loop {
        *reply_id = 0;
        watchdog.arm(Instant::now() + IDLE_TIME)?;
        if input.fill_buf().map_err(super::fail)?.is_empty() { return Ok(()); }
        let until = Instant::now() + REQUEST_TIME;
        watchdog.arm(until)?;
        let mut line = Vec::with_capacity(LINE_LIMIT);
        input.by_ref().take(LINE_LIMIT as u64).read_until(b'\n', &mut line).map_err(super::fail)?;
        if line.last() != Some(&b'\n') { return Err("Session command too long or truncated".into()); }
        let request = parse(&line, &args.nonce, id, base, reply_id)?;
        if matches!(request, Request::Close) {
            return frames.send(4, id, json!({"nonce":args.nonce}), None, &[]);
        }
        let full = matches!(request, Request::Full(_));
        let reply_base = if full { id } else { base.ok_or("Missing full base")? };
        let (raster, report) = session.page(args, request, &mut || before(until))?;
        before(until)?;
        frames.send(if full { 2 } else { 3 }, id, json!({"nonce":args.nonce,"slide":args.slide,"base":reply_base}),
            Some(&raster), &report)?;
        if full { base = Some(id); }
        id = id.checked_add(1).ok_or("Session id exhausted")?;
    }
}

/// Dedicated CLI entry. A process invocation serves exactly one document. The
/// parent owns cancellation by killing/reaping this same allrun child PID.
pub fn run() -> i32 {
    let initial = Instant::now() + REQUEST_TIME;
    let args = match Launch::parse(&std::env::args_os().collect::<Vec<_>>()) {
        Ok(args) => args,
        Err(message) => { eprintln!("{message}"); return 2; }
    };
    let mut frames = Frames { out: std::io::stdout().lock(), partial: false };
    let watchdog = match Watchdog::start(initial) {
        Ok(watchdog) => watchdog,
        Err(message) => { frames.error(&args.nonce, 0, &message); return 1; }
    };
    let mut id = 0;
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        serve(&args, &mut std::io::stdin().lock(), &mut frames, &watchdog, initial, &mut id)
    })).unwrap_or_else(|_| Err("Visual engine rejected an invalid session".into()));
    match result {
        Ok(()) => 0,
        Err(message) => { frames.error(&args.nonce, id, &message); 1 }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn commands_bind_base_and_reject_ambiguous_fields() {
        let nonce = "n";
        let full = br#"{"op":"full","nonce":"n","id":1,"side":1407}"#;
        assert!(matches!(parse(full, nonce, 1, None, &mut 0), Ok(Request::Full(1407))));
        for invalid in [
            r#"{"op":"full","nonce":"n","id":1,"side":256,"\u0073ide":1407}"#,
            r#"{"op":"full","nonce":"n","id":1,"side":1407.0}"#,
            r#"{"op":"full","nonce":"n","id":1,"side":1407,"x":0}"#,
            r#"{"op":"close","nonce":"n","id":1}"#,
        ] { assert!(parse(invalid.as_bytes(), nonce, 1, None, &mut 0).is_err()); }
        let detail = br#"{"op":"detail","nonce":"n","id":2,"base":1,"left":0,"top":0,"right":1,"bottom":0.375,"width":1407,"height":297}"#;
        assert!(matches!(parse(detail, nonce, 2, Some(1), &mut 0), Ok(Request::Detail(_))));
        assert!(parse(detail, nonce, 2, None, &mut 0).is_err());
        assert!(parse(detail, nonce, 2, Some(2), &mut 0).is_err());
        assert!(parse(detail, nonce, 3, Some(1), &mut 0).is_err());
        assert!(parse(detail, "m", 2, Some(1), &mut 0).is_err());
    }
}
