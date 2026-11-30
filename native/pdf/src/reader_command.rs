//! Create a display-only derivative and publish its small JSON receipt last.
//! The caller owns a fresh private scratch directory and reaps cancelled workers.
use std::{error::Error, ffi::OsString, fs::{self, File}, io::{self, BufWriter, Write}, path::{Path, PathBuf}};
use lopdf::{Document, LoadOptions};
use serde_json::json;
use super::reader_paint::{Preparation, ImmutableSourceReject};

const LIMIT: usize = 16 * 1024 * 1024;

// Only the private timing build reads a clock or emits diagnostics.
macro_rules! timed_phase {
    ($elapsed:ident, $work:expr) => {{
        #[cfg(feature = "cold-phase-trace")]
        let start = std::time::Instant::now();
        let outcome = $work;
        #[cfg(feature = "cold-phase-trace")]
        { $elapsed = start.elapsed().as_nanos(); }
        outcome
    }};
}

struct Output {
    path: PathBuf,
    keep: bool,
}
impl Output {
    fn create(path: &Path) -> io::Result<(Self, File)> {
        let file = File::options().write(true).create_new(true).open(path)?;
        Ok((Self { path: path.to_owned(), keep: false }, file))
    }
}
impl Drop for Output {
    fn drop(&mut self) {
        if !self.keep { let _ = fs::remove_file(&self.path); }
    }
}

struct Limited<W> { out: W, left: usize, exceeded: bool }
impl<W: Write> Write for Limited<W> {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if bytes.len() > self.left {
            self.exceeded = true;
            return Err(io::Error::other("Reader PDF exceeds output limit"));
        }
        let n = self.out.write(bytes)?;
        self.left -= n;
        Ok(n)
    }
    fn flush(&mut self) -> io::Result<()> { self.out.flush() }
}

fn color(name: &OsString) -> Result<(&str, [u8; 3]), Box<dyn Error>> {
    let text = name.to_str().ok_or("Invalid PDF reader color")?;
    if text.len() != 6 || !text.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("Expected six hexadecimal RGB digits".into())
    }
    let value = u32::from_str_radix(text, 16)?;
    Ok((text, [(value >> 16) as u8, (value >> 8) as u8, value as u8]))
}

fn save(mut doc: Document, path: &Path, limit: usize) -> io::Result<Option<Output>> {
    let (owned, file) = Output::create(path)?;
    let mut writer = Limited {out: BufWriter::new(file), left: limit, exceeded: false};
    let result = doc.save_to(&mut writer);
    if writer.exceeded { return Ok(None) }
    result?;
    writer.flush()?;
    Ok(Some(owned))
}

// Source proof never comes from loading or serialization. A writer limit leaves no proof.
fn output(prepared: Preparation, path: &Path, limit: usize)
    -> io::Result<(Option<Output>, Option<ImmutableSourceReject>)> {
    match prepared {
        Preparation::Applied(doc) => Ok((save(doc, path, limit)?, None)),
        Preparation::ProvenImmutableSourceReject(reason) => Ok((None, Some(reason))),
        Preparation::UnclassifiedFallback => Ok((None, None)),
    }
}

pub(super) fn run(args: &[OsString]) -> Result<(), Box<dyn Error>> {
    let version = match args.get(3).and_then(|mode| mode.to_str()) {
        Some("reader-page-v1") => 1,
        Some("reader-page-v2") => 2,
        Some("reader-page-v3") => 3,
        _ => return Err("Unknown PDF reader mode".into()),
    };
    let expected_args = if version == 3 { 8 } else { 7 };
    if args.len() != expected_args { return Err("Invalid PDF reader argument count".into()) }
    let roughness = if version == 3 {
        let text = args[7].to_str().ok_or("Invalid PDF paper roughness")?;
        let value: u8 = text.parse()?;
        if !super::reader_paint::valid_paper_roughness(value) || value.to_string() != text {
            return Err("Expected effective PDF paper roughness 0 or 10 to 100".into());
        }
        value
    } else { 0 };
    let input = Path::new(&args[1]);
    let receipt_path = Path::new(&args[2]);
    let text = args[4].to_str().ok_or("Invalid PDF page index")?;
    if text.is_empty() || !text.bytes().all(|b| b.is_ascii_digit()) {return Err("Invalid PDF page index".into())}
    let page: usize = text.parse()?;
    let (paper_name, paper) = color(&args[5])?;
    let (ink_name, ink) = color(&args[6])?;
    let display_path = receipt_path.with_file_name("reader-page.pdf");
    if display_path == receipt_path || input == receipt_path || input == display_path {
        return Err("Reader input and outputs must be distinct".into())
    }
    // Never adopt an old derivative, even for an authored fallback.
    match fs::symlink_metadata(&display_path) {
        Err(err) if err.kind() == io::ErrorKind::NotFound => (),
        Err(err) => return Err(err.into()),
        Ok(_) => return Err("Reader output already exists".into()),
    }
    let metadata = fs::metadata(input)?;
    if !metadata.is_file() {return Err("PDF reader input is not a regular file".into())}
    #[cfg(feature = "cold-phase-trace")]
    let (mut load_ns, mut eligibility_ns) = (0, 0);
    #[cfg(feature = "cold-phase-trace")]
    let output_ns;
    let prepared = if page < super::MAX_PAGES && metadata.len() <= super::MAX_INPUT {
        let options = LoadOptions {strict:true,max_decompressed_size:Some(LIMIT),..Default::default()};
        timed_phase!(load_ns, Document::load_with_options(input,options)).ok()
            .map(|src| timed_phase!(eligibility_ns,
                super::reader_paint::prepare_page_with_roughness(&src, page, paper, ink, roughness)))
            .unwrap_or(Preparation::UnclassifiedFallback)
    } else { Preparation::UnclassifiedFallback };
    let (mut derivative, proof) = timed_phase!(output_ns, output(prepared, &display_path, LIMIT))?;
    let (mut receipt, mut file) = Output::create(receipt_path)?;
    let mut metadata = json!({"format":"pdf-reader-page","version":version,"page":page,
        "paper":paper_name,"ink":ink_name,"applied":derivative.is_some()});
    if version >= 2 {
        metadata["immutableSourceReason"] = match proof {
            Some(ImmutableSourceReject::SourceColor) => json!("source-color"),
            None => serde_json::Value::Null,
        };
    }
    if version == 3 {
        metadata["roughness"] = json!(roughness);
    }
    serde_json::to_writer(&mut file, &metadata)?;
    file.flush()?;
    if let Some(output) = derivative.as_mut() { output.keep = true; }
    receipt.keep = true;
    #[cfg(feature = "cold-phase-trace")]
    let _ = writeln!(io::stdout().lock(),
        "allpdf-cold-phases-v1 page={page} load_ns={load_ns} eligibility_ns={eligibility_ns} output_ns={output_ns}");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};
    static NEXT: AtomicUsize = AtomicUsize::new(0);
    struct Scratch(PathBuf);
    impl Scratch {
        fn new() -> Self {
            let path = std::env::temp_dir().join(format!("pdf-reader-status-{}-{}",
                std::process::id(), NEXT.fetch_add(1, Ordering::Relaxed)));
            fs::create_dir(&path).unwrap(); Self(path)
        }
    }
    impl Drop for Scratch { fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); } }

    #[test]
    fn palette_dependent_serialized_limit_never_becomes_source_proof() {
        let source = Document::load_mem(include_bytes!("reader_paint/fixtures/mixed.pdf")).unwrap();
        let prepared = |paper, ink| match super::super::reader_paint::prepare_page_classified(&source,0,paper,ink) {
            Preparation::Applied(doc) => doc,
            _ => panic!("fixture must be semantically eligible"),
        };
        let size = |doc: &Document| { let mut bytes = Vec::new(); doc.clone().save_to(&mut bytes).unwrap(); bytes.len() };
        let a = prepared([0;3], [255;3]);
        // The writer keeps whole reals as `0.0`/`1.0`, so fifth-step channels
        // such as `0.2` have the same length. These channels require longer decimals.
        let b = prepared([1,2,3], [254,253,252]);
        let (short, long) = if size(&a) < size(&b) { (a,b) } else { (b,a) };
        let limit = size(&short);
        assert!(size(&long) > limit, "palettes must exercise different encoded byte lengths");
        let dir = Scratch::new();
        let short_path = dir.0.join("short.pdf");
        let long_path = dir.0.join("long.pdf");
        let (written, reason) = output(Preparation::Applied(short), &short_path, limit).unwrap();
        assert!(written.is_some() && reason.is_none());
        let (rejected, reason) = output(Preparation::Applied(long), &long_path, limit).unwrap();
        assert!(rejected.is_none() && reason.is_none());
        assert!(!long_path.exists());
        drop(written);
        let (unclassified, reason) = output(Preparation::UnclassifiedFallback, &long_path, limit).unwrap();
        assert!(unclassified.is_none() && reason.is_none());
        let (proven, reason) = output(Preparation::ProvenImmutableSourceReject(ImmutableSourceReject::SourceColor),
            &long_path, limit).unwrap();
        assert!(proven.is_none());
        assert_eq!(reason, Some(ImmutableSourceReject::SourceColor));
        assert!(!long_path.exists());
    }
}
